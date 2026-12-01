package cn.iocoder.yudao.module.governance.api.permission.dto;

import jakarta.validation.constraints.*;
import java.util.List;
import java.util.Map;

/** 运行时校验使用业务服务确定的执行人、物理对象和实际 SQL。 */
public record SafetyOperation(@Positive Long actor, @NotNull @Positive Long databaseId, @NotNull Kind kind,
        String schema, String table, @Size(max = 100000) String sql, @Size(max = 2000) List<String> parameters) {
    public enum Kind { QUERY, RAW_QUERY, FULL_READ, DML, FULL_WRITE, SCRIPT }

    public static SafetyOperation query(Long actor, Long databaseId, String sql) {
        return new SafetyOperation(actor, databaseId, Kind.QUERY, null, null, sql, null);
    }

    public record Plan(String sql, Map<String, Long> maskRules) {
        public Plan {
            maskRules = Map.copyOf(maskRules);
        }
    }

    public record Result(@NotNull @jakarta.validation.Valid SafetyOperation operation, @NotNull Plan plan,
            @NotNull @Size(max = 1000) List<Map<String, Object>> rows) {}
}
