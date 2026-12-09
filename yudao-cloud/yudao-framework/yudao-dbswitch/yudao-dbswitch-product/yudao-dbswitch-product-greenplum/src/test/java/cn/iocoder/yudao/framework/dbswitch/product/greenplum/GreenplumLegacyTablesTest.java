package cn.iocoder.yudao.framework.dbswitch.product.greenplum;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.sql.SQLException;
import java.util.List;

import static cn.iocoder.yudao.framework.dbswitch.product.greenplum.ScriptedCatalog.row;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 用回放的目录行核对版本分支和 Greenplum 6 的建表语句渲染，不代表实库验证；
 * 实库核对见 {@code GreenplumLegacyTablesGreenplum6Test}。
 */
class GreenplumLegacyTablesTest {

    private static final String GP6 = "PostgreSQL 9.4.24 (Greenplum Database 6.8.1 build commit:7118e8a) on x86_64-unknown-linux-gnu";

    private static final String GP7 = "PostgreSQL 12.12 (Greenplum Database 7.1.0 build dev) on x86_64-pc-linux-gnu";

    /** Greenplum 7（PostgreSQL 12）才有、Greenplum 6 上不存在的目录对象。 */
    private static final List<String> GP7_ONLY = List.of("pg_control_system", "relispartition", "relrowsecurity",
            "relpartbound", "pg_policy", "attidentity", "attgenerated", "indnkeyatts", "collprovider", "prokind",
            "pg_catalog.pg_am");

    @Test
    void versionIsTakenFromTheServerReportedProductVersion() {
        assertEquals(new GreenplumServerVersion(6, 8, "Greenplum 6.8"), GreenplumServerVersion.parse(GP6));
        assertEquals(new GreenplumServerVersion(7, 1, "Greenplum 7.1"), GreenplumServerVersion.parse(GP7));
        assertEquals(0, GreenplumServerVersion.parse("PostgreSQL 16.4 on aarch64-unknown-linux-musl").major());
        assertEquals(0, GreenplumServerVersion.parse(null).major());
        assertEquals(80, GreenplumServerVersion.parse("x".repeat(500)).label().length());
    }

    @Test
    void greenplum6PlainTableUsesOnlyItsOwnCatalogs() {
        var catalog = greenplum6(relation("h", null, "DISTRIBUTED RANDOMLY", false),
                row("id", "bigint", false, null, null, null),
                row("name", "character varying(50)", false, null, null, null),
                row("amount", "numeric(12,4)", false, null, null, null));
        catalog.on("pg_get_constraintdef(oid)").on("pg_get_triggerdef");

        assertEquals("""
                CREATE TABLE "app"."orders" (
                  "id" bigint,
                  "name" character varying(50),
                  "amount" numeric(12,4)
                )
                DISTRIBUTED RANDOMLY""", GreenplumNativeTables.ddl(catalog.connection(), "app", "orders", 30));
        assertEquals(5, catalog.issued().size());
        for (String sql : catalog.issued()) {
            for (String absent : GP7_ONLY) {
                assertFalse(sql.contains(absent), () -> "Greenplum 6 分支不应查询 " + absent + "：" + sql);
            }
        }
    }

    @Test
    void greenplum6KeysDefaultsStorageAndDependentsAreRenderedFromServerDeparse() {
        var catalog = greenplum6(
                relation("c", new Object[]{"appendonly=true", "orientation=column", "compresstype=zlib", "compresslevel=1"},
                        "DISTRIBUTED BY (id)", false),
                row("id", "bigint", true, null, new Object[]{"compresstype=zlib", "compresslevel=1", "blocksize=32768"}, null),
                row("code", "character(8)", true, null, new Object[]{"compresstype=none", "blocksize=32768"}, "pg_catalog.\"C\""),
                row("created", "timestamp(3) with time zone", false, "now()", new Object[]{"compresstype=none"}, null));
        catalog.on("pg_get_constraintdef(oid)", row("orders_pkey", true, "PRIMARY KEY (id, code)"),
                        row("qty_ck", true, "CHECK ((id >= 0))"), row("later_ck", false, "CHECK ((id < 9)) NOT VALID"))
                .on("pg_get_triggerdef", row(1, "orders_bm", "CREATE INDEX orders_bm ON app.orders USING bitmap (code)"),
                        row(2, "keep", "CREATE RULE keep AS\n    ON DELETE TO app.orders DO INSTEAD NOTHING;"));

        assertEquals("""
                CREATE TABLE "app"."orders" (
                  "id" bigint NOT NULL ENCODING (compresstype=zlib, compresslevel=1, blocksize=32768),
                  "code" character(8) COLLATE pg_catalog."C" NOT NULL ENCODING (compresstype=none, blocksize=32768),
                  "created" timestamp(3) with time zone DEFAULT now() ENCODING (compresstype=none),
                  CONSTRAINT "orders_pkey" PRIMARY KEY (id, code),
                  CONSTRAINT "qty_ck" CHECK ((id >= 0))
                ) WITH (appendonly=true, orientation=column, compresstype=zlib, compresslevel=1)
                DISTRIBUTED BY (id);
                ALTER TABLE "app"."orders" ADD CONSTRAINT "later_ck" CHECK ((id < 9)) NOT VALID;
                CREATE INDEX orders_bm ON app.orders USING bitmap (code);
                CREATE RULE keep AS
                    ON DELETE TO app.orders DO INSTEAD NOTHING""",
                GreenplumNativeTables.ddl(catalog.connection(), "app", "orders", 30));
    }

    @Test
    void greenplum6PartitionRootCarriesTheServerPartitionClauseAndQualifiedTemplates() {
        var catalog = greenplum6(relation("h", null, "DISTRIBUTED BY (id)", true),
                row("id", "bigint", true, null, null, null), row("dt", "date", true, null, null, null));
        String definition = "PARTITION BY RANGE(dt) \n          (\n          START ('2026-01-01'::date) END ('2026-02-01'::date)"
                + " WITH (tablename='orders_1_prt_2', appendonly='false')\n          )";
        String template = "ALTER TABLE orders ALTER PARTITION FOR (RANK(1)) \nSET SUBPARTITION TEMPLATE \n          (\n"
                + "          START (1) END (2)\n          );\n\nALTER TABLE app.orders \nSET SUBPARTITION TEMPLATE \n          (\n"
                + "          SUBPARTITION e VALUES('e')\n          )\n";
        catalog.on("pg_get_constraintdef(oid)", row("orders_pkey", true, "PRIMARY KEY (id, dt)"))
                .on("pg_get_partition_def(", row(definition, template, 1L, 2L)).on("pg_get_triggerdef");

        String ddl = GreenplumNativeTables.ddl(catalog.connection(), "app", "orders", 30);

        assertTrue(ddl.startsWith("CREATE TABLE \"app\".\"orders\" (\n  \"id\" bigint NOT NULL,\n  \"dt\" date NOT NULL,\n"
                + "  CONSTRAINT \"orders_pkey\" PRIMARY KEY (id, dt)\n)\nDISTRIBUTED BY (id)\n" + definition + ";\n"), ddl);
        assertTrue(ddl.contains(";\nALTER TABLE \"app\".\"orders\" ALTER PARTITION FOR (RANK(1)) \nSET SUBPARTITION TEMPLATE"),
                ddl);
        assertTrue(ddl.contains(";\n\nALTER TABLE \"app\".\"orders\" \nSET SUBPARTITION TEMPLATE"), ddl);
        assertFalse(ddl.contains("ALTER TABLE orders") || ddl.contains("ALTER TABLE app.orders"), ddl);
        assertTrue(ddl.endsWith(";\n-- 说明：有 1 个子分区是外部表，外部表的定义不在上面的语句里"
                + "\n-- 说明：有 2 个子分区的索引数量与根表不一致，上面的语句只包含根表上的索引"), ddl);
    }

    @Test
    void greenplum6UnloggedOidsAndTablespaceAreKept() {
        var catalog = new ScriptedCatalog().on("SELECT pg_catalog.version()", row(GP6))
                .on("pg_get_table_distributedby", row(16384L, "r", "h", "u", true, new Object[]{"fillfactor=70"},
                        "fast_disk", "DISTRIBUTED REPLICATED", false, null, false, "app", "orders"))
                .on("a.attcollation<>t.typcollation", row("id", "integer", false, null, null, null))
                .on("pg_get_constraintdef(oid)").on("pg_get_triggerdef");

        assertEquals("""
                CREATE UNLOGGED TABLE "app"."orders" (
                  "id" integer
                ) WITH (fillfactor=70, oids=true) TABLESPACE fast_disk
                DISTRIBUTED REPLICATED""", GreenplumNativeTables.ddl(catalog.connection(), "app", "orders", 30));
    }

    @Test
    void greenplum6RejectsRelationsOneCreateTableCannotExpressAndSaysWhy() {
        assertEquals("Greenplum 6 的表 app.orders 是分区表 app.sales 的子分区，结构由根表的建表语句给出，请选择分区根表",
                rejected(row(16384L, "r", "h", "p", false, null, null, "DISTRIBUTED BY (id)", false, "app.sales", true,
                        "app", "orders")));
        assertEquals("Greenplum 6 的表 app.orders 通过 INHERITS 继承自其他表，无法用单独一条建表语句表达",
                rejected(row(16384L, "r", "h", "p", false, null, null, "DISTRIBUTED BY (id)", false, null, true,
                        "app", "orders")));
        assertEquals("Greenplum 6 的表 app.orders 是外部表，平台只读取堆表和追加优化表的结构",
                rejected(row(16384L, "r", "x", "p", false, null, null, null, false, null, false, "app", "orders")));
        assertEquals("Greenplum 6 的表 app.orders 不是普通表（relkind=v）",
                rejected(row(16384L, "v", "v", "p", false, null, null, null, false, null, false, "app", "orders")));
        assertEquals("Greenplum 6 的表 app.orders 是临时表（relpersistence=t）",
                rejected(row(16384L, "r", "h", "t", false, null, null, "DISTRIBUTED BY (id)", false, null, false,
                        "app", "orders")));
        assertEquals("Greenplum 6 的表 app.orders 的存储参数无法原样渲染",
                rejected(row(16384L, "r", "h", "p", false, new Object[]{"x=a b"}, null, "DISTRIBUTED BY (id)", false,
                        null, false, "app", "orders")));
    }

    @Test
    void greenplum6MissingTableKeepsTheNotFoundContract() {
        var catalog = new ScriptedCatalog().on("SELECT pg_catalog.version()", row(GP6))
                .on("pg_get_table_distributedby");

        assertThrows(IllegalArgumentException.class,
                () -> GreenplumNativeTables.ddl(catalog.connection(), "app", "orders", 30));
    }

    @Test
    void greenplum7StillRunsItsOriginalCatalogQueriesAndRendering() {
        var catalog = new ScriptedCatalog().on("SELECT pg_catalog.version()", row(GP7))
                .on("FROM pg_catalog.pg_control_system()", row(GP7, "app_db", "7300000000000000001"))
                .on("NOT c.relispartition", row(16384L, "heap", null, "p", "1", null, true, true, 16390L))
                .on("a.attidentity,a.attgenerated",
                        row(1, "id", "bigint", true, null, null, "", "", "pg_catalog", true, null),
                        row(2, "note", "text", false, null, null, "", "", "pg_catalog", true, null))
                .on("FROM pg_catalog.pg_constraint WHERE conrelid=?",
                        row("p", new Object[]{(short) 1}, null, true, false, false))
                .on("i.indnkeyatts<>i.indnatts")
                .on("SELECT attnum,attname FROM pg_catalog.pg_attribute", row(1, "id"), row(2, "note"))
                .on("pg_catalog.pg_get_indexdef(i.indexrelid),a.amname");

        assertEquals("CREATE TABLE \"app\".\"orders\" (\"id\" bigint NOT NULL,\"note\" text,PRIMARY KEY (\"id\"))"
                + " USING heap DISTRIBUTED BY (\"id\")", GreenplumNativeTables.ddl(catalog.connection(), "app", "orders", 30));
        assertEquals(8, catalog.issued().size());
        assertEquals("SELECT version(),current_database(),system_identifier::text FROM pg_catalog.pg_control_system()",
                catalog.issued().get(1));
        assertTrue(catalog.issued().get(2).contains("NOT c.relrowsecurity AND c.relpartbound IS NULL"));
        assertTrue(catalog.issued().get(2).contains("pg_catalog.pg_policy"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"PostgreSQL 8.3.23 (Greenplum Database 5.28.4 build commit:abc) on x86_64",
            "PostgreSQL 16.4 on aarch64-unknown-linux-musl, compiled by gcc"})
    void otherVersionsAreRefusedWithTheReportedVersion(String version) {
        var catalog = new ScriptedCatalog().on("SELECT pg_catalog.version()", row(version));

        var failure = assertThrows(IllegalStateException.class,
                () -> GreenplumNativeTables.ddl(catalog.connection(), "app", "orders", 30));

        assertTrue(failure.getMessage().startsWith("Greenplum 表结构读取只支持 6 和 7 两个大版本，服务端报告的是："),
                failure.getMessage());
        assertTrue(failure.getMessage().contains(version.contains("Greenplum") ? "Greenplum 5.28" : "PostgreSQL 16.4"),
                failure.getMessage());
        assertEquals(1, catalog.issued().size());
    }

    @Test
    void catalogFailureNamesTheTableStateAndServerMessageWithoutConnectionSecrets() {
        var leaked = new SQLException("ERROR: permission denied for relation pg_partition while using "
                + "jdbc:postgresql://10.1.2.3:5432/acc?user=etl&password=S3cret! (password=S3cret!)\n  Position: 412",
                "42501");
        var catalog = new ScriptedCatalog().on("SELECT pg_catalog.version()", row(GP6))
                .fail("pg_get_table_distributedby", leaked);

        var failure = assertThrows(IllegalStateException.class,
                () -> GreenplumNativeTables.ddl(catalog.connection(), "app", "orders", 30));

        assertEquals("读取 Greenplum 6.8 的表 app.orders 的结构失败（SQLSTATE 42501）："
                + "ERROR: permission denied for relation pg_partition while using <地址已隐藏> (password=<已隐藏>)",
                failure.getMessage());
        assertEquals(null, failure.getCause());
        assertFalse(failure.getMessage().contains("S3cret"));
        assertFalse(failure.getMessage().contains("10.1.2.3"));
    }

    @Test
    void versionQueryFailureIsReportedAsSuch() {
        var catalog = new ScriptedCatalog().fail("SELECT pg_catalog.version()",
                new SQLException("An I/O error occurred while sending to the backend.", "08006"));

        var failure = assertThrows(IllegalStateException.class,
                () -> GreenplumNativeTables.ddl(catalog.connection(), "app", "orders", 30));

        assertEquals("读取 Greenplum 服务端版本失败（SQLSTATE 08006）：An I/O error occurred while sending to the backend.",
                failure.getMessage());
    }

    private static ScriptedCatalog greenplum6(Object[] relation, Object[]... columns) {
        return new ScriptedCatalog().on("SELECT pg_catalog.version()", row(GP6))
                .on("pg_get_table_distributedby", relation).on("a.attcollation<>t.typcollation", columns);
    }

    private static Object[] relation(String storage, Object[] options, String distribution, boolean partitionRoot) {
        return row(16384L, "r", storage, "p", false, options, null, distribution, partitionRoot, null, false, "app",
                "orders");
    }

    private static String rejected(Object[] relation) {
        var catalog = new ScriptedCatalog().on("SELECT pg_catalog.version()", row(GP6))
                .on("pg_get_table_distributedby", relation);
        return assertThrows(IllegalStateException.class,
                () -> GreenplumNativeTables.ddl(catalog.connection(), "app", "orders", 30)).getMessage();
    }
}
