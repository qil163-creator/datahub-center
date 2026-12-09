package cn.iocoder.yudao.framework.dbswitch.core.database;

import cn.iocoder.yudao.framework.dbswitch.common.config.DbSwitchOptions;
import cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum;
import cn.iocoder.yudao.framework.dbswitch.core.model.ColumnDescription;
import cn.iocoder.yudao.framework.dbswitch.data.runtime.DbSwitchRuntime;
import cn.iocoder.yudao.framework.dbswitch.spi.DbSwitchProductRegistry;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 在真实 StarRocks 上核对列元数据和主键：非空、DATETIME 小数秒位数对照 information_schema.columns，
 * 主键对照 information_schema.tables_config 的表模型和 COLUMN_KEY，类型名对照 DESC 的原生类型
 * （information_schema 自身把 BOOLEAN 报成 tinyint(1)、LARGEINT 报成 bigint(20) unsigned）。
 */
@Timeout(120)
@EnabledIfSystemProperty(named = "datahub.test.starrocks.url", matches = "jdbc:mysql://127[.]0[.]0[.]1:[0-9]+/")
class StarrocksColumnMetadataStarrocksTest {

    private static final String SCHEMA = "sr_meta_" + UUID.randomUUID().toString().replace("-", "");
    private static final List<String> RELATIONS =
            List.of("detail_rows", "primary_rows", "unique_rows", "aggregate_rows", "detail_view");
    private static final String TAIL = " DISTRIBUTED BY HASH(id) BUCKETS 1 PROPERTIES('replication_num'='1')";

    private static Connection connection;

    @BeforeAll
    static void createRelations() throws Exception {
        connection = DriverManager.getConnection(url(), user(), password());
        sql("CREATE DATABASE " + SCHEMA,
                "CREATE TABLE " + SCHEMA + ".detail_rows (id BIGINT NOT NULL, name VARCHAR(50) NOT NULL,"
                        + " flag BOOLEAN NULL, flag_required BOOLEAN NOT NULL, big LARGEINT NULL,"
                        + " big_required LARGEINT NOT NULL, tiny TINYINT NULL, tiny_one TINYINT(1) NULL,"
                        + " created DATETIME NOT NULL, updated DATETIME NULL, amount DECIMAL(20,4) NULL,"
                        + " born DATE NOT NULL, ratio DOUBLE, note STRING, payload VARBINARY,"
                        + " quantity INT NOT NULL DEFAULT \"7\") DUPLICATE KEY(id, name)" + TAIL,
                "CREATE TABLE " + SCHEMA + ".primary_rows (zone VARCHAR(8) NOT NULL, id BIGINT NOT NULL,"
                        + " code VARCHAR(20) NOT NULL, flag BOOLEAN NOT NULL, big LARGEINT, updated DATETIME)"
                        + " PRIMARY KEY(zone, id, code)" + TAIL,
                "CREATE TABLE " + SCHEMA + ".unique_rows (id BIGINT NOT NULL, code VARCHAR(20) NOT NULL, v INT)"
                        + " UNIQUE KEY(id, code)" + TAIL,
                "CREATE TABLE " + SCHEMA + ".aggregate_rows (id BIGINT NOT NULL, code VARCHAR(20) NOT NULL,"
                        + " total BIGINT SUM) AGGREGATE KEY(id, code)" + TAIL,
                "CREATE VIEW " + SCHEMA + ".detail_view AS SELECT id, flag, big, created, updated FROM "
                        + SCHEMA + ".detail_rows");
    }

    @AfterAll
    static void dropRelations() throws Exception {
        if (connection != null) {
            try {
                sql("DROP DATABASE IF EXISTS " + SCHEMA + " FORCE");
            } finally {
                connection.close();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void nullabilityMatchesInformationSchema(boolean fullMetadata) throws Exception {
        for (String relation : RELATIONS) {
            var catalog = catalog(relation, "IS_NULLABLE");
            var columns = read(fullMetadata, relation);
            assertEquals(new ArrayList<>(catalog.keySet()), columns.stream().map(ColumnDescription::getFieldName).toList());
            for (var column : columns) {
                assertEquals("YES".equals(catalog.get(column.getFieldName())), column.isNullable(),
                        relation + "." + column.getFieldName());
            }
        }
        var detail = byName(read(fullMetadata, "detail_rows"));
        for (String required : List.of("id", "name", "flag_required", "big_required", "created", "born", "quantity")) {
            assertFalse(detail.get(required).isNullable(), required);
        }
        for (String optional : List.of("flag", "big", "tiny", "updated", "amount", "ratio", "note", "payload")) {
            assertTrue(detail.get(optional).isNullable(), optional);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void datetimeScaleMatchesInformationSchema(boolean fullMetadata) throws Exception {
        int checked = 0;
        for (String relation : RELATIONS) {
            var types = catalog(relation, "DATA_TYPE");
            var precisions = catalog(relation, "DATETIME_PRECISION");
            for (var column : read(fullMetadata, relation)) {
                if ("datetime".equals(types.get(column.getFieldName()))) {
                    assertEquals("6", precisions.get(column.getFieldName()));
                    assertEquals(6, column.getScaleSize(), relation + "." + column.getFieldName());
                    assertEquals(java.sql.Types.TIMESTAMP, column.getFieldType());
                    checked++;
                }
            }
        }
        assertEquals(5, checked);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void booleanAndLargeintKeepTheirNativeTypeNames(boolean fullMetadata) throws Exception {
        for (String relation : List.of("detail_rows", "primary_rows", "detail_view")) {
            var described = describedKinds(relation);
            for (var column : read(fullMetadata, relation)) {
                String kind = described.get(column.getFieldName());
                if (kind.equals("boolean") || kind.equals("largeint")) {
                    assertEquals(kind.toUpperCase(Locale.ROOT), column.getFieldTypeName(),
                            relation + "." + column.getFieldName());
                }
            }
        }
        var detail = byName(read(fullMetadata, "detail_rows"));
        assertEquals("BOOLEAN", detail.get("flag").getFieldTypeName());
        assertEquals("BOOLEAN", detail.get("flag_required").getFieldTypeName());
        assertEquals("LARGEINT", detail.get("big").getFieldTypeName());
        assertEquals("LARGEINT", detail.get("big_required").getFieldTypeName());
        // 声明成 TINYINT(1) 的整数列在库内仍是 tinyint，不能被当成布尔。
        assertEquals("tinyint", detail.get("tiny").getFieldTypeName().toLowerCase(Locale.ROOT));
        assertEquals("tinyint", detail.get("tiny_one").getFieldTypeName().toLowerCase(Locale.ROOT));
    }

    @Test
    void fullMetadataTypeNamesMatchDescribeForEveryColumn() throws Exception {
        for (String relation : RELATIONS) {
            var described = describedKinds(relation);
            for (var column : read(true, relation)) {
                assertEquals(described.get(column.getFieldName()),
                        column.getFieldTypeName().toLowerCase(Locale.ROOT), relation + "." + column.getFieldName());
            }
        }
    }

    @Test
    void onlyThePrimaryKeyModelReportsPrimaryKeys() throws Exception {
        var product = DbSwitchProductRegistry.discover().metadata(ProductTypeEnum.STARROCKS);
        Map<String, String> models = new LinkedHashMap<>();
        for (String relation : RELATIONS) {
            models.put(relation, tableModel(relation));
            assertEquals(catalogPrimaryKeys(relation), product.queryTablePrimaryKeys(connection, SCHEMA, relation),
                    relation);
        }
        assertEquals(Map.of("detail_rows", "DUP_KEYS", "primary_rows", "PRIMARY_KEYS", "unique_rows", "UNIQUE_KEYS",
                "aggregate_rows", "AGG_KEYS", "detail_view", ""), models);
        assertEquals(List.of(), product.queryTablePrimaryKeys(connection, SCHEMA, "detail_rows"));
        assertEquals(List.of("zone", "id", "code"), product.queryTablePrimaryKeys(connection, SCHEMA, "primary_rows"));
        assertEquals(List.of(), product.queryTablePrimaryKeys(connection, SCHEMA, "unique_rows"));
        assertEquals(List.of(), product.queryTablePrimaryKeys(connection, SCHEMA, "aggregate_rows"));
        assertEquals(List.of(), product.queryTablePrimaryKeys(connection, SCHEMA, "detail_view"));
        assertTrue(connection.getAutoCommit());
        assertFalse(connection.isClosed());
    }

    /** 平台读表结构走的入口：按地址和账号新建连接后读取列和主键。 */
    @Test
    void jdbcMetadataServiceReturnsTheCorrectedFacts() throws Exception {
        try (var runtime = new DbSwitchRuntime(DbSwitchProductRegistry.discover(),
                new DbSwitchOptions(128L * 1024 * 1024, true, false, 30, 0, 300000, 30000, 0), null)) {
            var service = runtime.jdbcMetadata(ProductTypeEnum.STARROCKS);
            var detail = service.queryTableMeta(url() + SCHEMA, user(), password(), SCHEMA, "detail_rows");
            assertEquals(List.of(), detail.getPrimaryKeys());
            var columns = byName(detail.getColumns());
            assertFalse(columns.get("id").isNullable());
            assertFalse(columns.get("created").isNullable());
            assertTrue(columns.get("updated").isNullable());
            assertEquals(6, columns.get("created").getScaleSize());
            assertEquals("BOOLEAN", columns.get("flag").getFieldTypeName());
            assertEquals("LARGEINT", columns.get("big").getFieldTypeName());
            var primary = service.queryTableMeta(url() + SCHEMA, user(), password(), SCHEMA, "primary_rows");
            assertEquals(List.of("zone", "id", "code"), primary.getPrimaryKeys());
            assertFalse(byName(primary.getColumns()).get("flag").isNullable());
        }
    }

    private static List<ColumnDescription> read(boolean fullMetadata, String relation) {
        var product = DbSwitchProductRegistry.discover().metadata(ProductTypeEnum.STARROCKS);
        return fullMetadata ? product.queryTableColumnMeta(connection, SCHEMA, relation)
                : product.queryTableColumnMetaOnly(connection, SCHEMA, relation);
    }

    private static Map<String, ColumnDescription> byName(List<ColumnDescription> columns) {
        var result = new LinkedHashMap<String, ColumnDescription>();
        columns.forEach(column -> result.put(column.getFieldName(), column));
        return result;
    }

    /** information_schema.columns 中某一列事实，按字段顺序返回；NULL 保持为 null。 */
    private static Map<String, String> catalog(String relation, String fact) throws SQLException {
        var result = new LinkedHashMap<String, String>();
        try (var statement = connection.prepareStatement("SELECT COLUMN_NAME," + fact
                + " FROM information_schema.columns WHERE TABLE_SCHEMA=? AND TABLE_NAME=? ORDER BY ORDINAL_POSITION")) {
            statement.setString(1, SCHEMA);
            statement.setString(2, relation);
            try (var rows = statement.executeQuery()) {
                while (rows.next()) {
                    result.put(rows.getString(1), rows.getString(2));
                }
            }
        }
        assertFalse(result.isEmpty(), relation);
        return result;
    }

    /** 库内标成主键的字段：COLUMN_KEY 为 PRI，按字段顺序（StarRocks 要求键列顺序与建表顺序一致）。 */
    private static List<String> catalogPrimaryKeys(String relation) throws SQLException {
        var keys = new ArrayList<String>();
        try (var statement = connection.prepareStatement("SELECT COLUMN_NAME FROM information_schema.columns"
                + " WHERE TABLE_SCHEMA=? AND TABLE_NAME=? AND COLUMN_KEY='PRI' ORDER BY ORDINAL_POSITION")) {
            statement.setString(1, SCHEMA);
            statement.setString(2, relation);
            try (var rows = statement.executeQuery()) {
                while (rows.next()) {
                    keys.add(rows.getString(1));
                }
            }
        }
        return keys;
    }

    private static String tableModel(String relation) throws SQLException {
        try (var statement = connection.prepareStatement("SELECT TABLE_MODEL FROM information_schema.tables_config"
                + " WHERE TABLE_SCHEMA=? AND TABLE_NAME=?")) {
            statement.setString(1, SCHEMA);
            statement.setString(2, relation);
            try (var rows = statement.executeQuery()) {
                assertTrue(rows.next(), relation);
                String model = rows.getString(1);
                assertFalse(rows.next(), relation);
                return model;
            }
        }
    }

    /** DESC 给出的原生类型，去掉长度和精度。 */
    private static Map<String, String> describedKinds(String relation) throws SQLException {
        var result = new LinkedHashMap<String, String>();
        try (var statement = connection.createStatement();
             var rows = statement.executeQuery("DESC " + SCHEMA + "." + relation)) {
            while (rows.next()) {
                String type = rows.getString("Type").toLowerCase(Locale.ROOT);
                result.put(rows.getString("Field"), type.contains("(") ? type.substring(0, type.indexOf('(')) : type);
            }
        }
        return result;
    }

    private static void sql(String... statements) throws SQLException {
        try (var statement = connection.createStatement()) {
            statement.setQueryTimeout(60);
            for (String text : statements) {
                statement.execute(text);
            }
        }
    }

    private static String url() {
        return System.getProperty("datahub.test.starrocks.url");
    }

    private static String user() {
        return System.getProperty("datahub.test.starrocks.user", "root");
    }

    private static String password() {
        return System.getProperty("datahub.test.starrocks.password", "");
    }
}
