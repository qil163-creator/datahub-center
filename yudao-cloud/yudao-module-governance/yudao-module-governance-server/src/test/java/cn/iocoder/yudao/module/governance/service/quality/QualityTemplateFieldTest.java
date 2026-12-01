package cn.iocoder.yudao.module.governance.service.quality;

import cn.iocoder.yudao.framework.common.exception.ServiceException;
import cn.iocoder.yudao.framework.common.util.json.JsonUtils;
import cn.iocoder.yudao.framework.common.pojo.CommonResult;
import cn.iocoder.yudao.framework.security.core.util.SecurityFrameworkUtils;
import cn.iocoder.yudao.module.dataforge.api.database.DatabaseApi;
import cn.iocoder.yudao.module.dataforge.api.database.dto.DatabaseConnectionRespDTO;
import cn.iocoder.yudao.module.governance.dal.dataobject.metadata.*;
import cn.iocoder.yudao.module.governance.dal.dataobject.quality.*;
import cn.iocoder.yudao.module.governance.dal.dataobject.standardelement.StandardMappingDO;
import cn.iocoder.yudao.module.governance.dal.mysql.metadata.*;
import cn.iocoder.yudao.module.governance.dal.mysql.quality.*;
import cn.iocoder.yudao.module.governance.dal.mysql.standardelement.StandardMappingMapper;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class QualityTemplateFieldTest {
    final MetaColumnMapper columns = mock(MetaColumnMapper.class);
    final MetaDbMapper dbs = mock(MetaDbMapper.class);
    final StandardMappingMapper mappings = mock(StandardMappingMapper.class);
    final QualityRuleSetItemMapper setItems = mock(QualityRuleSetItemMapper.class);
    final QualityRuleMapper rules = mock(QualityRuleMapper.class);
    final QualityTemplateFieldService service = new QualityTemplateFieldService(columns, dbs, mappings, setItems, rules);
    final MetaTableDO table = MetaTableDO.builder().id(1L).dbId(2L).datasourceId(3L).tableName("orders").build();
    final QualityTaskTemplateDO template = QualityTaskTemplateDO.builder().id(6L).templateName("质检")
            .ruleSourceType("SPECIFY_RULE").ruleIds("9").datasourceConnId(3L).fieldSelectStrategy("ALL").build();
    final QualityRuleDO rule = QualityRuleDO.builder().id(9L).ruleCode("CUSTOM_ID").ruleType("NOT_NULL")
            .qualityDim("COMPLETENESS").ruleName("非空").strategyKey("NOT_NULL_VALIDATION").status(0)
            .checkLevel("FIELD").paramSchema("{\"column\":\"\",\"pkColumn\":\"id\"}").collectIssueDetail(0).build();

    @Test void fieldsAreFrozenPerEvaluationAndExplicitRulesKeepTheirMeaning() {
        when(columns.selectListByTableId(1L)).thenReturn(List.of(column(10, "id", 1), column(11, "amount", 1),
                column(12, "removed", 2)));
        var all = service.bind(template, table, List.of(rule));
        assertEquals(2, all.size());
        template.setFieldSelectStrategy("STANDARD_BOUND");
        when(mappings.selectConfirmedMetadataListByTableId(1L)).thenReturn(List.of(StandardMappingDO.builder()
                .columnId(11L).build()));
        var bound = service.bind(template, table, List.of(rule));
        assertEquals(1, bound.size());
        var row = bound.getFirst();
        row.setId(90L); row.setObjectId(80L);
        rule.setParamSchema("{\"column\":\"id\"}");
        assertTrue(service.bind(template, table, List.of(rule)).isEmpty());
        var saved = QualityTemplateFieldService.executionRule(row);
        assertEquals("amount", JsonUtils.parseMap(saved.getParamSchema()).get("column"));
        assertEquals("id", JsonUtils.parseMap(saved.getParamSchema()).get("pkColumn"));
        assertEquals(9L, saved.getId());
        assertEquals(90L, saved.getExecutionEvaluationId());
        assertEquals(80L, saved.getExecutionObjectId());
        assertEquals("CUSTOM_ID", saved.getRuleCode());
        assertEquals("COMPLETENESS", saved.getQualityDim());
        assertEquals(0, saved.getCollectIssueDetail());
        template.setFieldSelectStrategy("ALL");
        rule.setStrategyKey("COMPOSITE_UNIQUENESS_VALIDATION"); rule.setParamSchema("{\"columns\":[]}");
        var composite = service.bind(template, table, List.of(rule));
        assertEquals(1, composite.size());
        assertEquals(List.of("id", "amount"), JsonUtils.parseArray(composite.getFirst().getColumnNames(), String.class));
    }

    @Test void usesActualSchemaAndRejectsUnsupportedTemplatesBeforeGeneration() {
        when(dbs.selectById(2L)).thenReturn(MetaDbDO.builder().id(2L).datasourceId(3L).objectStatus(1)
                .schemaName("ledger").dbType("POSTGRESQL").build());
        assertEquals("\"ledger\".\"orders\"", service.tableName(table));
        rule.setCheckLevel("CROSS_TABLE");
        when(rules.selectBatchIds(List.of(9L))).thenReturn(List.of(rule));
        assertThrows(ServiceException.class, () -> service.rules(template, List.of(9L)));
    }

    @Test void materializingFreezesEvaluationsAndAssignsTheAuthenticatedOwner() {
        var templates = mock(QualityTaskTemplateMapper.class);
        var tasks = mock(QualityTaskMapper.class);
        var tables = mock(MetaTableMapper.class);
        var objects = mock(QualityCheckObjectMapper.class);
        var evaluations = mock(QualityTaskEvaluationMapper.class);
        var db = mock(DatabaseApi.class);
        var svc = new QualityTaskTemplateServiceImpl();
        ReflectionTestUtils.setField(svc, "templateMapper", templates);
        ReflectionTestUtils.setField(svc, "databaseApi", db);
        ReflectionTestUtils.setField(svc, "metaTableMapper", tables);
        ReflectionTestUtils.setField(svc, "checkObjectMapper", objects);
        ReflectionTestUtils.setField(svc, "taskMapper", tasks);
        ReflectionTestUtils.setField(svc, "taskObjectMapper", mock(QualityTaskObjectMapper.class));
        ReflectionTestUtils.setField(svc, "taskRuleMapper", mock(QualityTaskRuleMapper.class));
        ReflectionTestUtils.setField(svc, "evaluationMapper", evaluations);
        ReflectionTestUtils.setField(svc, "fieldService", service);
        var source = new DatabaseConnectionRespDTO(); source.setId(3L);
        when(db.getDatabaseList(null)).thenReturn(CommonResult.success(List.of(source)));
        when(templates.selectById(6L)).thenReturn(template);
        when(templates.selectOneForUpdate(any(), eq(6L))).thenReturn(template);
        when(tables.selectList(any())).thenReturn(List.of(table));
        when(rules.selectBatchIds(List.of(9L))).thenReturn(List.of(rule));
        when(columns.selectListByTableId(1L)).thenReturn(List.of(column(10, "id", 1)));
        when(dbs.selectById(2L)).thenReturn(MetaDbDO.builder().datasourceId(3L).objectStatus(1)
                .schemaName("ledger").dbType("POSTGRESQL").build());
        when(objects.selectOne(any())).thenReturn(QualityCheckObjectDO.builder().id(5L).build());
        doAnswer(call -> { QualityTaskDO value = call.getArgument(0); value.setId(20L);
            assertEquals(70L, value.getOwnerUserId()); return 1; }).when(tasks).insert(any(QualityTaskDO.class));
        try (var security = mockStatic(SecurityFrameworkUtils.class)) {
            security.when(SecurityFrameworkUtils::getLoginUserId).thenReturn(70L);
            assertEquals(1, svc.materializeTemplate(6L));
        }
        verify(evaluations).insertBatch(argThat(rows -> rows.size() == 1 && rows.iterator().next().getTaskId() == 20L
                && rows.iterator().next().getObjectId() == 5L));
        template.setTaskLimit(1);
        when(tasks.selectCount(any())).thenReturn(1L);
        assertEquals(0, svc.materializeTemplate(6L));
        verify(tasks, times(1)).insert(any(QualityTaskDO.class));
    }

    private MetaColumnDO column(long id, String name, int status) {
        return MetaColumnDO.builder().id(id).tableId(1L).datasourceId(3L).columnName(name).objectStatus(status).build();
    }
}
