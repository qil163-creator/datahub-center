package cn.iocoder.yudao.framework.dbswitch.core.database;

import cn.iocoder.yudao.framework.dbswitch.core.database.impl.DatabaseTidbImpl;
import cn.iocoder.yudao.framework.dbswitch.core.model.ColumnDescription;
import cn.iocoder.yudao.framework.dbswitch.core.model.ColumnMetaData;
import cn.iocoder.yudao.framework.dbswitch.core.util.MysqlCursorMetadata;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 驱动对 TiDB 的 DATETIME(n)、TIMESTAMP(n) 一律报告 0 位小数秒，位数要取 information_schema 的
 * DATETIME_PRECISION。这里用伪造的目录行核对取值规则，真实库的对照见 TidbTemporalMetadataTidbTest。
 */
class TidbTemporalMetadataTest {

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void datetimeAndTimestampTakeFractionalDigitsFromTheCatalog(boolean fullMetadata) throws Exception {
        var probe = new Probe();
        probe.column("id", Types.BIGINT, "BIGINT", "bigint", null);
        probe.column("dt0", Types.TIMESTAMP, "DATETIME", "datetime", 0);
        probe.column("dt3", Types.TIMESTAMP, "DATETIME", "datetime", 3);
        probe.column("ts6", Types.TIMESTAMP, "TIMESTAMP", "timestamp", 6);
        probe.column("name", Types.VARCHAR, "VARCHAR", "varchar", null);
        try (var catalog = mockStatic(MysqlCursorMetadata.class)) {
            catalog.when(() -> MysqlCursorMetadata.columns(probe.connection, "app", "events", 30))
                    .thenReturn(probe.catalog);
            var columns = probe.read(fullMetadata);
            assertEquals(List.of(0, 0, 3, 6, 0), columns.stream().map(ColumnDescription::getScaleSize).toList());
            assertEquals("`dt3`  DATETIME(3)", probe.database.getFieldDefinition(new ColumnMetaData(columns.get(2)),
                    List.of(), false, false, false).trim());
            verify(probe.connection, never()).setCatalog(anyString());
            verify(probe.connection, never()).commit();
            verify(probe.connection, never()).close();
        }
    }

    @Test
    void tablesWithoutDatetimeColumnsDoNotReadTheCatalog() throws Exception {
        var probe = new Probe();
        probe.column("id", Types.BIGINT, "BIGINT", "bigint", null);
        probe.column("born", Types.DATE, "DATE", "date", null);
        try (var catalog = mockStatic(MysqlCursorMetadata.class)) {
            assertEquals(2, probe.read(false).size());
            assertEquals(2, probe.read(true).size());
            catalog.verifyNoInteractions();
        }
    }

    @Test
    void missingCatalogPrecisionIsNotReportedAsZero() throws Exception {
        try (var catalog = mockStatic(MysqlCursorMetadata.class)) {
            for (Integer precision : new Integer[]{null, -1, 7}) {
                var probe = new Probe();
                probe.column("seen", Types.TIMESTAMP, "DATETIME", "datetime", precision);
                catalog.when(() -> MysqlCursorMetadata.columns(probe.connection, "app", "events", 30))
                        .thenReturn(probe.catalog);
                assertThrows(IllegalStateException.class, () -> probe.read(false));
                assertThrows(IllegalStateException.class, () -> probe.read(true));
            }
            var hidden = new Probe();
            hidden.column("seen", Types.TIMESTAMP, "DATETIME", "datetime", 3);
            catalog.when(() -> MysqlCursorMetadata.columns(hidden.connection, "app", "events", 30))
                    .thenReturn(Map.of());
            assertThrows(IllegalStateException.class, () -> hidden.read(false));
        }
    }

    @Test
    void catalogFailuresAreNotReplacedByTheDriverAnswer() throws Exception {
        var probe = new Probe();
        probe.column("seen", Types.TIMESTAMP, "DATETIME", "datetime", 3);
        var failure = new SQLException("catalog permission unavailable", "42000");
        try (var catalog = mockStatic(MysqlCursorMetadata.class)) {
            catalog.when(() -> MysqlCursorMetadata.columns(probe.connection, "app", "events", 30))
                    .thenThrow(failure);
            assertSame(failure, assertThrows(IllegalStateException.class, () -> probe.read(false)).getCause());
        }
    }

    private static final class Probe {
        final DatabaseTidbImpl database = spy(new DatabaseTidbImpl());
        final Connection connection = mock(Connection.class);
        final List<ColumnDescription> driver = new ArrayList<>();
        final Map<String, MysqlCursorMetadata.Column> catalog = new LinkedHashMap<>();

        Probe() throws SQLException {
            doReturn(driver).when(database).querySelectSqlColumnMeta(eq(connection), anyString());
            var metadata = mock(DatabaseMetaData.class);
            when(connection.getMetaData()).thenReturn(metadata);
            when(metadata.getSearchStringEscape()).thenReturn("\\");
            when(metadata.getColumns("app", null, "events", null)).thenReturn(mock(ResultSet.class));
        }

        /** 登记一列：驱动报告的小数位数一律为 0，目录里的小数秒位数由 precision 给出。 */
        void column(String name, int jdbcType, String jdbcName, String dataType, Integer precision) {
            var column = new ColumnDescription();
            column.setFieldName(name);
            column.setLabelName(name);
            column.setFieldType(jdbcType);
            column.setFieldTypeName(jdbcName);
            column.setNullable(true);
            column.setScaleSize(0);
            driver.add(column);
            catalog.put(name, new MysqlCursorMetadata.Column(name, dataType, dataType, true,
                    null, null, null, null, "", "", null, precision));
        }

        List<ColumnDescription> read(boolean fullMetadata) {
            return fullMetadata ? database.queryTableColumnMeta(connection, "app", "events")
                    : database.queryTableColumnMetaOnly(connection, "app", "events");
        }
    }
}
