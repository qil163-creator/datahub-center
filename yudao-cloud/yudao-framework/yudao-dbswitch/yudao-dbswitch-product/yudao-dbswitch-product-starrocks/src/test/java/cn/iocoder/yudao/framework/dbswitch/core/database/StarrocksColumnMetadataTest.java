package cn.iocoder.yudao.framework.dbswitch.core.database;

import cn.iocoder.yudao.framework.dbswitch.core.database.impl.DatabaseStarrocksImpl;
import cn.iocoder.yudao.framework.dbswitch.core.model.ColumnDescription;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * StarRocks 经 MySQL 协议返回的结果集元数据不带非空标记、小数秒位数和原生类型名，列元数据和主键必须以
 * information_schema 为准。这里用伪造的目录行核对取值规则，真实库的对照见 StarrocksColumnMetadataStarrocksTest。
 */
class StarrocksColumnMetadataTest {

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void catalogNullabilityReplacesTheDriverAnswer(boolean fullMetadata) throws Exception {
        var fixture = new Fixture();
        fixture.column("id", Types.BIGINT, "BIGINT", "bigint", "bigint(20)", 19, 0, "NO", null, "DUP");
        fixture.column("note", Types.VARCHAR, "VARCHAR", "varchar", "varchar(50)", null, null, "YES", null, "");
        var columns = fixture.read(fullMetadata);
        assertFalse(columns.get("id").isNullable());
        assertTrue(columns.get("note").isNullable());
        verify(fixture.connection, never()).commit();
        verify(fixture.connection, never()).close();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void datetimeTakesItsFractionalDigitsFromTheCatalog(boolean fullMetadata) throws Exception {
        var fixture = new Fixture();
        fixture.column("created", Types.TIMESTAMP, "DATETIME", "datetime", "datetime", null, null, "NO", 6, "");
        fixture.column("born", Types.DATE, "DATE", "date", "date", null, null, "YES", null, "");
        var columns = fixture.read(fullMetadata);
        assertEquals(6, columns.get("created").getScaleSize());
        assertEquals(Types.TIMESTAMP, columns.get("created").getFieldType());
        assertEquals(0, columns.get("born").getScaleSize());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void booleanAndLargeintAreNamedByTheirNativeTypes(boolean fullMetadata) throws Exception {
        var fixture = new Fixture();
        // 驱动把 BOOLEAN 报成 BIT、LARGEINT 报成 CHAR；目录分别写成 tinyint(1)、bigint(20) unsigned。
        fixture.column("flag", Types.BIT, "BIT", "tinyint", "tinyint(1)", null, 0, "YES", null, "");
        fixture.column("tiny", Types.TINYINT, "TINYINT", "tinyint", "tinyint(4)", 3, 0, "YES", null, "");
        fixture.column("big", Types.CHAR, "CHAR", "bigint unsigned", "bigint(20) unsigned", 39, null, "YES", null, "");
        fixture.column("plain", Types.BIGINT, "BIGINT", "bigint", "bigint(20)", 19, 0, "NO", null, "");
        fixture.column("amount", Types.DECIMAL, "DECIMAL", "decimal", "decimal(20, 4)", 20, 4, "YES", null, "");
        fixture.column("payload", Types.VARCHAR, "TINYTEXT", "varbinary", "varbinary", null, null, "YES", null, "");
        var columns = fixture.read(fullMetadata);
        assertEquals("BOOLEAN", columns.get("flag").getFieldTypeName());
        assertEquals("LARGEINT", columns.get("big").getFieldTypeName());
        assertEquals("tinyint", columns.get("tiny").getFieldTypeName().toLowerCase(Locale.ROOT));
        assertEquals("bigint", columns.get("plain").getFieldTypeName().toLowerCase(Locale.ROOT));
        // 只更正类型名：值仍按驱动给出的 JDBC 类型读取。
        assertEquals(Types.BIT, columns.get("flag").getFieldType());
        assertEquals(Types.CHAR, columns.get("big").getFieldType());
        assertEquals("DECIMAL", columns.get("amount").getFieldTypeName());
        assertEquals(20, columns.get("amount").getPrecisionSize());
        assertEquals(4, columns.get("amount").getScaleSize());
        assertEquals("VARBINARY", columns.get("payload").getFieldTypeName());
        assertEquals(Types.VARBINARY, columns.get("payload").getFieldType());
    }

    @Test
    void absentNullabilityOrDatetimePrecisionIsNotGuessed() throws Exception {
        for (String nullable : new String[]{null, "", "MAYBE"}) {
            var fixture = new Fixture();
            fixture.column("id", Types.BIGINT, "BIGINT", "bigint", "bigint(20)", 19, 0, nullable, null, "");
            assertThrows(IllegalStateException.class, () -> fixture.read(false));
            assertThrows(IllegalStateException.class, () -> fixture.read(true));
        }
        for (Integer precision : new Integer[]{null, -1, 7}) {
            var fixture = new Fixture();
            fixture.column("created", Types.TIMESTAMP, "DATETIME", "datetime", "datetime", null, null, "NO",
                    precision, "");
            assertThrows(IllegalStateException.class, () -> fixture.read(false));
            assertThrows(IllegalStateException.class, () -> fixture.read(true));
        }
    }

    @Test
    void catalogColumnsMustMatchTheDriverColumns() throws Exception {
        var fixture = new Fixture();
        fixture.column("id", Types.BIGINT, "BIGINT", "bigint", "bigint(20)", 19, 0, "NO", null, "");
        fixture.facts.clear();
        assertThrows(IllegalStateException.class, () -> fixture.read(false));
    }

    @ParameterizedTest
    @ValueSource(strings = {"DUP_KEYS:DUP", "UNIQUE_KEYS:UNI", "AGG_KEYS:AGG", ":"})
    void sortAndAggregateKeysAreNotPrimaryKeys(String modelAndKey) throws Exception {
        String[] parts = modelAndKey.split(":", -1);
        var fixture = new Fixture();
        fixture.model = parts[0];
        fixture.column("id", Types.BIGINT, "BIGINT", "bigint", "bigint(20)", 19, 0, "NO", null, parts[1]);
        fixture.column("name", Types.VARCHAR, "VARCHAR", "varchar", "varchar(50)", null, null, "NO", null, parts[1]);
        fixture.column("note", Types.VARCHAR, "VARCHAR", "varchar", "varchar(50)", null, null, "YES", null, "");
        assertEquals(List.of(), fixture.database.queryTablePrimaryKeys(fixture.connection, "app", "events"));
    }

    @Test
    void primaryKeyModelReturnsItsKeysInColumnOrder() throws Exception {
        var fixture = new Fixture();
        fixture.model = "PRIMARY_KEYS";
        fixture.column("zone", Types.VARCHAR, "VARCHAR", "varchar", "varchar(8)", null, null, "NO", null, "PRI");
        fixture.column("id", Types.BIGINT, "BIGINT", "bigint", "bigint(20)", 19, 0, "NO", null, "PRI");
        fixture.column("code", Types.VARCHAR, "VARCHAR", "varchar", "varchar(20)", null, null, "NO", null, "PRI");
        fixture.column("note", Types.VARCHAR, "VARCHAR", "varchar", "varchar(50)", null, null, "YES", null, "");
        assertEquals(List.of("zone", "id", "code"),
                fixture.database.queryTablePrimaryKeys(fixture.connection, "app", "events"));
        verify(fixture.connection, never()).commit();
        verify(fixture.connection, never()).close();
    }

    @Test
    void missingOrContradictoryKeyEvidenceFails() throws Exception {
        var invisible = new Fixture();
        invisible.model = null;
        invisible.column("id", Types.BIGINT, "BIGINT", "bigint", "bigint(20)", 19, 0, "NO", null, "PRI");
        assertThrows(IllegalStateException.class,
                () -> invisible.database.queryTablePrimaryKeys(invisible.connection, "app", "events"));

        var primaryWithoutKeys = new Fixture();
        primaryWithoutKeys.model = "PRIMARY_KEYS";
        primaryWithoutKeys.column("id", Types.BIGINT, "BIGINT", "bigint", "bigint(20)", 19, 0, "NO", null, "");
        assertThrows(IllegalStateException.class, () -> primaryWithoutKeys.database.queryTablePrimaryKeys(
                primaryWithoutKeys.connection, "app", "events"));

        var detailWithPrimaryColumns = new Fixture();
        detailWithPrimaryColumns.model = "DUP_KEYS";
        detailWithPrimaryColumns.column("id", Types.BIGINT, "BIGINT", "bigint", "bigint(20)", 19, 0, "NO", null, "PRI");
        assertThrows(IllegalStateException.class, () -> detailWithPrimaryColumns.database.queryTablePrimaryKeys(
                detailWithPrimaryColumns.connection, "app", "events"));
    }

    /** information_schema.columns 的一行。 */
    private record Fact(String name, String dataType, String columnType, Integer precision, Integer scale,
                        String nullable, Integer datetimePrecision, String key) {
    }

    private static final class Fixture {
        final Connection connection = mock(Connection.class);
        final DatabaseStarrocksImpl database = spy(new DatabaseStarrocksImpl());
        final List<ColumnDescription> driver = new ArrayList<>();
        final List<Fact> facts = new ArrayList<>();
        /** tables_config 的表模型；null 表示目录里查不到这张表。 */
        String model = "DUP_KEYS";

        Fixture() throws SQLException {
            doReturn(driver).when(database).querySelectSqlColumnMeta(eq(connection), anyString());
            when(connection.prepareStatement(anyString())).thenAnswer(call -> {
                String sql = call.getArgument(0);
                var statement = mock(PreparedStatement.class);
                when(statement.executeQuery()).thenAnswer(ignored -> answer(sql));
                return statement;
            });
        }

        /** 登记一列：前三个参数是驱动报告的事实（一律可空、小数位数为 0），其余是目录事实。 */
        void column(String name, int jdbcType, String jdbcName, String dataType, String columnType,
                    Integer precision, Integer scale, String nullable, Integer datetimePrecision, String key) {
            var column = new ColumnDescription();
            column.setFieldName(name);
            column.setLabelName(name);
            column.setFieldType(jdbcType);
            column.setFieldTypeName(jdbcName);
            column.setNullable(true);
            column.setScaleSize(0);
            driver.add(column);
            facts.add(new Fact(name, dataType, columnType, precision, scale, nullable, datetimePrecision, key));
        }

        Map<String, ColumnDescription> read(boolean fullMetadata) {
            var columns = fullMetadata ? database.queryTableColumnMeta(connection, "app", "events")
                    : database.queryTableColumnMetaOnly(connection, "app", "events");
            var result = new LinkedHashMap<String, ColumnDescription>();
            columns.forEach(column -> result.put(column.getFieldName(), column));
            return result;
        }

        private ResultSet answer(String sql) throws SQLException {
            if (sql.contains("tables_config")) {
                return model == null ? rows(List.of("TABLE_MODEL")) : rows(List.of("TABLE_MODEL"), new Object[]{model});
            }
            if (sql.contains("COLUMN_KEY")) {
                return rows(List.of("COLUMN_NAME"), facts.stream().filter(fact -> "PRI".equals(fact.key()))
                        .map(fact -> new Object[]{fact.name()}).toArray(Object[][]::new));
            }
            if (sql.contains("column_size")) {
                return rows(List.of("column_name", "data_type", "column_size", "decimal_digits", "column_comment"),
                        facts.stream().map(fact -> new Object[]{fact.name(), fact.dataType(), fact.precision(),
                                fact.scale(), null}).toArray(Object[][]::new));
            }
            return rows(List.of("COLUMN_NAME", "DATA_TYPE", "COLUMN_TYPE", "NUMERIC_PRECISION", "NUMERIC_SCALE",
                            "IS_NULLABLE", "DATETIME_PRECISION"),
                    facts.stream().map(fact -> new Object[]{fact.name(), fact.dataType(), fact.columnType(),
                            fact.precision(), fact.scale(), fact.nullable(), fact.datetimePrecision()})
                            .toArray(Object[][]::new));
        }
    }

    /** 只实现被测代码用到的取值方法的结果集。 */
    private static ResultSet rows(List<String> labels, Object[]... data) throws SQLException {
        var result = mock(ResultSet.class);
        int[] cursor = {-1};
        Object[] last = {null};
        when(result.next()).thenAnswer(call -> ++cursor[0] < data.length);
        when(result.getObject(anyInt())).thenAnswer(call -> last[0] = data[cursor[0]][call.<Integer>getArgument(0) - 1]);
        when(result.getString(anyInt())).thenAnswer(call -> {
            last[0] = data[cursor[0]][call.<Integer>getArgument(0) - 1];
            return last[0] == null ? null : last[0].toString();
        });
        when(result.getString(anyString())).thenAnswer(call -> {
            last[0] = data[cursor[0]][labels.indexOf(call.<String>getArgument(0))];
            return last[0] == null ? null : last[0].toString();
        });
        when(result.getInt(anyInt())).thenAnswer(call -> {
            last[0] = data[cursor[0]][call.<Integer>getArgument(0) - 1];
            return last[0] == null ? 0 : ((Number) last[0]).intValue();
        });
        when(result.wasNull()).thenAnswer(call -> last[0] == null);
        return result;
    }
}
