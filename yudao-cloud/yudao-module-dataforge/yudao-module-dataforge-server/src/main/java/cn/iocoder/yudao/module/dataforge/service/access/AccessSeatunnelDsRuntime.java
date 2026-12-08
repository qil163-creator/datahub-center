package cn.iocoder.yudao.module.dataforge.service.access;

import cn.hutool.crypto.digest.DigestUtil;
import cn.hutool.json.JSONArray;
import cn.hutool.json.JSONObject;
import cn.iocoder.yudao.framework.dolphinscheduler.DolphinSchedulerClient;
import cn.iocoder.yudao.framework.dolphinscheduler.model.NativeTaskParameters;
import cn.iocoder.yudao.framework.dolphinscheduler.model.WorkflowDefinitionParameters;
import cn.iocoder.yudao.framework.dolphinscheduler.request.QueryWorkflowInstanceListRequest;
import cn.iocoder.yudao.framework.dolphinscheduler.request.TriggerWorkflowDefinitionRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

/** 将一次实时接入运行绑定到独立的 DS 工作流和原生 SeaTunnel 节点。 */
@Component
class AccessSeatunnelDsRuntime {

    private static final String RUN_PARAM = "dh_access_definition";
    private static final Pattern REFERENCE = Pattern.compile("ds:([1-9][0-9]{0,18}):([1-9][0-9]{0,18})(?::([1-9][0-9]{0,9}))?");

    private final DolphinSchedulerClient ds;
    private final long project;
    private final String worker;
    private final String tenant;
    private final long environment;

    AccessSeatunnelDsRuntime(DolphinSchedulerClient ds,
            @Value("${dataforge.access.seatunnel.ds-project-code:0}") long project,
            @Value("${dataforge.access.seatunnel.worker-group:}") String worker,
            @Value("${dataforge.access.seatunnel.tenant-code:}") String tenant,
            @Value("${dataforge.access.seatunnel.environment-code:0}") long environment) {
        this.ds = ds;
        this.project = project;
        this.worker = worker.trim();
        this.tenant = tenant.trim();
        this.environment = environment;
    }

    String prepare(long runId, String rawConfig, String format) {
        validateTarget();
        String resource = AccessSeatunnelDsResource.store(ds, runId, rawConfig, format);
        // 准备阶段重试时只复用绑定了同一配置资源和执行环境的定义。
        String fingerprint = DigestUtil.sha256Hex(String.join("\n", resource, worker, tenant, Long.toString(environment)));
        String name = "dh_access_" + runId + "_seatunnel_" + fingerprint.substring(0, 16);
        var data = checked(ds.workflowDefinition().queryWorkflowDefinitionListPaging(
                project, name, null, null, 1, 2)).getJSONObject("data");
        var rows = data == null ? null : data.getJSONArray("totalList");
        if (rows == null || data.getInt("total", rows.size()) > 1 || rows.size() > 1) {
            throw new IllegalStateException("无法确认实时同步工作流的唯一身份");
        }
        long definition;
        boolean online = false;
        if (rows.isEmpty()) {
            var codes = checked(ds.taskDefinition().genTaskCodeList(project, 1)).getJSONArray("data");
            if (codes == null || codes.size() != 1) {
                throw new IllegalStateException("DS 未返回 SeaTunnel 节点编号");
            }
            // DS 3.4.2 读取资源正文，但通过 rawScript 选择临时文件后缀。
            boolean json = "json".equals(NativeSeatunnelConfig.normalizeFormat(format));
            var node = new WorkflowDefinitionParameters.Node("seatunnel", "SeaTunnel", "SEATUNNEL", Map.of(
                    "startupScript", "seatunnel.sh", "useCustom", false, "rawScript", json ? "{}" : "# HOCON",
                    "resourceList", List.of(new NativeTaskParameters.Resource(resource).taskParameter()),
                    "localParams", List.of()), List.of());
            var request = WorkflowDefinitionParameters.build(name, "实时同步运行 " + runId, List.of(node),
                    codes.toList(Long.class), new WorkflowDefinitionParameters.Execution(
                            "MEDIUM", worker, environment, 0, 0, 0, "SERIAL_WAIT"));
            request.setGlobalParams(new JSONArray().put(new JSONObject().set("prop", RUN_PARAM)
                    .set("direct", "IN").set("type", "VARCHAR").set("value", "")).toString());
            definition = definitionCode(checked(ds.workflowDefinition().createWorkflowDefinition(project, request))
                    .getJSONObject("data"));
        } else {
            var existing = rows.getJSONObject(0);
            if (!name.equals(existing.getStr("name"))) {
                throw new IllegalStateException("DS 返回了其他运行的工作流");
            }
            definition = definitionCode(existing);
            online = "ONLINE".equals(existing.getStr("releaseState"));
        }
        if (!online) {
            checked(ds.workflowDefinition().releaseWorkflowDefinition(project, definition, "ONLINE", name));
        }
        return "ds:" + project + ":" + definition;
    }

    String start(String definitionRef) {
        Ref ref = requireRef(definitionRef, false);
        validateTarget();
        if (project != ref.project()) {
            throw new IllegalStateException("实时同步工作流所属 DS 项目与配置不符");
        }
        var request = new TriggerWorkflowDefinitionRequest().setWorkflowDefinitionCode(ref.definition())
                .setScheduleTime("").setFailureStrategy("END").setWarningType("NONE").setExecType("START_PROCESS")
                .setWorkflowInstancePriority("MEDIUM").setWorkerGroup(worker).setTenantCode(tenant)
                .setEnvironmentCode(environment).setDryRun(0)
                .setStartParams(new JSONObject().set(RUN_PARAM, Long.toString(ref.definition())).toString());
        var ids = checked(ds.executor().triggerWorkflowDefinition(ref.project(), request)).getJSONArray("data");
        if (ids == null || ids.isEmpty()) {
            return null;
        }
        if (ids.size() != 1) {
            throw new IllegalStateException("DS 返回了多个实时同步实例");
        }
        return definitionRef + ":" + instanceId(ids.getLong(0));
    }

    String findInstance(String definitionRef) {
        Ref ref = requireRef(definitionRef, false);
        var query = new QueryWorkflowInstanceListRequest().setWorkflowDefinitionCode(ref.definition())
                .setPageNo(1).setPageSize(2);
        var data = checked(ds.workflowInstance().queryWorkflowInstanceList(ref.project(), query)).getJSONObject("data");
        var rows = data == null ? null : data.getJSONArray("totalList");
        if (rows == null || data.getInt("total", rows.size()) > rows.size()) {
            throw new IllegalStateException("DS 实例查询结果不完整");
        }
        String matched = null;
        for (Object row : rows) {
            var instance = new JSONObject(row);
            var params = instance.getJSONArray("globalParams");
            if (sameWorkflow(instance, ref) && params != null && params.stream().map(JSONObject::new).anyMatch(p ->
                    RUN_PARAM.equals(p.getStr("prop")) && Long.toString(ref.definition()).equals(p.getStr("value")))) {
                if (matched != null) {
                    throw new IllegalStateException("DS 实时同步实例身份不唯一");
                }
                matched = definitionRef + ":" + instanceId(instance.getLong("id"));
            }
        }
        return matched;
    }

    String status(String instanceRef) {
        Ref ref = requireRef(instanceRef, true);
        var instance = checked(ds.workflowInstance().queryWorkflowInstanceById(ref.project(), ref.instance()))
                .getJSONObject("data");
        if (instance == null || !Objects.equals(instance.getInt("id"), ref.instance()) || !sameWorkflow(instance, ref)
                || instance.getStr("state") == null) {
            throw new IllegalStateException("DS 实例身份或状态无法核实");
        }
        return instance.getStr("state");
    }

    void stop(String instanceRef) {
        Ref ref = requireRef(instanceRef, true);
        status(instanceRef);
        checked(ds.executor().controlWorkflowInstance(ref.project(), ref.instance(), "STOP"));
    }

    private static boolean sameWorkflow(JSONObject row, Ref ref) {
        return Objects.equals(row.getLong("workflowDefinitionCode"), ref.definition())
                && (row.getLong("projectCode") == null || Objects.equals(row.getLong("projectCode"), ref.project()));
    }

    private void validateTarget() {
        if (project <= 0 || environment <= 0 || worker.isEmpty() || "default".equalsIgnoreCase(worker)
                || tenant.isEmpty() || "root".equalsIgnoreCase(tenant)) {
            throw new IllegalStateException("请配置实时同步专用的 DS 项目、Worker 分组、执行租户和 SeaTunnel 环境");
        }
    }

    private static JSONObject checked(JSONObject result) {
        if (result == null || result.getInt("code", -1) != 0) {
            throw new IllegalStateException("DS 操作未获得成功回执");
        }
        return result;
    }

    private static long definitionCode(JSONObject row) {
        Long code = row == null ? null : row.getLong("code");
        if (code == null || code <= 0) {
            throw new IllegalStateException("DS 未返回工作流编号");
        }
        return code;
    }

    private static int instanceId(Long id) {
        if (id == null || id <= 0 || id > Integer.MAX_VALUE) {
            throw new IllegalStateException("DS 返回的实例编号无效");
        }
        return id.intValue();
    }

    private record Ref(long project, long definition, Integer instance) { }

    private static Ref parse(String value) {
        if (value == null) {
            return null;
        }
        var matcher = REFERENCE.matcher(value);
        if (!matcher.matches()) {
            return null;
        }
        try {
            return new Ref(Long.parseLong(matcher.group(1)), Long.parseLong(matcher.group(2)),
                    matcher.group(3) == null ? null : Integer.valueOf(matcher.group(3)));
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    static boolean isDefinitionRef(String value) {
        Ref ref = parse(value);
        return ref != null && ref.instance() == null;
    }

    static boolean isInstanceRef(String value) {
        Ref ref = parse(value);
        return ref != null && ref.instance() != null;
    }

    private static Ref requireRef(String value, boolean instance) {
        Ref ref = parse(value);
        if (ref == null || instance != (ref.instance() != null)) {
            throw new IllegalArgumentException("缺少有效的 DS 运行身份");
        }
        return ref;
    }
}
