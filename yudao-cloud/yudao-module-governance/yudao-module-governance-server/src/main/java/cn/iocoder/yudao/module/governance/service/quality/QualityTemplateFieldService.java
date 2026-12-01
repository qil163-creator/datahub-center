package cn.iocoder.yudao.module.governance.service.quality;

import cn.hutool.core.util.StrUtil;
import cn.iocoder.yudao.framework.common.util.json.JsonUtils;
import cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum;
import cn.iocoder.yudao.framework.dbswitch.core.service.RestrictedSelectGuard;
import cn.iocoder.yudao.module.governance.dal.dataobject.metadata.*;
import cn.iocoder.yudao.module.governance.dal.dataobject.quality.*;
import cn.iocoder.yudao.module.governance.dal.dataobject.standardelement.StandardMappingDO;
import cn.iocoder.yudao.module.governance.dal.mysql.metadata.*;
import cn.iocoder.yudao.module.governance.dal.mysql.quality.*;
import cn.iocoder.yudao.module.governance.dal.mysql.standardelement.StandardMappingMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.stream.Collectors;

import static cn.iocoder.yudao.framework.common.exception.util.ServiceExceptionUtil.exception;
import static cn.iocoder.yudao.module.governance.enums.ErrorCodeConstants.*;

/** 按物化时的字段范围生成任务专属评测，每次运行沿用已保存的绑定。 */
@Service
@RequiredArgsConstructor
public class QualityTemplateFieldService {

    static final String FIELD_RULE = "TEMPLATE_FIELD";
    private static final String COMPOSITE = "COMPOSITE_UNIQUENESS_VALIDATION";
    private static final Set<String> FIELD_STRATEGIES = Set.of("REGEX_VALIDATION", "LENGTH_VALIDATION",
            "NOT_NULL_VALIDATION", "UNIQUE_VALIDATION", COMPOSITE);

    private final MetaColumnMapper columns;
    private final MetaDbMapper databases;
    private final StandardMappingMapper mappings;
    private final QualityRuleSetItemMapper setItems;
    private final QualityRuleMapper rules;

    List<QualityRuleDO> rules(QualityTaskTemplateDO template, List<Long> specified) {
        if (!Set.of("ALL", "STANDARD_BOUND").contains(template.getFieldSelectStrategy())) {
            throw exception(AUDIT_RULE_CONFIG_INVALID, "字段选择策略无效");
        }
        boolean fromSet = QualityTaskTemplateDO.RULE_SOURCE_RULE_SET.equals(template.getRuleSourceType());
        if (fromSet && template.getRuleSetId() == null) {
            throw exception(QUALITY_TASK_RULE_EMPTY);
        }
        List<Long> ids = fromSet
                ? setItems.selectListByRuleSetId(template.getRuleSetId()).stream()
                    .map(QualityRuleSetItemDO::getRuleId).distinct().toList()
                : specified;
        if (ids.isEmpty()) {
            throw exception(QUALITY_TASK_RULE_EMPTY);
        }
        var selected = rules.selectBatchIds(ids);
        if (selected.size() != ids.size() || selected.stream().anyMatch(rule ->
                !Objects.equals(rule.getStatus(), QualityRuleDO.STATUS_ENABLE))) {
            throw exception(QUALITY_RULE_SET_RULE_UNAVAILABLE);
        }
        for (var rule : selected) {
            if (!QualityRuleDO.CHECK_LEVEL_FIELD.equals(rule.getCheckLevel()) || rule.getStandardElementId() != null
                    || rule.getStrategyKey() == null || !FIELD_STRATEGIES.contains(rule.getStrategyKey())) {
                throw exception(AUDIT_RULE_CONFIG_INVALID, "规则「" + rule.getRuleName()
                        + "」不支持字段展开，请清空字段选择策略，或使用非空、正则、长度、唯一或组合唯一字段规则");
            }
        }
        return selected;
    }

    String tableName(MetaTableDO table) {
        var db = databases.selectById(table.getDbId());
        if (db == null || !Objects.equals(db.getDatasourceId(), table.getDatasourceId())
                || !Objects.equals(db.getObjectStatus(), MetaDbDO.OBJECT_STATUS_ACTIVE)
                || StrUtil.isBlank(db.getSchemaName())) {
            throw exception(AUDIT_RULE_CONFIG_INVALID, "未找到有效的物理模式：" + table.getTableName());
        }
        var product = ProductTypeEnum.valueOf(db.getDbType().toUpperCase(Locale.ROOT));
        return RestrictedSelectGuard.qualifiedTableName(product, db.getSchemaName(), table.getTableName());
    }

    List<QualityTaskEvaluationDO> bind(QualityTaskTemplateDO template, MetaTableDO table, List<QualityRuleDO> rules) {
        Set<Long> bound = "STANDARD_BOUND".equals(template.getFieldSelectStrategy())
                ? mappings.selectConfirmedMetadataListByTableId(table.getId()).stream()
                    .map(StandardMappingDO::getColumnId).collect(Collectors.toSet()) : null;
        var names = columns.selectListByTableId(table.getId()).stream()
                .filter(col -> Objects.equals(col.getObjectStatus(), MetaDbDO.OBJECT_STATUS_ACTIVE)
                        && Objects.equals(col.getDatasourceId(), table.getDatasourceId())
                        && (bound == null || bound.contains(col.getId())))
                .map(MetaColumnDO::getColumnName).distinct().toList();
        if (names.isEmpty()) {
            return List.of();
        }
        var rows = new ArrayList<QualityTaskEvaluationDO>();
        for (var rule : rules) {
            var params = StrUtil.isBlank(rule.getParamSchema()) ? Map.<String, Object>of()
                    : JsonUtils.parseMap(rule.getParamSchema());
            if (params == null) {
                throw exception(AUDIT_RULE_CONFIG_INVALID, "规则参数必须是 JSON 对象：" + rule.getRuleName());
            }
            boolean composite = COMPOSITE.equals(rule.getStrategyKey());
            List<String> requested = params.get("columns") instanceof List<?> list
                    ? list.stream().map(String::valueOf).toList() : List.of();
            String column = Objects.toString(params.get("column"), "");
            if (requested.isEmpty() && StrUtil.isNotBlank(column)) {
                requested = List.of(column);
            }
            if (!names.containsAll(requested)) {
                continue;
            }
            var fields = requested.isEmpty() ? names : requested;
            if (composite) {
                if (fields.size() < 2) {
                    throw exception(AUDIT_RULE_CONFIG_INVALID, table.getTableName() + " 的组合唯一校验至少需要两个字段");
                }
                rows.add(snapshot(rule, fields, params, rows.size()));
            } else {
                for (String name : fields) {
                    rows.add(snapshot(rule, List.of(name), params, rows.size()));
                }
            }
            if (rows.size() > 300) {
                throw exception(AUDIT_RULE_CONFIG_INVALID, table.getTableName() + " 展开超过单任务 300 条评测上限");
            }
        }
        return rows;
    }

    private QualityTaskEvaluationDO snapshot(QualityRuleDO rule, List<String> fields, Map<String, Object> params,
            int index) {
        var frozen = new LinkedHashMap<>(params);
        frozen.put("column", fields.getFirst());
        frozen.put("columns", fields);
        var source = QualityRuleDO.builder().id(rule.getId()).ruleCode(rule.getRuleCode()).ruleType(rule.getRuleType())
                .strategyKey(rule.getStrategyKey()).qualityDim(rule.getQualityDim()).severity(rule.getSeverity())
                .status(rule.getStatus()).description(rule.getDescription()).example(rule.getExample())
                .remark(rule.getRemark()).collectIssueDetail(rule.getCollectIssueDetail())
                .paramSchema(JsonUtils.toJsonString(frozen)).build();
        String name = rule.getRuleName() + "（" + String.join("、", fields) + "）";
        if (name.length() > 110) {
            name = name.substring(0, 110) + "…#" + index;
        }
        return QualityTaskEvaluationDO.builder().evaluationName(name).ruleCode(FIELD_RULE)
                .strategyKey(rule.getStrategyKey()).qualityDim(rule.getQualityDim())
                .severity(StrUtil.blankToDefault(rule.getSeverity(), "MID")).status(rule.getStatus())
                .description("").errorExample("").repairAdvice("").whereClause("")
                .columnNames(JsonUtils.toJsonString(fields)).config(JsonUtils.toJsonString(source)).build();
    }

    static QualityRuleDO executionRule(QualityTaskEvaluationDO row) {
        var source = JsonUtils.parseObject(row.getConfig(), QualityRuleDO.class);
        source.setRuleName(row.getEvaluationName());
        source.setExecutionObjectId(row.getObjectId());
        source.setExecutionEvaluationId(row.getId());
        return source;
    }
}
