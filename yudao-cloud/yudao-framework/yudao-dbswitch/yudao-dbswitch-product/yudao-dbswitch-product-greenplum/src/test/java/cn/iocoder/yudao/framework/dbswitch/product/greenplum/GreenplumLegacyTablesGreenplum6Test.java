package cn.iocoder.yudao.framework.dbswitch.product.greenplum;

import cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum;
import cn.iocoder.yudao.framework.dbswitch.core.model.ColumnDescription;
import cn.iocoder.yudao.framework.dbswitch.core.model.SchemaTableMeta;
import cn.iocoder.yudao.framework.dbswitch.core.model.TableDescription;
import cn.iocoder.yudao.framework.dbswitch.data.runtime.DbSwitchRuntime;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 在真实 Greenplum 6 上核对平台读到的表结构与数据库自己的字典一致，并把生成的建表语句回放一遍。
 *
 * <p>只在给出 {@code datahub.test.greenplum6.url} 时运行；账号取 {@code datahub.test.greenplum6.user}（默认 gpadmin），
 * 口令取环境变量 {@code DATAHUB_GREENPLUM6_TEST_PASSWORD}（信任认证时可以不设）。</p>
 */
@Timeout(300)
@EnabledIfSystemProperty(named = "datahub.test.greenplum6.url",
        matches = "jdbc:postgresql://127[.]0[.]0[.]1:[0-9]+/[A-Za-z0-9_]+(\\?.*)?")
class GreenplumLegacyTablesGreenplum6Test {

    private static final String SUFFIX = UUID.randomUUID().toString().replace("-", "").substring(0, 16);

    private static final String SCHEMA = "dbswitch_gp6a_" + SUFFIX;

    private static final String REPLAY = "dbswitch_gp6b_" + SUFFIX;

    private static Connection connection;

    private static DbSwitchRuntime runtime;

    @BeforeAll
    static void createRelations() throws Exception {
        connection = DriverManager.getConnection(url(), user(), password());
        assertTrue(single("SELECT version()").contains("(Greenplum Database 6."), "只在 Greenplum 6 上核对");
        runtime = DbSwitchRuntime.standalone();
        sql("CREATE SCHEMA " + SCHEMA, "CREATE SCHEMA " + REPLAY, "SET search_path=" + SCHEMA,
                // 普通表
                "CREATE TABLE plain_rows (id bigint, name varchar(50), amount numeric(12,4), d date, ts timestamp(6),"
                        + " ts0 timestamp(0), tsz timestamp(3) with time zone, f8 double precision, f4 real, n integer,"
                        + " s smallint, b boolean, c char(8), note text, raw bytea) DISTRIBUTED RANDOMLY",
                // 带主键和非空列的表
                "CREATE TABLE keyed_rows (id bigint NOT NULL, code char(8) NOT NULL, name varchar(64) NOT NULL DEFAULT 'x',"
                        + " qty integer DEFAULT 0, price numeric(18,2), born date DEFAULT current_date,"
                        + " created timestamp(3) with time zone NOT NULL DEFAULT now(),"
                        + " CONSTRAINT keyed_rows_pkey PRIMARY KEY (code, id), CONSTRAINT qty_ck CHECK (qty >= 0))"
                        + " DISTRIBUTED BY (id)",
                "CREATE INDEX keyed_rows_name_idx ON keyed_rows (name)",
                "COMMENT ON TABLE keyed_rows IS 'keyed rows'", "COMMENT ON COLUMN keyed_rows.name IS 'display name'",
                // 分区表
                "CREATE TABLE part_rows (id bigint NOT NULL, dt date NOT NULL, region varchar(16), amount numeric(12,2),"
                        + " PRIMARY KEY (id, dt)) DISTRIBUTED BY (id) PARTITION BY RANGE (dt)"
                        + " (START (date '2026-01-01') INCLUSIVE END (date '2026-04-01') EXCLUSIVE EVERY (interval '1 month'),"
                        + " DEFAULT PARTITION other)",
                // 其余形态只用于建表语句回放
                "CREATE TABLE aoco_rows (id integer, v text ENCODING (compresstype=zlib, compresslevel=5), n numeric(10,2))"
                        + " WITH (appendonly=true, orientation=column, compresstype=zlib, compresslevel=1) DISTRIBUTED BY (id)",
                "CREATE INDEX aoco_rows_bm ON aoco_rows USING bitmap (n)",
                "CREATE TABLE aorow_rows (id integer, v text) WITH (appendonly=true, compresstype=zlib, compresslevel=3,"
                        + " blocksize=65536, checksum=true) DISTRIBUTED BY (id)",
                "CREATE TABLE copied_rows (id integer, v text COLLATE \"C\") DISTRIBUTED REPLICATED",
                "CREATE TABLE legacy_rows (id integer, v text) DISTRIBUTED BY (id cdbhash_int4_ops)",
                "CREATE TABLE typed_rows (id serial, u uuid, j json, iv interval, arr integer[], b bit(3), t time(2),"
                        + " m money) DISTRIBUTED BY (id)",
                "ALTER TABLE typed_rows ADD CONSTRAINT late_ck CHECK (id > 0) NOT VALID",
                "CREATE RULE keep_rows AS ON DELETE TO copied_rows DO INSTEAD NOTHING",
                "CREATE TABLE sub_rows (id integer, y integer, r text, q integer) DISTRIBUTED BY (id)"
                        + " PARTITION BY RANGE (y) SUBPARTITION BY LIST (r)"
                        + " SUBPARTITION TEMPLATE (SUBPARTITION e VALUES ('e'), DEFAULT SUBPARTITION o)"
                        + " SUBPARTITION BY RANGE (q) SUBPARTITION TEMPLATE (START (1) END (3) EVERY (1))"
                        + " (START (2020) END (2022) EVERY (1))",
                "CREATE EXTERNAL WEB TABLE ext_rows (a text) EXECUTE 'echo hi' ON MASTER FORMAT 'text'",
                "CREATE VIEW plain_view AS SELECT id, name FROM plain_rows", "RESET search_path");
    }

    @AfterAll
    static void dropRelations() throws Exception {
        if (runtime != null) {
            runtime.close();
        }
        if (connection != null) {
            try (var owned = connection) {
                sql("DROP SCHEMA IF EXISTS " + REPLAY + " CASCADE", "DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE");
            }
        }
    }

    /** 普通表、带主键和非空列的表、分区表：平台读到的结构逐项对照 information_schema 和 pg_constraint。 */
    @ParameterizedTest
    @ValueSource(strings = {"plain_rows", "keyed_rows", "part_rows"})
    void platformStructureMatchesTheDatabaseDictionary(String table) throws Exception {
        SchemaTableMeta meta = runtime.jdbcMetadata(ProductTypeEnum.GREENPLUM)
                .queryTableMeta(url(), user(), password(), SCHEMA, table);

        assertEquals(SCHEMA, meta.getSchemaName());
        assertEquals(table, meta.getTableName());
        assertEquals("TABLE", meta.getTableType());
        var dictionary = dictionary(table);
        assertFalse(dictionary.isEmpty());
        assertEquals(dictionary.stream().map(row -> row[0]).toList(),
                meta.getColumns().stream().map(ColumnDescription::getFieldName).toList());
        for (int index = 0; index < dictionary.size(); index++) {
            String[] expected = dictionary.get(index);
            ColumnDescription column = meta.getColumns().get(index);
            String at = table + "." + expected[0];
            assertEquals(expected[1], column.getFieldTypeName(), at + " 类型");
            assertEquals(expected[2].equals("YES"), column.isNullable(), at + " 非空");
            if (expected[3] != null) {
                assertEquals(Integer.parseInt(expected[3]), column.getPrecisionSize(), at + " 字符长度");
                assertEquals(Integer.parseInt(expected[3]), column.getDisplaySize(), at + " 显示长度");
            }
            if (expected[1].equals("numeric")) {
                assertEquals(Integer.parseInt(expected[4]), column.getPrecisionSize(), at + " 数值精度");
                assertEquals(Integer.parseInt(expected[5]), column.getScaleSize(), at + " 小数位数");
            }
            if (expected[6] != null && expected[1].startsWith("timestamp")) {
                assertEquals(Integer.parseInt(expected[6]), column.getScaleSize(), at + " 小数秒位数");
            }
        }
        assertEquals(primaryKey(table), meta.getPrimaryKeys());
        assertNotNull(meta.getCreateSql());
        assertTrue(meta.getCreateSql().startsWith("CREATE TABLE \"" + SCHEMA + "\".\"" + table + "\" ("),
                meta.getCreateSql());
    }

    @Test
    void keyedTableCarriesCommentsDefaultsAndIndexes() {
        SchemaTableMeta meta = runtime.jdbcMetadata(ProductTypeEnum.GREENPLUM)
                .queryTableMeta(url(), user(), password(), SCHEMA, "keyed_rows");

        assertEquals("keyed rows", meta.getRemarks());
        assertEquals("display name", meta.getColumns().get(2).getRemarks());
        assertEquals(List.of("code", "id"), meta.getPrimaryKeys());
        assertTrue(meta.getCreateSql().contains("\"name\" character varying(64) DEFAULT 'x'::character varying NOT NULL"),
                meta.getCreateSql());
        assertTrue(meta.getCreateSql().contains("CONSTRAINT \"keyed_rows_pkey\" PRIMARY KEY (code, id)"),
                meta.getCreateSql());
        assertTrue(meta.getCreateSql().contains("DISTRIBUTED BY (id);\nCREATE INDEX keyed_rows_name_idx ON " + SCHEMA
                + ".keyed_rows USING btree (name)"), meta.getCreateSql());
        assertTrue(meta.getIndexes().stream().anyMatch(index -> "keyed_rows_name_idx".equals(index.indexName())));
    }

    @Test
    void platformListsTablesIncludingPartitionRoots() {
        var names = runtime.jdbcMetadata(ProductTypeEnum.GREENPLUM).queryTableList(url(), user(), password(), SCHEMA)
                .stream().filter(table -> !table.isViewTable()).map(TableDescription::getTableName).toList();

        assertTrue(names.containsAll(List.of("plain_rows", "keyed_rows", "part_rows", "aoco_rows", "sub_rows")),
                names.toString());
    }

    /** 生成的建表语句在另一个模式里执行后，再读一次得到同样的语句：预览里写出来的内容没有丢。 */
    @ParameterizedTest
    @ValueSource(strings = {"plain_rows", "keyed_rows", "part_rows", "aoco_rows", "aorow_rows", "copied_rows",
            "legacy_rows", "sub_rows"})
    void generatedDdlRecreatesTheSameStructure(String table) throws Exception {
        String ddl = GreenplumNativeTables.ddl(connection, SCHEMA, table, 60);
        assertFalse(ddl.contains("-- 说明"), ddl);

        sql(ddl.replace(SCHEMA, REPLAY));

        // 回放时每个子分区的存储参数是显式写出的，服务端再反解析会在右括号前多一个空格，除此之外应逐字相同。
        assertEquals(ddl, GreenplumNativeTables.ddl(connection, REPLAY, table, 60).replace(REPLAY, SCHEMA)
                .replace("' )", "')"));
        assertEquals(catalogShape(SCHEMA, table), catalogShape(REPLAY, table));
    }

    @Test
    void storageDistributionAndPartitionClausesComeFromTheCatalog() {
        String aoco = GreenplumNativeTables.ddl(connection, SCHEMA, "aoco_rows", 60);
        assertTrue(aoco.contains("\"v\" text ENCODING (compresstype=zlib, compresslevel=5, blocksize=32768)"), aoco);
        assertTrue(aoco.contains(") WITH (appendonly=true, orientation=column, compresstype=zlib, compresslevel=1)\n"
                + "DISTRIBUTED BY (id);\nCREATE INDEX aoco_rows_bm ON " + SCHEMA + ".aoco_rows USING bitmap (n)"), aoco);
        assertTrue(GreenplumNativeTables.ddl(connection, SCHEMA, "plain_rows", 60).endsWith(")\nDISTRIBUTED RANDOMLY"));
        assertTrue(GreenplumNativeTables.ddl(connection, SCHEMA, "legacy_rows", 60)
                .endsWith(")\nDISTRIBUTED BY (id cdbhash_int4_ops)"));
        String copied = GreenplumNativeTables.ddl(connection, SCHEMA, "copied_rows", 60);
        assertTrue(copied.contains("\"v\" text COLLATE pg_catalog.\"C\""), copied);
        assertTrue(copied.contains(")\nDISTRIBUTED REPLICATED;\nCREATE RULE keep_rows AS"), copied);
        String part = GreenplumNativeTables.ddl(connection, SCHEMA, "part_rows", 60);
        assertTrue(part.contains(")\nDISTRIBUTED BY (id)\nPARTITION BY RANGE(dt)"), part);
        assertTrue(part.contains("DEFAULT PARTITION other  WITH (tablename='part_rows_1_prt_other', appendonly='false')"),
                part);
        String sub = GreenplumNativeTables.ddl(connection, SCHEMA, "sub_rows", 60);
        assertTrue(sub.contains("SUBPARTITION BY LIST(r)"), sub);
        assertTrue(sub.contains(";\nALTER TABLE \"" + SCHEMA + "\".\"sub_rows\" ALTER PARTITION FOR (RANK(1)) \n"
                + "SET SUBPARTITION TEMPLATE"), sub);
        assertFalse(sub.contains("ALTER TABLE sub_rows") || sub.contains("ALTER TABLE " + SCHEMA + ".sub_rows"), sub);
    }

    @Test
    void typesOutsideTheGreenplum7WhitelistAreStillDescribed() {
        String ddl = GreenplumNativeTables.ddl(connection, SCHEMA, "typed_rows", 60);

        assertTrue(ddl.contains("\"id\" integer DEFAULT nextval('" + SCHEMA + ".typed_rows_id_seq'::regclass) NOT NULL")
                || ddl.contains("\"id\" integer DEFAULT nextval('typed_rows_id_seq'::regclass) NOT NULL"), ddl);
        for (String column : List.of("\"u\" uuid", "\"j\" json", "\"iv\" interval", "\"arr\" integer[]", "\"b\" bit(3)",
                "\"t\" time(2) without time zone", "\"m\" money")) {
            assertTrue(ddl.contains(column), ddl);
        }
        assertTrue(ddl.contains(";\nALTER TABLE \"" + SCHEMA + "\".\"typed_rows\" ADD CONSTRAINT \"late_ck\" CHECK ((id > 0)) NOT VALID"),
                ddl);
    }

    @Test
    void childPartitionsAndExternalTablesAreRefusedWithTheReason() {
        var child = assertThrows(IllegalStateException.class,
                () -> GreenplumNativeTables.ddl(connection, SCHEMA, "part_rows_1_prt_other", 60));
        assertEquals("Greenplum 6 的表 " + SCHEMA + ".part_rows_1_prt_other 是分区表 " + SCHEMA
                + ".part_rows 的子分区，结构由根表的建表语句给出，请选择分区根表", child.getMessage());

        var external = assertThrows(IllegalStateException.class,
                () -> GreenplumNativeTables.ddl(connection, SCHEMA, "ext_rows", 60));
        assertEquals("Greenplum 6 的表 " + SCHEMA + ".ext_rows 是外部表，平台只读取堆表和追加优化表的结构",
                external.getMessage());

        assertThrows(IllegalArgumentException.class,
                () -> GreenplumNativeTables.ddl(connection, SCHEMA, "missing_rows", 60));

        var throughPlatform = assertThrows(RuntimeException.class, () -> runtime.jdbcMetadata(ProductTypeEnum.GREENPLUM)
                .queryTableMeta(url(), user(), password(), SCHEMA, "part_rows_1_prt_other"));
        assertTrue(throughPlatform.getMessage().contains("的子分区"), throughPlatform.getMessage());
    }

    @Test
    void viewsStillUseTheViewDefinitionPath() {
        SchemaTableMeta meta = runtime.jdbcMetadata(ProductTypeEnum.GREENPLUM)
                .queryTableMeta(url(), user(), password(), SCHEMA, "plain_view");

        assertEquals("VIEW", meta.getTableType());
        assertEquals(List.of("id", "name"), meta.getColumns().stream().map(ColumnDescription::getFieldName).toList());
        assertTrue(meta.getCreateSql().contains("plain_rows"), meta.getCreateSql());
    }

    @Test
    void partitionDriftThatTheRootStatementCannotExpressIsAnnotated() throws Exception {
        sql("CREATE INDEX part_rows_only_child ON " + SCHEMA + ".part_rows_1_prt_other (region)");
        try {
            String ddl = GreenplumNativeTables.ddl(connection, SCHEMA, "part_rows", 60);
            assertTrue(ddl.endsWith(";\n-- 说明：有 1 个子分区的索引数量与根表不一致，上面的语句只包含根表上的索引"), ddl);
        } finally {
            sql("DROP INDEX " + SCHEMA + ".part_rows_only_child");
        }
    }

    /** information_schema.columns：列名、udt_name、是否可空、字符长度、数值精度、小数位数、小数秒位数。 */
    private static List<String[]> dictionary(String table) throws SQLException {
        var result = new ArrayList<String[]>();
        try (var statement = connection.prepareStatement(
                "SELECT column_name,udt_name,is_nullable,character_maximum_length,numeric_precision,numeric_scale,"
                        + "datetime_precision FROM information_schema.columns WHERE table_schema=? AND table_name=? "
                        + "ORDER BY ordinal_position")) {
            statement.setString(1, SCHEMA);
            statement.setString(2, table);
            try (var rows = statement.executeQuery()) {
                while (rows.next()) {
                    var row = new String[7];
                    for (int index = 0; index < row.length; index++) {
                        row[index] = rows.getString(index + 1);
                    }
                    result.add(row);
                }
            }
        }
        return result;
    }

    /** pg_constraint 里的主键字段，按键内顺序。 */
    private static List<String> primaryKey(String table) throws SQLException {
        var result = new ArrayList<String>();
        try (var statement = connection.prepareStatement(
                "SELECT a.attname FROM pg_catalog.pg_constraint c JOIN pg_catalog.pg_class r ON r.oid=c.conrelid "
                        + "JOIN pg_catalog.pg_namespace n ON n.oid=r.relnamespace "
                        + "JOIN generate_series(1,32) k(pos) ON k.pos<=array_upper(c.conkey,1) "
                        + "JOIN pg_catalog.pg_attribute a ON a.attrelid=r.oid AND a.attnum=c.conkey[k.pos] "
                        + "WHERE c.contype='p' AND n.nspname=? AND r.relname=? ORDER BY k.pos")) {
            statement.setString(1, SCHEMA);
            statement.setString(2, table);
            try (var rows = statement.executeQuery()) {
                while (rows.next()) {
                    result.add(rows.getString(1));
                }
            }
        }
        return result;
    }

    /** 与建表语句无关的另一份目录快照：字段、存储、分布、约束、索引和分区规则，用来确认回放出的表确实同构。 */
    private static List<String> catalogShape(String schema, String table) throws SQLException {
        var result = new ArrayList<String>();
        String relation = "(SELECT c.oid FROM pg_catalog.pg_class c JOIN pg_catalog.pg_namespace n ON n.oid=c.relnamespace"
                + " WHERE n.nspname='" + schema + "' AND c.relname='" + table + "')";
        for (String query : List.of(
                "SELECT a.attnum||' '||a.attname||' '||pg_catalog.format_type(a.atttypid,a.atttypmod)||' '||a.attnotnull"
                        + "||' '||a.attcollation FROM pg_catalog.pg_attribute a WHERE a.attrelid=" + relation
                        + " AND a.attnum>0 AND NOT a.attisdropped ORDER BY a.attnum",
                "SELECT c.relstorage||' '||coalesce(c.reloptions::text,'')||' '||p.policytype||' '||p.distkey::text||' '"
                        + "||p.distclass::text FROM pg_catalog.pg_class c JOIN pg_catalog.gp_distribution_policy p"
                        + " ON p.localoid=c.oid WHERE c.oid=" + relation,
                "SELECT contype||' '||conkey::text||' '||convalidated FROM pg_catalog.pg_constraint WHERE conrelid="
                        + relation + " ORDER BY 1",
                "SELECT i.indkey::text||' '||i.indisunique||' '||a.amname FROM pg_catalog.pg_index i"
                        + " JOIN pg_catalog.pg_class x ON x.oid=i.indexrelid JOIN pg_catalog.pg_am a ON a.oid=x.relam"
                        + " WHERE i.indrelid=" + relation + " ORDER BY 1",
                "SELECT p.parlevel||' '||p.parkind||' '||p.paratts::text||' '||p.paristemplate||' '||r.parname||' '"
                        + "||r.parruleord||' '||r.parisdefault||' '||coalesce(pg_catalog.pg_get_expr(r.parrangestart,0),'')"
                        + "||' '||coalesce(pg_catalog.pg_get_expr(r.parrangeend,0),'')||' '"
                        + "||coalesce(pg_catalog.pg_get_expr(r.parlistvalues,0),'')||' '"
                        + "||coalesce((SELECT k.relname FROM pg_catalog.pg_class k WHERE k.oid=r.parchildrelid),'')"
                        + " FROM pg_catalog.pg_partition p JOIN pg_catalog.pg_partition_rule r ON r.paroid=p.oid"
                        + " WHERE p.parrelid=" + relation + " ORDER BY 1")) {
            try (var statement = connection.createStatement(); var rows = statement.executeQuery(query)) {
                while (rows.next()) {
                    result.add(rows.getString(1));
                }
            }
            result.add("--");
        }
        return result;
    }

    private static String single(String query) throws SQLException {
        try (var statement = connection.createStatement(); var rows = statement.executeQuery(query)) {
            assertTrue(rows.next());
            return rows.getString(1);
        }
    }

    private static void sql(String... statements) throws SQLException {
        try (var statement = connection.createStatement()) {
            statement.setQueryTimeout(120);
            for (String sql : statements) {
                statement.execute(sql);
            }
        }
    }

    private static String url() {
        return System.getProperty("datahub.test.greenplum6.url");
    }

    private static String user() {
        return System.getProperty("datahub.test.greenplum6.user", "gpadmin");
    }

    private static String password() {
        String password = System.getenv("DATAHUB_GREENPLUM6_TEST_PASSWORD");
        return password == null ? "" : password;
    }
}
