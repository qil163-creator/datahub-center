package cn.iocoder.yudao.module.dataforge.service.fullsync;

import cn.hutool.json.JSONArray;
import cn.hutool.json.JSONObject;
import cn.iocoder.yudao.framework.dolphinscheduler.DolphinSchedulerClient;
import cn.iocoder.yudao.framework.dolphinscheduler.model.WorkflowDefinitionParameters;
import cn.iocoder.yudao.framework.dolphinscheduler.request.CreateScheduleRequest;
import cn.iocoder.yudao.framework.dolphinscheduler.request.QueryWorkflowInstanceListRequest;
import cn.iocoder.yudao.framework.dolphinscheduler.request.TriggerWorkflowDefinitionRequest;
import cn.iocoder.yudao.module.dataforge.controller.admin.fullsync.vo.FullSyncWizardConfigVO;
import cn.iocoder.yudao.module.dataforge.dal.dataobject.fullsync.FullSyncWizardDO;
import cn.iocoder.yudao.module.dataforge.service.integration.IntegrationRuntimeProperties;
import jakarta.annotation.Resource;
import org.springframework.stereotype.Component;

import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** 以向导冻结的受管身份调用 DolphinScheduler。 */
@Component
class FullSyncDsRuntime {

    private static final ZoneId SCHEDULE_ZONE = ZoneId.of("Asia/Shanghai");
    private static final String RUN_PARAM = "full_sync_request_id";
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
        String name = workflowName(row, config);
        var codes = checked(client.taskDefinition().genTaskCodeList(row.getDsProjectCode(), nodes.size()))
                .getJSONArray("data");
        if (codes == null || codes.size() != nodes.size()) {
            throw new IllegalStateException("DS 未返回完整节点编码");
        }
        // 实时同步的失败重试由 Zeta 在作业内从断点恢复；DS 重跑节点只会重复提交，所以节点不重试，
        // 并用串行抛弃保证同一任务不会并行出现两个守护实例。
        boolean realtime = FullSyncPlanCompiler.METHOD_REALTIME.equals(config.getExecutionMethod());
        var request = WorkflowDefinitionParameters.build(name, "整库同步 " + row.getId(), nodes, codes.toList(Long.class),
                new WorkflowDefinitionParameters.Execution(config.getTaskPriority(), row.getDsWorkerGroup(),
                        environmentCode, realtime ? 0 : config.getRetryTimes(), config.getRetryInterval(),
                        realtime ? 0 : config.getDelayTime(),
                        realtime ? "SERIAL_DISCARD" : config.getExecutionStrategy()));
        var data = checked(client.workflowDefinition().createWorkflowDefinition(row.getDsProjectCode(), request))
                .getJSONObject("data");
        Long workflowCode = data == null ? null : data.getLong("code");
        if (workflowCode == null || workflowCode <= 0) {
            throw new IllegalStateException("DS 未返回工作流编码");
        }
        return workflowCode;
    }

    private String workflowName(FullSyncWizardDO row, FullSyncWizardConfigVO config) {
        return "dh_full_sync_" + row.getId() + "_" + config.getNativePlanFingerprint().substring(0, 16);
    }

    Long findCreatedWorkflow(FullSyncWizardDO row, FullSyncWizardConfigVO config) {
        String name = workflowName(row, config);
        var data = checked(client.workflowDefinition().queryWorkflowDefinitionListPaging(
                row.getDsProjectCode(), name, null, null, 1, 2)).getJSONObject("data");
        var items = data == null ? null : data.getJSONArray("totalList");
        if (items == null) {
            throw new IllegalStateException("DS 工作流查询缺少分页数据");
        }
        var matches = items.stream().map(JSONObject::new).filter(item -> name.equals(item.getStr("name"))).toList();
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
        var data = checked(client.workflowDefinition().queryWorkflowDefinitionByCode(
                row.getDsProjectCode(), row.getDsWorkflowCode())).getJSONObject("data");
        var workflow = data == null ? null : data.getJSONObject("workflowDefinition");
        if (workflow == null || !Objects.equals(row.getDsWorkflowCode(), workflow.getLong("code"))) {
            throw new IllegalStateException("DS 工作流身份不可核验");
        }
        return online(workflow.getStr("releaseState"));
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
        ZonedDateTime now = ZonedDateTime.now(SCHEDULE_ZONE);
        var schedule = new JSONObject().set("startTime", now.toInstant().toEpochMilli())
                .set("endTime", now.plusYears(10).toInstant().toEpochMilli())
                .set("crontab", config.getCron()).set("timezoneId", SCHEDULE_ZONE.getId());
        var request = new CreateScheduleRequest().setWorkflowDefinitionCode(row.getDsWorkflowCode())
                .setSchedule(schedule.toString()).setWarningType("NONE").setFailureStrategy("END")
                .setWorkerGroup(row.getDsWorkerGroup()).setTenantCode(row.getDsTenantCode())
                .setEnvironmentCode(environmentCode).setWorkflowInstancePriority(config.getTaskPriority());
        var data = checked(client.schedule().createSchedule(row.getDsProjectCode(), request)).getJSONObject("data");
        Integer id = data == null ? null : data.getInt("id");
        if (id == null || id <= 0) {
            throw new IllegalStateException("DS 未返回调度编号");
        }
        return id;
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
                .setScheduleTime("").setFailureStrategy("END").setWarningType("NONE").setExecType("START_PROCESS")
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

    /** 列出本工作流尚未结束的实例；实时任务据此判断是否已在运行。只看最近 100 个实例，活动实例总在其中。 */
    List<ActiveInstance> activeInstances(FullSyncWizardDO row) {
        var active = new ArrayList<ActiveInstance>();
        for (JSONObject instance : recentInstances(row)) {
            Integer id = instance.getInt("id");
            String state = instance.getStr("state");
            if (id == null || id <= 0 || state == null) {
                throw new IllegalStateException("DS 实例状态不可核验");
            }
            if (!FINISHED_STATES.contains(state)) {
                active.add(new ActiveInstance(id, state));
            }
        }
        return active;
    }

    void stop(FullSyncWizardDO row, int instanceId) {
        checked(client.executor().controlWorkflowInstance(row.getDsProjectCode(), instanceId, "STOP"));
    }

    private List<JSONObject> recentInstances(FullSyncWizardDO row) {
        var query = new QueryWorkflowInstanceListRequest().setWorkflowDefinitionCode(row.getDsWorkflowCode())
                .setPageNo(1).setPageSize(100);
        var data = checked(client.workflowInstance().queryWorkflowInstanceList(row.getDsProjectCode(), query))
                .getJSONObject("data");
        var items = data == null ? null : data.getJSONArray("totalList");
        if (items == null) {
            throw new IllegalStateException("DS 实例查询未返回分页结果");
        }
        return items.stream().map(JSONObject::new)
                .filter(instance -> Objects.equals(row.getDsWorkflowCode(), instance.getLong("workflowDefinitionCode")))
                .toList();
    }

    Integer findTriggeredInstance(FullSyncWizardDO row) {
        Integer matched = null;
        for (JSONObject instance : recentInstances(row)) {
            JSONArray params = instance.getJSONArray("globalParams");
            if (params == null || params.stream().map(JSONObject::new).noneMatch(param ->
                    RUN_PARAM.equals(param.getStr("prop"))
                            && Objects.equals(row.getSubmitRequestId(), param.getStr("value")))) {
                continue;
            }
            Integer id = instance.getInt("id");
            if (id == null || id <= 0 || matched != null) {
                throw new IllegalStateException("DS 实例身份不唯一");
            }
            matched = id;
        }
        return matched;
    }

    Long environmentCode(String engine) {
        return properties.getEngineEnvironmentCodes().getOrDefault(engine, properties.getEnvironmentCode());
    }

    private static JSONObject checked(JSONObject response) {
        if (response == null || response.getInt("code", -1) != 0) {
            throw new IllegalStateException("DS 操作未获得成功回执");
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
