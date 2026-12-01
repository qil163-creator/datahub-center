package cn.iocoder.yudao.module.governance.service.quality;

import cn.iocoder.yudao.framework.dbswitch.data.runtime.DbSwitchRuntime;
import cn.iocoder.yudao.framework.dbswitch.spi.DbSwitchProductRegistry;
import cn.iocoder.yudao.module.governance.dal.dataobject.quality.QualityAuditLogDO;
import cn.iocoder.yudao.module.governance.dal.dataobject.quality.QualityCheckObjectDO;
import cn.iocoder.yudao.module.governance.dal.dataobject.quality.QualityRuleDO;
import cn.iocoder.yudao.module.governance.dal.dataobject.quality.QualityTaskDO;
import cn.iocoder.yudao.module.governance.dal.dataobject.quality.QualityTaskInstanceDO;
import cn.iocoder.yudao.module.governance.dal.mysql.quality.QualityTaskInstanceMapper;
import cn.iocoder.yudao.module.governance.service.master.MasterDatabaseResolver;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Connection;
import java.time.LocalDateTime;
import java.util.List;

import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Product adapters are real; each test retains ownership of its existing JDBC fixture. */
final class QualityRuntimeFixture {
    private static final LocalDateTime STARTED_AT = LocalDateTime.now();

    private QualityRuntimeFixture() { }

    static QualityTaskExecutor executor() {
        var executor = new QualityTaskExecutor();
        var runtime = mock(DbSwitchRuntime.class);
        when(runtime.products()).thenReturn(DbSwitchProductRegistry.discover());
        ReflectionTestUtils.setField(executor, "dbSwitchRuntime", runtime);
        stubLiveLease(executor, mock(QualityTaskInstanceMapper.class));
        return executor;
    }

    static QualityTaskExecutor.RunLease lease(Long instanceId) {
        return new QualityTaskExecutor.RunLease(instanceId, STARTED_AT);
    }

    static void stubLiveLease(QualityTaskExecutor executor, QualityTaskInstanceMapper mapper) {
        when(mapper.selectLeaseForUpdate(anyLong())).thenAnswer(call -> QualityTaskInstanceDO.builder()
                .instanceStatus(QualityTaskInstanceDO.STATUS_RUNNING).startTime(STARTED_AT)
                .leaseUntil(LocalDateTime.now().plusMinutes(1)).build());
        var transaction = mock(TransactionTemplate.class);
        when(transaction.execute(any())).thenAnswer(call -> call.<TransactionCallback<?>>getArgument(0)
                .doInTransaction(mock(TransactionStatus.class)));
        ReflectionTestUtils.setField(executor, "instanceMapper", mapper);
        ReflectionTestUtils.setField(executor, "transactionTemplate", transaction);
    }

    /** Ordinary quality runs explicitly have no ETL target-batch scope. */
    static QualityAuditLogDO executeRule(QualityTaskExecutor executor, Long instanceId, QualityTaskDO task,
                                         Connection connection, MasterDatabaseResolver.ConnectionInfo route,
                                         QualityCheckObjectDO object, QualityRuleDO rule) {
        return ReflectionTestUtils.invokeMethod(executor, "executeRule", lease(instanceId), task, connection,
                route, object, rule, (Object) null);
    }

    static void executeObject(QualityTaskExecutor executor, Long instanceId, QualityTaskDO task,
                              MasterDatabaseResolver.ConnectionInfo route, QualityCheckObjectDO object,
                              List<QualityRuleDO> rules, List<QualityAuditLogDO> results) {
        ReflectionTestUtils.invokeMethod(executor, "executeObject", lease(instanceId), task, route,
                object, rules, results, (Object) null);
    }
}
