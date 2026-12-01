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
import java.util.List;
import java.util.Objects;

/** 以向导冻结的受管身份调用 DolphinScheduler。 */
@Component
class FullSyncDsRuntime {

    private static final ZoneId SCHEDULE_ZONE = ZoneId.of("Asia/Shanghai");
    private static final String RUN_PARAM = "full_sync_request_id";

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
        var request = WorkflowDefinitionParameters.build(name, "整库同步 " + row.getId(), nodes, codes.toList(Long.class),
                new WorkflowDefinitionParameters.Execution(config.getTaskPriority(), row.getDsWorkerGroup(),
                        environmentCode, config.getRetryTimes(), config.getRetryInterval(), config.getDelayTime(),
                        config.getExecutionStrategy()));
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

    void verifyDatasources(FullSyncPlanCompiler.Plan plan) {
        verifyDatasource(plan.sourceDatasourceId(), plan.sourceDatasourceType());
        if (!Objects.equals(plan.targetDatasourceId(), plan.sourceDatasourceId())
                || !Objects.equals(plan.targetDatasourceType(), plan.sourceDatasourceType())) {
            verifyDatasource(plan.targetDatasourceId(), plan.targetDatasourceType());
        }
    }

    private void verifyDatasource(int id, String type) {
        var data = checked(client.dataSource().queryDataSource(id)).getJSONObject("data");
        if (data == null || !Objects.equals(data.getInt("id"), id) || !Objects.equals(type, data.getStr("type"))) {
            throw new IllegalStateException("DS 数据源身份或类型不可核验");
        }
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
        var request = new TriggerWorkflowDefinitionRequest().setWorkflowDefinitionCode(row.getDsWorkflowCode())
                .setScheduleTime("").setFailureStrategy("END").setWarningType("NONE").setExecType("START_PROCESS")
                .setWorkflowInstancePriority(config.getTaskPriority()).setWorkerGroup(row.getDsWorkerGroup())
                .setTenantCode(row.getDsTenantCode()).setEnvironmentCode(environmentCode)
                .setStartParams(new JSONObject().set(RUN_PARAM, row.getSubmitRequestId()).toString()).setDryRun(0);
        JSONArray ids = checked(client.executor().triggerWorkflowDefinition(row.getDsProjectCode(), request))
                .getJSONArray("data");
        Long id = ids == null || ids.size() != 1 ? null : ids.getLong(0);
        if (id == null || id <= 0 || id > Integer.MAX_VALUE) {
            throw new IllegalStateException("DS 未返回有效的唯一实例编号");
        }
        return id.intValue();
    }

    Integer findTriggeredInstance(FullSyncWizardDO row) {
        var query = new QueryWorkflowInstanceListRequest().setWorkflowDefinitionCode(row.getDsWorkflowCode())
                .setPageNo(1).setPageSize(100);
        var data = checked(client.workflowInstance().queryWorkflowInstanceList(row.getDsProjectCode(), query))
                .getJSONObject("data");
        var items = data == null ? null : data.getJSONArray("totalList");
        if (items == null) {
            throw new IllegalStateException("DS 实例查询未返回分页结果");
        }
        Integer matched = null;
        for (Object item : items) {
            var instance = new JSONObject(item);
            if (!Objects.equals(row.getDsWorkflowCode(), instance.getLong("workflowDefinitionCode"))) {
                continue;
            }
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
