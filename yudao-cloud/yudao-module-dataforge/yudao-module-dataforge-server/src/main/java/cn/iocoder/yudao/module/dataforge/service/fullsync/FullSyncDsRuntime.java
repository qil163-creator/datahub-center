package cn.iocoder.yudao.module.dataforge.service.fullsync;

import cn.hutool.json.JSONArray;
import cn.hutool.json.JSONObject;
import cn.iocoder.yudao.framework.dolphinscheduler.DolphinSchedulerClient;
import cn.iocoder.yudao.framework.dolphinscheduler.DolphinSchedulerException;
import cn.iocoder.yudao.framework.dolphinscheduler.model.WorkflowDefinitionParameters;
import cn.iocoder.yudao.framework.dolphinscheduler.request.CreateScheduleRequest;
import cn.iocoder.yudao.framework.dolphinscheduler.request.CreateWorkflowDefinitionRequest;
import cn.iocoder.yudao.framework.dolphinscheduler.request.QueryWorkflowInstanceListRequest;
import cn.iocoder.yudao.framework.dolphinscheduler.request.TriggerWorkflowDefinitionRequest;
import cn.iocoder.yudao.framework.dolphinscheduler.request.UpdateScheduleRequest;
import cn.iocoder.yudao.framework.dolphinscheduler.request.UpdateWorkflowDefinitionRequest;
import cn.iocoder.yudao.module.dataforge.controller.admin.fullsync.vo.FullSyncWizardConfigVO;
import cn.iocoder.yudao.module.dataforge.dal.dataobject.fullsync.FullSyncWizardDO;
import cn.iocoder.yudao.module.dataforge.service.integration.IntegrationRuntimeProperties;
import jakarta.annotation.Resource;
import org.springframework.stereotype.Component;

import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;

/** 以向导冻结的受管身份调用 DolphinScheduler。 */
@Component
class FullSyncDsRuntime {

    private static final ZoneId SCHEDULE_ZONE = ZoneId.of("Asia/Shanghai");
    private static final String RUN_PARAM = "full_sync_request_id";
    private static final int INSTANCE_PAGE_SIZE = 100;
    private static final int WORKFLOW_LOOKUP_SIZE = 2;
    /** 实时同步的启动序号与断点链起点；启动器据此推导 Zeta 作业编号并决定全新提交还是从断点恢复。 */
    static final String STREAM_RUN_PARAM = "full_sync_run";
    static final String STREAM_BASE_PARAM = "full_sync_base";
    private static final Set<String> FINISHED_STATES = Set.of("SUCCESS", "FAILURE", "STOP", "KILL");

    @Resource
    private DolphinSchedulerClient client;

    @Resource
    private IntegrationRuntimeProperties properties;

    Long createWorkflow(FullSyncWizardDO row, FullSyncWizardConfigVO config,
                        List<WorkflowDefinitionParameters.Node> nodes, Long environmentCode) {
        var request = workflowRequest(row, config, nodes, environmentCode);
        var data = checked(client.workflowDefinition().createWorkflowDefinition(row.getDsProjectCode(), request))
                .getJSONObject("data");
        Long workflowCode = data == null ? null : data.getLong("code");
        if (workflowCode == null || workflowCode <= 0) {
            throw new IllegalStateException("DS 未返回工作流编码");
        }
        return workflowCode;
    }

    void updateWorkflow(FullSyncWizardDO row, FullSyncWizardConfigVO config,
                        List<WorkflowDefinitionParameters.Node> nodes, Long environmentCode) {
        var graph = workflowRequest(row, config, nodes, environmentCode);
        var request = new UpdateWorkflowDefinitionRequest().setName(graph.getName()).setDescription(graph.getDescription())
                .setGlobalParams(graph.getGlobalParams()).setLocations(graph.getLocations()).setTimeout(graph.getTimeout())
                .setTaskRelationJson(graph.getTaskRelationJson()).setTaskDefinitionJson(graph.getTaskDefinitionJson())
                .setExecutionType(graph.getExecutionType()).setReleaseState("OFFLINE");
        checked(client.workflowDefinition().updateWorkflowDefinition(row.getDsProjectCode(), row.getDsWorkflowCode(), request));
    }

    private CreateWorkflowDefinitionRequest workflowRequest(FullSyncWizardDO row, FullSyncWizardConfigVO config,
                        List<WorkflowDefinitionParameters.Node> nodes, Long environmentCode) {
        String name = workflowName(row, config);
        var codes = checked(client.taskDefinition().genTaskCodeList(row.getDsProjectCode(), nodes.size()))
                .getJSONArray("data");
        if (codes == null || codes.size() != nodes.size()) {
            throw new IllegalStateException("DS 未返回完整节点编码");
        }
        // 实时同步的失败重试由 Zeta 在作业内从断点恢复；DS 重跑节点只会重复提交，所以节点不重试，
        // 并用串行抛弃保证同一任务不会并行出现两个守护实例。
        boolean realtime = FullSyncPlanCompiler.METHOD_REALTIME.equals(config.getExecutionMethod());
        return WorkflowDefinitionParameters.build(name, "整库同步 " + row.getId(), nodes, codes.toList(Long.class),
                new WorkflowDefinitionParameters.Execution(config.getTaskPriority(), row.getDsWorkerGroup(),
                        environmentCode, realtime ? 0 : config.getRetryTimes(), config.getRetryInterval(),
                        realtime ? 0 : config.getDelayTime(),
                        realtime ? "SERIAL_DISCARD" : config.getExecutionStrategy()));
    }

    private String workflowName(FullSyncWizardDO row, FullSyncWizardConfigVO config) {
        return "dh_full_sync_" + row.getId() + "_" + config.getNativePlanFingerprint().substring(0, 16);
    }

    /** 按冻结的计划名查找发布时创建的工作流；能确认 DS 上没有这个工作流时返回 null。 */
    Long findCreatedWorkflow(FullSyncWizardDO row, FullSyncWizardConfigVO config) {
        String name = workflowName(row, config);
        var data = checked(client.workflowDefinition().queryWorkflowDefinitionListPaging(
                row.getDsProjectCode(), name, null, null, 1, WORKFLOW_LOOKUP_SIZE)).getJSONObject("data");
        var items = data == null ? null : data.getJSONArray("totalList");
        if (items == null) {
            throw new IllegalStateException("DS 工作流查询缺少分页数据");
        }
        var matches = items.stream().map(JSONObject::new).filter(item -> name.equals(item.getStr("name"))).toList();
        // 一页没有装满才说明看全了模糊匹配的结果。
        if (matches.isEmpty() && items.size() < WORKFLOW_LOOKUP_SIZE) {
            return null;
        }
        if (matches.size() != 1 || matches.getFirst().getLong("code", 0L) <= 0) {
            throw new IllegalStateException("DS 工作流身份尚未确认");
        }
        return matches.getFirst().getLong("code");
    }

    void release(FullSyncWizardDO row, boolean online) {
        checked(client.workflowDefinition().releaseWorkflowDefinition(row.getDsProjectCode(),
                row.getDsWorkflowCode(), online ? "ONLINE" : "OFFLINE", null));
    }

    boolean online(FullSyncWizardDO row) {
        return online(workflowByCode(row).getStr("releaseState"));
    }

    boolean matchesWorkflowPlan(FullSyncWizardDO row, FullSyncWizardConfigVO config) {
        String name = workflowByCode(row).getStr("name");
        if (name == null || name.isBlank()) {
            throw new IllegalStateException("DS 工作流版本名称不可核验");
        }
        return workflowName(row, config).equals(name);
    }

    private JSONObject workflowByCode(FullSyncWizardDO row) {
        var data = checked(client.workflowDefinition().queryWorkflowDefinitionByCode(
                row.getDsProjectCode(), row.getDsWorkflowCode())).getJSONObject("data");
        var workflow = data == null ? null : data.getJSONObject("workflowDefinition");
        if (row.getDsWorkflowCode() == null || workflow == null || !row.getDsWorkflowCode().equals(workflow.getLong("code"))) {
            throw new IllegalStateException("DS 工作流身份不可核验");
        }
        return workflow;
    }

    record Schedule(Integer id, boolean online) {
    }

    Schedule findSchedule(FullSyncWizardDO row) {
        var data = checked(client.schedule().queryScheduleListPaging(
                row.getDsProjectCode(), row.getDsWorkflowCode(), null, 1, 2)).getJSONObject("data");
        var items = data == null ? null : data.getJSONArray("totalList");
        if (items == null || items.size() > 1 || data.getInt("total", items.size()) > 1) {
            throw new IllegalStateException("DS 调度状态不唯一");
        }
        if (items.isEmpty()) {
            if (row.getDsScheduleId() != null) {
                throw new IllegalStateException("DS 调度身份不可核验");
            }
            return new Schedule(null, false);
        }
        var schedule = items.getJSONObject(0);
        Integer id = schedule.getInt("id");
        if (id == null || id <= 0 || !Objects.equals(row.getDsWorkflowCode(), schedule.getLong("workflowDefinitionCode"))
                || row.getDsScheduleId() != null && !row.getDsScheduleId().equals(id)) {
            throw new IllegalStateException("DS 调度身份不可核验");
        }
        return new Schedule(id, online(schedule.getStr("releaseState")));
    }

    Integer createSchedule(FullSyncWizardDO row, FullSyncWizardConfigVO config, Long environmentCode) {
        var request = scheduleRequest(row, config, environmentCode);
        var data = checked(client.schedule().createSchedule(row.getDsProjectCode(), request)).getJSONObject("data");
        Integer id = data == null ? null : data.getInt("id");
        if (id == null || id <= 0) {
            throw new IllegalStateException("DS 未返回调度编号");
        }
        return id;
    }

    void updateSchedule(FullSyncWizardDO row, int scheduleId, FullSyncWizardConfigVO config, Long environmentCode) {
        var schedule = scheduleRequest(row, config, environmentCode);
        var request = new UpdateScheduleRequest().setSchedule(schedule.getSchedule()).setWarningType(schedule.getWarningType())
                .setFailureStrategy(schedule.getFailureStrategy()).setWorkerGroup(schedule.getWorkerGroup())
                .setTenantCode(schedule.getTenantCode()).setEnvironmentCode(schedule.getEnvironmentCode())
                .setWorkflowInstancePriority(schedule.getWorkflowInstancePriority());
        checked(client.schedule().updateSchedule(row.getDsProjectCode(), scheduleId, request));
    }

    private CreateScheduleRequest scheduleRequest(FullSyncWizardDO row, FullSyncWizardConfigVO config, Long environmentCode) {
        ZonedDateTime now = ZonedDateTime.now(SCHEDULE_ZONE);
        var schedule = new JSONObject().set("startTime", now.toInstant().toEpochMilli())
                .set("endTime", now.plusYears(10).toInstant().toEpochMilli())
                .set("crontab", config.getCron()).set("timezoneId", SCHEDULE_ZONE.getId());
        return new CreateScheduleRequest().setWorkflowDefinitionCode(row.getDsWorkflowCode())
                .setSchedule(schedule.toString()).setWarningType("NONE").setFailureStrategy(failureStrategy(config))
                .setWorkerGroup(row.getDsWorkerGroup()).setTenantCode(row.getDsTenantCode())
                .setEnvironmentCode(environmentCode).setWorkflowInstancePriority(config.getTaskPriority());
    }

    void setSchedule(FullSyncWizardDO row, int scheduleId, boolean enable) {
        checked(enable ? client.schedule().publishScheduleOnline(row.getDsProjectCode(), scheduleId)
                : client.schedule().offlineSchedule(row.getDsProjectCode(), scheduleId));
    }

    Integer trigger(FullSyncWizardDO row, FullSyncWizardConfigVO config, Long environmentCode) {
        return trigger(row, config, environmentCode, Map.of());
    }

    /** startParams 会作为 -i 参数传给 Worker 启动器；除关联编号外只允许平台生成的数字参数。 */
    Integer trigger(FullSyncWizardDO row, FullSyncWizardConfigVO config, Long environmentCode,
                    Map<String, Integer> startParams) {
        var params = new JSONObject().set(RUN_PARAM, row.getSubmitRequestId());
        startParams.forEach((key, value) -> params.set(key, String.valueOf(value)));
        var request = new TriggerWorkflowDefinitionRequest().setWorkflowDefinitionCode(row.getDsWorkflowCode())
                .setScheduleTime("").setFailureStrategy(failureStrategy(config)).setWarningType("NONE").setExecType("START_PROCESS")
                .setWorkflowInstancePriority(config.getTaskPriority()).setWorkerGroup(row.getDsWorkerGroup())
                .setTenantCode(row.getDsTenantCode()).setEnvironmentCode(environmentCode)
                .setStartParams(params.toString()).setDryRun(0);
        JSONArray ids = checked(client.executor().triggerWorkflowDefinition(row.getDsProjectCode(), request))
                .getJSONArray("data");
        Long id = ids == null || ids.size() != 1 ? null : ids.getLong(0);
        if (id == null || id <= 0 || id > Integer.MAX_VALUE) {
            throw new IllegalStateException("DS 未返回有效的唯一实例编号");
        }
        return id.intValue();
    }

    /** 尚未结束的实例。 */
    record ActiveInstance(int id, String state) {
        /** DS 已受理停止、正在结束。 */
        boolean stopping() {
            return "READY_STOP".equals(state);
        }
    }

    /** 暂停中的旧实例仍可恢复，也必须阻止编辑或再次启动。 */
    List<ActiveInstance> activeInstances(FullSyncWizardDO row) {
        var active = new ArrayList<ActiveInstance>();
        visitInstances(row, instance -> {
            String state = instance.getStr("state");
            if (state == null || state.isBlank()) {
                throw new IllegalStateException("DS 实例状态不可核验");
            }
            if (!FINISHED_STATES.contains(state)) {
                active.add(new ActiveInstance(instance.getInt("id"), state));
            }
        });
        return active;
    }

    /** 手动任务上一次执行的结局。 */
    enum LastRun {
        /** 已成功：一次性追加已经完成。 */
        SUCCEEDED,
        /** 还没有结束，包括暂停中。 */
        ACTIVE,
        /** 失败、被停止或被终止。 */
        UNSUCCESSFUL,
        /** DS 上已经没有这个实例的记录，无法确认结局。 */
        MISSING
    }

    /** 按本工作流的实例列表判断指定实例的结局；别的工作流的实例和已被清理的实例都算 MISSING。 */
    LastRun lastRun(FullSyncWizardDO row, int instanceId) {
        var states = new ArrayList<String>(1);
        visitInstances(row, instance -> {
            if (!Objects.equals(instance.getInt("id"), instanceId)) {
                return;
            }
            String state = instance.getStr("state");
            if (state == null || state.isBlank()) {
                throw new IllegalStateException("DS 实例状态不可核验");
            }
            states.add(state);
        });
        if (states.isEmpty()) {
            return LastRun.MISSING;
        }
        if ("SUCCESS".equals(states.getFirst())) {
            return LastRun.SUCCEEDED;
        }
        return FINISHED_STATES.contains(states.getFirst()) ? LastRun.UNSUCCESSFUL : LastRun.ACTIVE;
    }

    void stop(FullSyncWizardDO row, int instanceId) {
        checked(client.executor().controlWorkflowInstance(row.getDsProjectCode(), instanceId, "STOP"));
    }

    private static String failureStrategy(FullSyncWizardConfigVO config) {
        return Boolean.TRUE.equals(config.getErrorContinue()) ? "CONTINUE" : "END";
    }

    private void visitInstances(FullSyncWizardDO row, Consumer<JSONObject> visit) {
        var seen = new HashSet<Integer>();
        Long total = null;
        for (int page = 1; ; page++) {
            var query = new QueryWorkflowInstanceListRequest().setWorkflowDefinitionCode(row.getDsWorkflowCode())
                    .setPageNo(page).setPageSize(INSTANCE_PAGE_SIZE);
            var data = checked(client.workflowInstance().queryWorkflowInstanceList(row.getDsProjectCode(), query))
                    .getJSONObject("data");
            var items = data == null ? null : data.getJSONArray("totalList");
            if (items == null) {
                throw new IllegalStateException("DS 实例查询未返回分页结果");
            }
            Long pageTotal = data.getLong("total");
            if (page > 1 && !Objects.equals(total, pageTotal)) {
                throw new IllegalStateException("DS 实例列表已变化，请重新核对");
            }
            total = pageTotal;
            for (Object item : items) {
                var instance = new JSONObject(item);
                Integer id = instance.getInt("id");
                Long code = instance.getLong("workflowDefinitionCode");
                if (id == null || id <= 0 || code == null || !seen.add(id)) {
                    throw new IllegalStateException("DS 实例身份或分页不可核验");
                }
                if (code.equals(row.getDsWorkflowCode())) {
                    visit.accept(instance);
                }
            }
            if (total != null && seen.size() == total || total == null && items.size() < INSTANCE_PAGE_SIZE) {
                return;
            }
            if (items.size() != INSTANCE_PAGE_SIZE || total != null && seen.size() > total) {
                throw new IllegalStateException("DS 实例分页数量不可核验");
            }
        }
    }

    Integer findTriggeredInstance(FullSyncWizardDO row) {
        var matches = new ArrayList<Integer>(1);
        visitInstances(row, instance -> {
            JSONArray params = instance.getJSONArray("globalParams");
            if (params == null || params.stream().map(JSONObject::new).noneMatch(param ->
                    RUN_PARAM.equals(param.getStr("prop"))
                            && Objects.equals(row.getSubmitRequestId(), param.getStr("value")))) {
                return;
            }
            if (!matches.isEmpty()) {
                throw new IllegalStateException("DS 实例身份不唯一");
            }
            matches.add(instance.getInt("id"));
        });
        return matches.isEmpty() ? null : matches.getFirst();
    }

    Long environmentCode(String engine) {
        return properties.getEngineEnvironmentCodes().getOrDefault(engine, properties.getEnvironmentCode());
    }

    /** DS 返回了明确的失败回执：请求没有被执行，不存在稍后才生效的可能。 */
    private static final class Rejected extends IllegalStateException {

        private final int code;

        Rejected(int code) {
            super("DS 拒绝了操作");
            this.code = code;
        }
    }

    /** DS 明确拒绝请求时返回它的错误码；没有回执、超时或回执不完整时返回 null，这些情况下请求可能已经执行。 */
    static Integer rejectionCode(RuntimeException failure) {
        if (failure instanceof Rejected rejected) {
            return rejected.code;
        }
        // 客户端默认在业务失败时直接抛出并带上 DS 的错误码；网络错误和非 2xx 响应没有错误码。
        return failure instanceof DolphinSchedulerException scheduler ? scheduler.getCode() : null;
    }

    private static JSONObject checked(JSONObject response) {
        Integer code = response == null ? null : response.getInt("code");
        if (code == null) {
            throw new IllegalStateException("DS 操作未获得成功回执");
        }
        if (code != 0) {
            throw new Rejected(code);
        }
        return response;
    }

    private static boolean online(String state) {
        return switch (String.valueOf(state)) {
            case "ONLINE" -> true;
            case "OFFLINE" -> false;
            default -> throw new IllegalStateException("DS 返回未识别的上线状态");
        };
    }
}
