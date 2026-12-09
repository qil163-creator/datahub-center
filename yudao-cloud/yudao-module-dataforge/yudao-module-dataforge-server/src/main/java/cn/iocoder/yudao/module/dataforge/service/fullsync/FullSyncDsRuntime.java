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
    /** 各版本 DS 都能按其筛选的结束状态；KILL 只有旧版本才有，不参与计数。 */
    private static final List<String> COUNTED_FINAL_STATES = List.of("SUCCESS", "FAILURE", "STOP");
    /** 逐页读实例时列表发生移动（新实例被触发）后的总尝试次数。 */
    private static final int HISTORY_ATTEMPTS = 3;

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
            throw new Unconfirmed("DS 未返回工作流编码");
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
            throw new Unconfirmed("DS 未返回完整节点编码");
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
            throw new Unconfirmed("DS 工作流查询缺少分页数据");
        }
        var matches = items.stream().map(JSONObject::new).filter(item -> name.equals(item.getStr("name"))).toList();
        // 一页没有装满才说明看全了模糊匹配的结果。
        if (matches.isEmpty() && items.size() < WORKFLOW_LOOKUP_SIZE) {
            return null;
        }
        if (matches.size() != 1 || matches.getFirst().getLong("code", 0L) <= 0) {
            throw new Unconfirmed("DS 工作流身份尚未确认");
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

    /** 删除调度器上的工作流定义，它已下线的调度随之删除；工作流在线或仍有实例运行时调度器会拒绝。 */
    void remove(FullSyncWizardDO row) {
        checked(client.workflowDefinition().deleteWorkflowDefinitionByCode(row.getDsProjectCode(), row.getDsWorkflowCode()));
    }

    boolean matchesWorkflowPlan(FullSyncWizardDO row, FullSyncWizardConfigVO config) {
        String name = workflowByCode(row).getStr("name");
        if (name == null || name.isBlank()) {
            throw new Unconfirmed("DS 工作流版本名称不可核验");
        }
        return workflowName(row, config).equals(name);
    }

    private JSONObject workflowByCode(FullSyncWizardDO row) {
        var data = checked(client.workflowDefinition().queryWorkflowDefinitionByCode(
                row.getDsProjectCode(), row.getDsWorkflowCode())).getJSONObject("data");
        var workflow = data == null ? null : data.getJSONObject("workflowDefinition");
        if (row.getDsWorkflowCode() == null || workflow == null || !row.getDsWorkflowCode().equals(workflow.getLong("code"))) {
            throw new Unconfirmed("DS 工作流身份不可核验");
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
            throw new Unconfirmed("DS 调度状态不唯一");
        }
        if (items.isEmpty()) {
            // 包括平台记过调度编号、但调度已被人在 DS 上删除的情况：按没有调度处理，下次启用时重新创建。
            return new Schedule(null, false);
        }
        var schedule = items.getJSONObject(0);
        Integer id = schedule.getInt("id");
        if (id == null || id <= 0 || !Objects.equals(row.getDsWorkflowCode(), schedule.getLong("workflowDefinitionCode"))
                || row.getDsScheduleId() != null && !row.getDsScheduleId().equals(id)) {
            throw new Unconfirmed("DS 调度身份不可核验");
        }
        return new Schedule(id, online(schedule.getStr("releaseState")));
    }

    Integer createSchedule(FullSyncWizardDO row, FullSyncWizardConfigVO config, Long environmentCode) {
        var request = scheduleRequest(row, config, environmentCode);
        var data = checked(client.schedule().createSchedule(row.getDsProjectCode(), request)).getJSONObject("data");
        Integer id = data == null ? null : data.getInt("id");
        if (id == null || id <= 0) {
            throw new Unconfirmed("DS 未返回调度编号");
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
            throw new Unconfirmed("DS 未返回有效的唯一实例编号");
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
        for (var instance : history(row, true)) {
            if (instance.state() == null || instance.state().isBlank()) {
                throw new Unconfirmed("DS 实例状态不可核验");
            }
            if (!FINISHED_STATES.contains(instance.state())) {
                active.add(new ActiveInstance(instance.id(), instance.state()));
            }
        }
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
        var listed = history(row, false).stream().filter(instance -> instance.id() == instanceId).findFirst();
        if (listed.isEmpty()) {
            return LastRun.MISSING;
        }
        String state = listed.get().state();
        if (state == null || state.isBlank()) {
            throw new Unconfirmed("DS 实例状态不可核验");
        }
        if ("SUCCESS".equals(state)) {
            return LastRun.SUCCEEDED;
        }
        return FINISHED_STATES.contains(state) ? LastRun.UNSUCCESSFUL : LastRun.ACTIVE;
    }

    void stop(FullSyncWizardDO row, int instanceId) {
        checked(client.executor().controlWorkflowInstance(row.getDsProjectCode(), instanceId, "STOP"));
    }

    private static String failureStrategy(FullSyncWizardConfigVO config) {
        return Boolean.TRUE.equals(config.getErrorContinue()) ? "CONTINUE" : "END";
    }

    /** 实例列表里属于本工作流的一行；requested 表示它带着当前这次操作的关联编号。 */
    private record Listed(int id, String state, boolean requested) {
    }

    /** 一页实例：ids 是 DS 返回的全部行，unsettled 是其中状态不在可计数结束状态里的行数，两者都含不属于本工作流的行。 */
    private record InstancePage(List<Integer> ids, List<Listed> owned, int unsettled, Long total) {
    }

    /** 读实例期间列表发生了移动，重新读一遍即可。 */
    private static final class HistoryMoved extends Unconfirmed {

        HistoryMoved() {
            super("DS 实例列表已变化，请重新核对");
        }
    }

    /**
     * 本工作流的实例。
     *
     * @param unfinishedOnly 调用方只关心还没结束的实例：历史超过一页时，先用按状态的计数证明第一页之外全部已结束，
     *                       证明成立就不再往后读；此时返回的只有第一页，不能用来查找某个具体的旧实例
     */
    private List<Listed> history(FullSyncWizardDO row, boolean unfinishedOnly) {
        for (int attempt = 1; ; attempt++) {
            try {
                return readHistory(row, unfinishedOnly);
            } catch (HistoryMoved moved) {
                if (attempt >= HISTORY_ATTEMPTS) {
                    throw moved;
                }
            }
        }
    }

    private List<Listed> readHistory(FullSyncWizardDO row, boolean unfinishedOnly) {
        var seen = new HashSet<Integer>();
        var owned = new ArrayList<Listed>();
        Long total = null;
        for (int page = 1; ; page++) {
            var listed = instancePage(row, null, page, INSTANCE_PAGE_SIZE);
            if (page > 1 && !Objects.equals(total, listed.total())) {
                throw new HistoryMoved();
            }
            total = listed.total();
            for (Integer id : listed.ids()) {
                if (!seen.add(id)) {
                    // 新实例插到前面时，上一页的末尾会在这一页再出现一次。
                    throw new HistoryMoved();
                }
            }
            owned.addAll(listed.owned());
            if (total != null && seen.size() == total || total == null && listed.ids().size() < INSTANCE_PAGE_SIZE) {
                return owned;
            }
            if (listed.ids().size() != INSTANCE_PAGE_SIZE || total != null && seen.size() > total) {
                throw new Unconfirmed("DS 实例分页数量不可核验");
            }
            if (page == 1 && unfinishedOnly) {
                var proven = firstPageIfRestIsFinished(row);
                if (proven != null) {
                    return proven;
                }
            }
        }
    }

    /**
     * 历史超过一页时，证明第一页之外的实例全部已结束：成立则返回第一页上本工作流的实例，否则返回 null，由调用方逐页核对。
     *
     * <p>证明方法：各结束状态的实例数，加上第一页上不属于这些状态的实例，正好等于总数。第一页必须在计数之后重新读取：
     * 沿用计数之前读到的第一页时，期间结束的实例会同时被算作“已结束”和“未结束”，正好掩盖一个更早的暂停实例。
     * 重新读取后，计数期间的状态变化只会让等式不成立。DS 不支持按状态筛选、计数对不上或查询出错时同样返回 null。</p>
     */
    private List<Listed> firstPageIfRestIsFinished(FullSyncWizardDO row) {
        try {
            long finished = 0;
            for (String state : COUNTED_FINAL_STATES) {
                Long count = instancePage(row, state, 1, 1).total();
                if (count == null) {
                    return null;
                }
                finished += count;
            }
            var first = instancePage(row, null, 1, INSTANCE_PAGE_SIZE);
            return first.total() != null && finished + first.unsettled() == first.total() ? first.owned() : null;
        } catch (RuntimeException unsupported) {
            return null;
        }
    }

    private InstancePage instancePage(FullSyncWizardDO row, String state, int pageNo, int pageSize) {
        var query = new QueryWorkflowInstanceListRequest().setWorkflowDefinitionCode(row.getDsWorkflowCode())
                .setStateType(state).setPageNo(pageNo).setPageSize(pageSize);
        var data = checked(client.workflowInstance().queryWorkflowInstanceList(row.getDsProjectCode(), query))
                .getJSONObject("data");
        var items = data == null ? null : data.getJSONArray("totalList");
        if (items == null) {
            throw new Unconfirmed("DS 实例查询未返回分页结果");
        }
        var ids = new ArrayList<Integer>(items.size());
        var owned = new ArrayList<Listed>(items.size());
        int unsettled = 0;
        for (Object item : items) {
            var instance = new JSONObject(item);
            Integer id = instance.getInt("id");
            Long code = instance.getLong("workflowDefinitionCode");
            if (id == null || id <= 0 || code == null) {
                throw new Unconfirmed("DS 实例身份或分页不可核验");
            }
            ids.add(id);
            String instanceState = instance.getStr("state");
            if (!COUNTED_FINAL_STATES.contains(String.valueOf(instanceState))) {
                unsettled++;
            }
            if (code.equals(row.getDsWorkflowCode())) {
                owned.add(new Listed(id, instanceState, requestedBy(row, instance)));
            }
        }
        return new InstancePage(ids, owned, unsettled, data.getLong("total"));
    }

    private static boolean requestedBy(FullSyncWizardDO row, JSONObject instance) {
        JSONArray params = instance.getJSONArray("globalParams");
        return params != null && params.stream().map(JSONObject::new).anyMatch(param ->
                RUN_PARAM.equals(param.getStr("prop")) && Objects.equals(row.getSubmitRequestId(), param.getStr("value")));
    }

    Integer findTriggeredInstance(FullSyncWizardDO row) {
        var matches = history(row, false).stream().filter(Listed::requested).map(Listed::id).toList();
        if (matches.size() > 1) {
            throw new Unconfirmed("DS 实例身份不唯一");
        }
        return matches.isEmpty() ? null : matches.getFirst();
    }

    Long environmentCode(String engine) {
        return properties.getEngineEnvironmentCodes().getOrDefault(engine, properties.getEnvironmentCode());
    }

    /** 本模块自己写的失败说明：不含外部系统返回的内容，可以展示给用户，也可以写入日志。 */
    static class Unconfirmed extends IllegalStateException {

        Unconfirmed(String message) {
            super(message);
        }
    }

    /** DS 返回了明确的失败回执：请求没有被执行，不存在稍后才生效的可能。 */
    private static final class Rejected extends Unconfirmed {

        private final int code;

        Rejected(int code) {
            super("DS 拒绝了操作（错误码 " + code + "）");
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
            throw new Unconfirmed("DS 操作未获得成功回执");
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
            default -> throw new Unconfirmed("DS 返回未识别的上线状态");
        };
    }
}
