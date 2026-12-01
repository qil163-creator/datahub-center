package cn.iocoder.yudao.module.governance.service.permission;

import cn.iocoder.yudao.framework.dbswitch.core.service.RestrictedDmlAuthorization;
import cn.iocoder.yudao.framework.dbswitch.core.service.RestrictedSelectGuard;
import cn.iocoder.yudao.module.governance.api.permission.dto.SafetyOperation;
import cn.iocoder.yudao.module.governance.api.permission.dto.SafetyOperation.Kind;
import cn.iocoder.yudao.module.governance.api.permission.dto.SafetyOperation.Plan;
import cn.iocoder.yudao.module.governance.dal.dataobject.permission.SafetyFieldPermissionDO;
import cn.iocoder.yudao.module.governance.dal.dataobject.permission.SafetyTablePermissionDO;
import cn.iocoder.yudao.module.governance.dal.mysql.permission.SafetyFieldPermissionMapper;
import cn.iocoder.yudao.module.governance.dal.mysql.permission.SafetyTablePermissionMapper;
import cn.iocoder.yudao.module.governance.service.rule.SafetyRuleService;
import cn.iocoder.yudao.module.governance.service.rule.SafetyMaskEngine;
import cn.iocoder.yudao.module.system.api.permission.PermissionApi;
import jakarta.annotation.Resource;
import org.springframework.stereotype.Service;

import java.util.*;

import static cn.iocoder.yudao.module.governance.service.permission.SafetyPermissionBindingResolver.rejected;

/** 表、字段权限只收紧业务入口已有授权。角色从系统服务读取，多个角色之间明确禁止优先。 */
@Service
public class SafetyOperationService {

    @Resource private SafetyTablePermissionMapper tables;
    @Resource private SafetyFieldPermissionMapper fields;
    @Resource private PermissionApi permissionApi;
    @Resource private SafetyPermissionBindingResolver bindings;
    @Resource private SafetySqlPermissionService boundPolicies;
    @Resource private SafetyWritePermissionService writes;
    @Resource private SafetyRuleService rules;
    @Resource private cn.iocoder.yudao.module.governance.service.security.SafetyKeyCenterService keyCenter;

    public Plan authorize(SafetyOperation req) {
        Long db = req.databaseId();
        Plan original = new Plan(req.sql(), Map.of());
        if (!configured(db, null)) {
            return original;
        }
        if (req.actor() == null || req.actor() <= 0) {
            throw rejected("受管数据源必须绑定有效执行人");
        }
        Set<Long> roles = Objects.requireNonNull(permissionApi.getUserRoleIdListByUserId(req.actor()).getCheckedData());
        if (roles.isEmpty() || !configured(db, roles)) {
            return original;
        }
        if (req.kind() == Kind.SCRIPT) {
            throw rejected("受管数据源的脚本须能逐条绑定物理对象");
        }
        boundPolicies.requireBoundPolicies(db);
        var route = bindings.route(db);
        String schema = req.schema();
        String table = req.table();
        RestrictedDmlAuthorization.Shape writeShape = null;
        try {
            if (req.kind() == Kind.QUERY || req.kind() == Kind.RAW_QUERY) {
                var select = RestrictedSelectGuard.parseBound(route.product(), req.sql(), route.configuredSchema());
                schema = select.getSchemaName();
                table = select.getTableName();
            } else if (req.kind() == Kind.DML) {
                writeShape = RestrictedDmlAuthorization.inspect(route.product(), req.sql(), route.configuredSchema());
                schema = writeShape.schemaName();
                table = writeShape.tableName();
            }
            if (schema == null || schema.isBlank() || table == null || table.isBlank()) {
                throw rejected("操作缺少精确物理对象");
            }
            var tableRules = tables.selectListByTableRole(db, schema, table, roles);
            var fieldRules = fields.selectActiveByTableRoles(db, schema, table, roles);
            if (tableRules.isEmpty() && fieldRules.isEmpty()) {
                return original;
            }
            if (tableRules.stream().anyMatch(t -> Objects.equals(t.getPermissionType(), SafetyTablePermissionDO.TYPE_DENY))) {
                throw rejected("当前角色禁止访问该表");
            }
            if (req.kind() == Kind.FULL_WRITE) {
                throw rejected("受管表的写操作必须有可核验的逐条 DML 授权");
            }
            if (writeShape != null) {
                var used = new HashSet<>(writeShape.writeColumns());
                used.addAll(writeShape.filterColumns());
                if (fieldRules.stream().anyMatch(field -> !Objects.equals(field.getPermissionType(),
                        SafetyFieldPermissionDO.TYPE_PLAIN) && used.contains(field.getFieldName()))) {
                    throw rejected("写操作引用了受限字段");
                }
                var write = writes.authorizeRoles(db, req.sql(), route.revision(),
                        req.parameters() == null ? List.of() : req.parameters(), List.copyOf(roles));
                return new Plan(write.getSql(), Map.of());
            }
            List<String> filters = tableRules.stream().map(SafetyTablePermissionDO::getRowFilterCondition)
                    .filter(s -> s != null && !s.isBlank()).distinct().toList();
            var restricted = fieldRules.stream().filter(f -> !Objects.equals(f.getPermissionType(),
                    SafetyFieldPermissionDO.TYPE_PLAIN)).toList();
            if (restricted.isEmpty() && filters.isEmpty()) {
                return original;
            }
            if (req.kind() == Kind.FULL_READ) {
                throw rejected("整表读取不能保持已配置的行列访问范围");
            }
            var physical = bindings.columns(db, schema, table, route).stream().map(c -> c.getColumnName()).toList();
            var allowed = new LinkedHashSet<>(physical);
            var masks = new LinkedHashMap<String, Long>();
            for (var f : restricted) {
                if (Objects.equals(f.getPermissionType(), SafetyFieldPermissionDO.TYPE_DENY)) {
                    allowed.remove(f.getFieldName());
                } else if (!Objects.equals(f.getPermissionType(), SafetyFieldPermissionDO.TYPE_MASK)
                        || f.getMaskingRuleId() == null) {
                    throw rejected("字段权限配置无效");
                } else {
                    var previous = masks.putIfAbsent(f.getFieldName(), f.getMaskingRuleId());
                    if (previous != null && !previous.equals(f.getMaskingRuleId())) {
                        throw rejected("多个角色的字段脱敏规则冲突");
                    }
                }
            }
            var projection = RestrictedSelectGuard.restrictProjectionWithRowFilters(route.product(), req.sql(),
                    schema, table, physical, allowed, filters);
            masks.keySet().retainAll(projection.selectedColumns());
            if (req.kind() == Kind.RAW_QUERY && !masks.isEmpty()) {
                throw rejected("该操作无法返回受管脱敏字段");
            }
            bindings.assertCurrent(db, route);
            return new Plan(projection.sql(), masks);
        } catch (IllegalArgumentException | UnsupportedOperationException unsupported) {
            throw rejected("查询或写入无法按配置核验物理对象及字段");
        }
    }

    public boolean configured(Long databaseId) {
        return configured(databaseId, null);
    }

    private boolean configured(Long db, Set<Long> roles) {
        return tables.hasActive(db, roles) || fields.hasActive(db, roles);
    }

    public List<Map<String, Object>> mask(SafetyOperation.Result request) {
        Plan current = authorize(request.operation());
        if (!current.equals(request.plan())) {
            throw rejected("读取期间权限配置已变化，请重新执行");
        }
        if (current.maskRules().isEmpty()) {
            return request.rows();
        }
        var specs = rules.freezeUsableMaskingSpecs(new HashSet<>(current.maskRules().values()));
        var result = new ArrayList<Map<String, Object>>(request.rows().size());
        for (var row : request.rows()) {
            var copy = new LinkedHashMap<>(row);
            for (var field : current.maskRules().entrySet()) {
                var spec = specs.get(field.getValue());
                if (spec == null || !copy.containsKey(field.getKey())) {
                    throw rejected("结果列或脱敏规则已变化，请重新执行");
                }
                copy.put(field.getKey(), SafetyMaskEngine.mask(copy.get(field.getKey()), spec.getMethodCode(),
                        spec.getConfig(), spec.getReplaceItems(), keyCenter::encrypt));
            }
            result.add(copy);
        }
        return result;
    }
}
