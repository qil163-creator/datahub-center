package cn.iocoder.yudao.module.governance.service.quality;

import cn.iocoder.yudao.framework.common.exception.ServiceException;
import cn.iocoder.yudao.framework.common.util.json.JsonUtils;
import cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum;
import cn.iocoder.yudao.framework.dbswitch.spi.DbSwitchProductRegistry;
import cn.iocoder.yudao.framework.quality.core.audit.AuditRuleContext;
import cn.iocoder.yudao.framework.quality.core.audit.AuditSqlRegistry;
import cn.iocoder.yudao.module.governance.dal.dataobject.quality.*;
import cn.iocoder.yudao.module.governance.service.master.MasterDatabaseResolver;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import static org.assertj.core.api.Assertions.assertThat;

class QualityTaskExecutorCollectTest {

    @Test
    void shouldCollectUnlessExplicitlyDisabled() {
        assertThat(QualityTaskExecutor.shouldCollectIssueDetail(null)).isTrue();
        assertThat(QualityTaskExecutor.shouldCollectIssueDetail(1)).isTrue();
        assertThat(QualityTaskExecutor.shouldCollectIssueDetail(0)).isFalse();
    }

    @Test
    void ruleSetDetailsRequireMatchingFrozenGeneratorAndSourceRevision() {
        var executor = QualityRuntimeFixture.executor();
        var resolver = mock(MasterDatabaseResolver.class);
        var registry = new AuditSqlRegistry();
        ReflectionTestUtils.setField(executor, "databaseResolver", resolver);
        ReflectionTestUtils.setField(executor, "auditSqlRegistry", registry);
        var route = new MasterDatabaseResolver.ConnectionInfo();
        route.setProductType(ProductTypeEnum.POSTGRESQL);
        route.setSchema("public");
        route.setConfigurationRevision("r1");
        when(resolver.resolve(eq(9L), any())).thenReturn(route);
        var rule = QualityRuleDO.builder().id(11L).strategyKey("NOT_NULL_VALIDATION")
                .paramSchema("{\"column\":\"value\"}").build();
        var object = QualityCheckObjectDO.builder().id(7L).datasourceConnId(9L).tableName("sample").build();
        var definition = new QualityTaskExecutor.GateDefinition();
        definition.setRules(List.of(rule));
        var audit = QualityAuditLogDO.builder().ruleId(11L).readEvidence(JsonUtils.toJsonString(java.util.Map.of(
                "coverage", "FULL_PREDICATE", "databaseId", 9L, "configurationRevision", "r1",
                "databaseSchema", "public", "productType", "POSTGRESQL"))).build();
        var context = new AuditRuleContext(DbSwitchProductRegistry.discover());
        context.setProductType(ProductTypeEnum.POSTGRESQL);
        context.setTableName("sample");
        context.setColumn("value");
        context.setConfig(java.util.Map.of());
        var sql = registry.getGenerator(rule.getStrategyKey()).buildErrorDataSql(context, 1000);
        var issue = QualityIssueDataDO.builder().ruleId(11L).statScope("ALL").locationSql(sql).build();
        assertEquals(sql, executor.ruleSetIssueSql(definition, audit, object, issue));
        issue.setLocationSql("SELECT * FROM other_table");
        assertThrows(ServiceException.class, () -> executor.ruleSetIssueSql(definition, audit, object, issue));
        issue.setLocationSql(sql);
        route.setConfigurationRevision("r2");
        assertThrows(ServiceException.class, () -> executor.ruleSetIssueSql(definition, audit, object, issue));
    }
}
