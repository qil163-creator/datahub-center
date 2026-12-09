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
import java.sql.Types;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 在真实 TiDB 上核对 DATETIME(n)、TIMESTAMP(n) 的小数秒位数与 information_schema.columns.DATETIME_PRECISION 一致。 */
@Timeout(120)
@EnabledIfSystemProperty(named = "datahub.test.tidb.url", matches = "jdbc:mysql://127[.]0[.]0[.]1:[0-9]+/.*")
class TidbTemporalMetadataTidbTest {

    private static final String SCHEMA = "ti_meta_" + UUID.randomUUID().toString().replace("-", "");

    private static Connection connection;

    @BeforeAll
    static void createRelations() throws Exception {
        connection = DriverManager.getConnection(url(), user(), password());
        try (var statement = connection.createStatement(); var rows = statement.executeQuery("SELECT TIDB_VERSION()")) {
            assertTrue(rows.next());
            assertTrue(rows.getString(1).startsWith("Release Version: v8.5."), "只在 TiDB 8.5 上核对过");
        }
        sql("CREATE DATABASE `" + SCHEMA + "`",
                "CREATE TABLE `" + SCHEMA + "`.temporal_rows (id BIGINT NOT NULL PRIMARY KEY, dt0 DATETIME NOT NULL,"
                        + " dt1 DATETIME(1), dt2 DATETIME(2), dt3 DATETIME(3) NOT NULL, dt4 DATETIME(4),"
                        + " dt5 DATETIME(5), dt6 DATETIME(6), ts0 TIMESTAMP NULL, ts3 TIMESTAMP(3) NULL,"
                        + " ts6 TIMESTAMP(6) NULL, t3 TIME(3), born DATE, name VARCHAR(20) NOT NULL)",
                "CREATE TABLE `" + SCHEMA + "`.plain_rows (id INT PRIMARY KEY, name VARCHAR(10))",
                "CREATE VIEW `" + SCHEMA + "`.temporal_view AS SELECT id, dt3, ts6 FROM `" + SCHEMA
                        + "`.temporal_rows");
    }

    @AfterAll
    static void dropRelations() throws Exception {
        if (connection != null) {
            try {
                sql("DROP DATABASE IF EXISTS `" + SCHEMA + "`");
            } finally {
                connection.close();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void fractionalSecondsMatchInformationSchema(boolean fullMetadata) throws Exception {
        int checked = 0;
        for (String relation : List.of("temporal_rows", "plain_rows", "temporal_view")) {
            var types = catalog(relation, "DATA_TYPE");
            var precisions = catalog(relation, "DATETIME_PRECISION");
            var columns = read(fullMetadata, relation);
            assertEquals(new ArrayList<>(types.keySet()), columns.stream().map(ColumnDescription::getFieldName).toList());
            for (var column : columns) {
                String type = types.get(column.getFieldName());
                if (type.equals("datetime") || type.equals("timestamp")) {
                    assertEquals(Types.TIMESTAMP, column.getFieldType());
                    assertEquals(Integer.parseInt(precisions.get(column.getFieldName())), column.getScaleSize(),
                            relation + "." + column.getFieldName());
                    checked++;
                }
            }
        }
        assertEquals(12, checked);
        var temporal = byName(read(fullMetadata, "temporal_rows"));
        assertEquals(List.of(0, 1, 2, 3, 4, 5, 6, 0, 3, 6), List.of("dt0", "dt1", "dt2", "dt3", "dt4", "dt5", "dt6",
                "ts0", "ts3", "ts6").stream().map(name -> temporal.get(name).getScaleSize()).toList());
        // 显示长度此前就是对的：整秒 19，带 n 位小数秒是 20 + n。
        assertEquals(List.of(19, 21, 22, 23, 24, 25, 26), List.of("dt0", "dt1", "dt2", "dt3", "dt4", "dt5", "dt6")
                .stream().map(name -> temporal.get(name).getDisplaySize()).toList());
        assertTrue(connection.getAutoCommit());
        assertFalse(connection.isClosed());
    }

    /** 平台读表结构走的入口：按地址和账号新建连接后读取列。 */
    @Test
    void jdbcMetadataServiceReturnsCatalogPrecision() throws Exception {
        try (var runtime = new DbSwitchRuntime(DbSwitchProductRegistry.discover(),
                new DbSwitchOptions(128L * 1024 * 1024, true, false, 30, 0, 300000, 30000, 0), null)) {
            var meta = runtime.jdbcMetadata(ProductTypeEnum.TIDB).queryTableMeta(schemaUrl(), user(), password(),
                    SCHEMA, "temporal_rows");
            var columns = byName(meta.getColumns());
            assertEquals(3, columns.get("dt3").getScaleSize());
            assertEquals(6, columns.get("dt6").getScaleSize());
            assertEquals(0, columns.get("dt0").getScaleSize());
            assertEquals(6, columns.get("ts6").getScaleSize());
            assertEquals(List.of("id"), meta.getPrimaryKeys());
        }
    }

    private static List<ColumnDescription> read(boolean fullMetadata, String relation) {
        var product = DbSwitchProductRegistry.discover().metadata(ProductTypeEnum.TIDB);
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
        try (var statement = connection.prepareStatement("SELECT COLUMN_NAME," + fact + " FROM information_schema.COLUMNS"
                + " WHERE BINARY TABLE_SCHEMA = BINARY ? AND BINARY TABLE_NAME = BINARY ? ORDER BY ORDINAL_POSITION")) {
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

    private static void sql(String... statements) throws SQLException {
        try (var statement = connection.createStatement()) {
            statement.setQueryTimeout(60);
            for (String text : statements) {
                statement.execute(text);
            }
        }
    }

    private static String url() {
        return System.getProperty("datahub.test.tidb.url");
    }

    /** 元数据服务按连接地址里的库读取，这里换成本测试建的库，保留地址参数。 */
    private static String schemaUrl() {
        String url = url();
        int path = url.indexOf('/', "jdbc:mysql://".length());
        int query = url.indexOf('?');
        return url.substring(0, path + 1) + SCHEMA + (query < 0 ? "" : url.substring(query));
    }

    private static String user() {
        return System.getProperty("datahub.test.tidb.user", "root");
    }

    /** 口令可以放在环境变量里，避免作为系统属性写进测试报告。 */
    private static String password() {
        String password = System.getProperty("datahub.test.tidb.password");
        if (password == null) {
            password = System.getenv("DATAHUB_TEST_TIDB_PASSWORD");
        }
        return password == null ? "" : password;
    }
}
