package cn.iocoder.yudao.module.governance.api.permission;

import cn.iocoder.yudao.framework.common.pojo.CommonResult;
import cn.iocoder.yudao.module.governance.api.permission.dto.SafetyOperation;
import cn.iocoder.yudao.module.governance.enums.ApiConstants;
import io.swagger.v3.oas.annotations.Operation;
import jakarta.validation.Valid;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;

/** 已认证业务服务使用的物理数据权限校验通道。 */
@FeignClient(name = ApiConstants.NAME, contextId = "safetyOperationApi", configuration = SafetyOperationClientConfiguration.class)
public interface SafetyOperationApi {
    String PREFIX = ApiConstants.PREFIX + "/data-operation";

    @org.springframework.web.bind.annotation.GetMapping(PREFIX + "/configured")
    CommonResult<Boolean> configured(@org.springframework.web.bind.annotation.RequestParam("databaseId")
            @jakarta.validation.constraints.Positive Long databaseId);

    @PostMapping(PREFIX + "/authorize-operation")
    @Operation(summary = "按执行人角色检查实际数据操作")
    CommonResult<SafetyOperation.Plan> authorizeOperation(@Valid @RequestBody SafetyOperation operation);

    @PostMapping(PREFIX + "/mask-operation-result")
    @Operation(summary = "复核授权并执行字段权限指定的脱敏规则")
    CommonResult<java.util.List<java.util.Map<String, Object>>> maskOperationResult(
            @Valid @RequestBody SafetyOperation.Result request);

    default SafetyOperation.Plan checkedPlan(SafetyOperation operation) {
        var plan = java.util.Objects.requireNonNull(authorizeOperation(operation).getCheckedData());
        if (operation.sql() != null && (plan.sql() == null || plan.sql().isBlank())) {
            throw new IllegalStateException("治理权限未返回可执行 SQL");
        }
        return plan;
    }

    default java.util.List<java.util.Map<String, Object>> applyPlan(SafetyOperation operation,
            SafetyOperation.Plan plan, java.util.List<java.util.Map<String, Object>> rows) {
        if (plan.maskRules().isEmpty() || rows == null || rows.isEmpty()) {
            // 返回前复核同一执行人的策略，避免查询期间新配置的禁止规则被旧快照跳过。
            if (!plan.equals(checkedPlan(operation))) {
                throw new IllegalStateException("读取期间权限配置已变化，请重新执行");
            }
            return rows;
        }
        var result = new java.util.ArrayList<java.util.Map<String, Object>>(rows.size());
        for (int start = 0; start < rows.size(); start += 1000) {
            var batch = rows.subList(start, Math.min(start + 1000, rows.size()));
            var masked = maskOperationResult(new SafetyOperation.Result(operation, plan, batch)).getCheckedData();
            if (masked == null || masked.size() != batch.size()) {
                throw new IllegalStateException("治理权限未返回完整脱敏结果");
            }
            result.addAll(masked);
        }
        return result;
    }

}
