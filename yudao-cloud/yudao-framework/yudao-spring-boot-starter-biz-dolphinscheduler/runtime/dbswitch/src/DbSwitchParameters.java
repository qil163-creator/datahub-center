package cn.iocoder.yudao.runtime.dbswitch;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.apache.dolphinscheduler.plugin.task.api.parameters.AbstractParameters;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;

public final class DbSwitchParameters extends AbstractParameters {
    private static final List<String> TEXT_FIELDS = Arrays.asList("sourceDatabaseId", "targetDatabaseId",
            "sourceProduct", "targetProduct", "sourceSchema", "sourceTable", "targetSchema", "targetTable");

    private ObjectNode job;

    public ObjectNode getJob() {
        return job;
    }

    public void setJob(ObjectNode job) {
        this.job = job;
    }

    @Override
    public boolean checkParameters() {
        if (job == null || job.size() != TEXT_FIELDS.size() + 3) {
            return false;
        }
        for (String field : TEXT_FIELDS) {
            if (!job.path(field).isTextual()) {
                return false;
            }
        }
        // SQLite 允许空模式名。标识符和产品相关的约束由同版本 Runner 统一复核。
        JsonNode batch = job.path("batchSize");
        return batch.isIntegralNumber() && batch.canConvertToInt() && batch.intValue() >= 1 && batch.intValue() <= 10000
                && textArray(job.path("columns"), 1, 1600) && textArray(job.path("upsertKeys"), 0, 32)
                && job.toString().getBytes(StandardCharsets.UTF_8).length <= 72 * 1024;
    }

    private static boolean textArray(JsonNode array, int minimum, int maximum) {
        if (!array.isArray() || array.size() < minimum || array.size() > maximum) {
            return false;
        }
        for (JsonNode item : array) {
            if (!item.isTextual() || item.textValue().isEmpty()) {
                return false;
            }
        }
        return true;
    }

    String runnerCommand() {
        // 编码后的参数只有 URL 安全字符，Worker 凭据和可执行路径均由部署方管理。
        String payload = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(job.toString().getBytes(StandardCharsets.UTF_8));
        return "exec /opt/datahub/dbswitch/bin/run " + payload;
    }
}
