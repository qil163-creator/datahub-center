package cn.iocoder.yudao.module.dataforge.service.fullsync;

import cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum;
import cn.iocoder.yudao.framework.dbswitch.core.database.AbstractDatabase;
import cn.iocoder.yudao.framework.dbswitch.core.model.CdcReadinessDiagnostic;
import cn.iocoder.yudao.framework.dbswitch.data.runtime.DbSwitchRuntime;
import cn.iocoder.yudao.framework.dbswitch.spi.DbSwitchProductRegistry;
import cn.iocoder.yudao.framework.etl.core.connection.EtlConnectionInfo;
import cn.iocoder.yudao.module.dataforge.controller.admin.fullsync.vo.FullSyncWizardConfigVO;
import cn.iocoder.yudao.module.dataforge.service.etl.EtlConnectionResolverAdapter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.util.List;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 实时同步的来源前置条件核对：哪些情况拦截、哪些只提示，以及不向页面回显驱动错误。 */
class FullSyncCdcPrecheckTest {

    private final EtlConnectionResolverAdapter connections = mock(EtlConnectionResolverAdapter.class);
    private final DbSwitchRuntime dbSwitch = mock(DbSwitchRuntime.class);
    private final DbSwitchProductRegistry registry = mock(DbSwitchProductRegistry.class);
    private final AbstractDatabase database = mock(AbstractDatabase.class);
    private final Connection connection = mock(Connection.class);
    private final FullSyncCdcPrecheck precheck = new FullSyncCdcPrecheck();

    @BeforeEach
    void setUp() {
        ReflectionTestUtils.setField(precheck, "connections", connections);
        ReflectionTestUtils.setField(precheck, "dbSwitch", dbSwitch);
        when(dbSwitch.products()).thenReturn(registry);
    }

    @Test
    void postgresSourceIsBlockedByLogSettingsAndTablesWithoutFullRowImageButOnlyWarnedAboutPrivileges()
            throws SQLException {
        source(ProductTypeEnum.POSTGRESQL);
        when(database.probeCdcReadiness(connection, 10)).thenReturn(new CdcReadinessDiagnostic(false, false));
        when(database.probeCdcTablesWithoutFullRowImage(connection, "public", List.of("users", "orders"), 10))
                .thenReturn(List.of("users"));

        var result = precheck.check(config("users", "orders"));

        assertEquals(2, result.problems().size());
        assertTrue(result.problems().get(0).contains("wal_level=logical"));
        assertTrue(result.problems().get(1).contains("REPLICA IDENTITY FULL"));
        assertTrue(result.problems().get(1).endsWith("：users"));
        assertEquals(1, result.notices().size());
        assertTrue(result.notices().getFirst().contains("REPLICATION 角色属性"));
        assertTrue(result.notices().getFirst().contains("Worker 连接绑定"));
        verify(connection).close();
    }

    @Test
    void readyMysqlSourcePassesAndProductsWithoutTableLevelSettingsAreNotReported() throws SQLException {
        source(ProductTypeEnum.MYSQL);
        when(database.probeCdcReadiness(connection, 10)).thenReturn(new CdcReadinessDiagnostic(true, true));
        when(database.probeCdcTablesWithoutFullRowImage(any(), any(), any(), anyInt()))
                .thenThrow(new SQLFeatureNotSupportedException("not verified", "0A000"));

        var result = precheck.check(config("users"));

        assertEquals(List.of(), result.problems());
        assertEquals(List.of(), result.notices());

        when(database.probeCdcReadiness(connection, 10)).thenReturn(new CdcReadinessDiagnostic(false, true));
        var blocked = precheck.check(config("users"));
        assertEquals(1, blocked.problems().size());
        assertTrue(blocked.problems().getFirst().contains("binlog_format=ROW"));
        assertEquals(List.of(), blocked.notices());
    }

    @Test
    void unverifiableReadinessIsOnlyANoticeAndLongTableListsAreShortened() throws SQLException {
        source(ProductTypeEnum.POSTGRESQL);
        when(database.probeCdcReadiness(connection, 10))
                .thenThrow(new SQLFeatureNotSupportedException("role membership is not verified", "0A000"));
        var tables = IntStream.rangeClosed(1, 12).mapToObj(index -> "t" + index).toList();
        when(database.probeCdcTablesWithoutFullRowImage(eq(connection), eq("public"), eq(tables), eq(10)))
                .thenReturn(tables);

        var result = precheck.check(config(tables.toArray(String[]::new)));

        assertEquals(1, result.notices().size());
        assertTrue(result.notices().getFirst().contains("人工确认"));
        assertEquals(1, result.problems().size());
        assertTrue(result.problems().getFirst().contains("t10 等 12 张表"));
        assertFalse(result.problems().getFirst().contains("t11"));
    }

    @Test
    void connectionFailureIsReportedWithoutDriverTextAndNothingElseIsProbed() throws SQLException {
        var info = connectionInfo(ProductTypeEnum.POSTGRESQL);
        when(connections.resolve(11L)).thenReturn(info);
        when(dbSwitch.openConnection(any(), any(), any(), any(), any())).thenThrow(
                new SQLException("FATAL: password authentication failed for user \"cdc_reader\" at source-pg:5432"));

        var result = precheck.check(config("users"));

        assertEquals(List.of("无法连接来源库核对 CDC 前置条件，请检查来源连接后重试"), result.problems());
        assertEquals(List.of(), result.notices());
        verify(registry, never()).metadata(any());
    }

    private void source(ProductTypeEnum product) throws SQLException {
        var info = connectionInfo(product);
        when(connections.resolve(11L)).thenReturn(info);
        when(dbSwitch.openConnection(product, null, info.getJdbcUrl(), info.getUsername(), info.getPassword()))
                .thenReturn(connection);
        when(registry.metadata(product)).thenReturn(database);
    }

    private static EtlConnectionInfo connectionInfo(ProductTypeEnum product) {
        var info = new EtlConnectionInfo();
        info.setDatabaseId(11L);
        info.setProductType(product);
        info.setSchema("public");
        info.setJdbcUrl("jdbc:fixture://source/app");
        info.setUsername("cdc_reader");
        info.setPassword("fixture");
        return info;
    }

    private static FullSyncWizardConfigVO config(String... tables) {
        var config = new FullSyncWizardConfigVO();
        config.setSourceDatabaseId(11L);
        config.setSourceSelectedTables(List.of(tables));
        return config;
    }
}
