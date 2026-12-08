package cn.iocoder.yudao.module.dataforge.service.fullsync;

import cn.hutool.json.JSONArray;
import cn.hutool.json.JSONObject;
import cn.iocoder.yudao.framework.dolphinscheduler.DolphinSchedulerClient;
import cn.iocoder.yudao.framework.dolphinscheduler.api.ScheduleApi;
import cn.iocoder.yudao.framework.dolphinscheduler.api.TaskDefinitionApi;
import cn.iocoder.yudao.framework.dolphinscheduler.api.WorkflowDefinitionApi;
import cn.iocoder.yudao.framework.dolphinscheduler.api.WorkflowInstanceApi;
import cn.iocoder.yudao.framework.dolphinscheduler.core.DolphinSchedulerHttp;
import cn.iocoder.yudao.framework.dolphinscheduler.model.WorkflowDefinitionParameters.Node;
import cn.iocoder.yudao.module.dataforge.controller.admin.fullsync.vo.FullSyncWizardConfigVO;
import cn.iocoder.yudao.module.dataforge.dal.dataobject.fullsync.FullSyncWizardDO;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class FullSyncDsRuntimeTest {
    private static final long WORKFLOW_CODE = 9_007_199_254_740_993L;
    private static final String DEFINITION = "/projects/21/workflow-definition/" + WORKFLOW_CODE;
    private static final String INSTANCES = "/projects/21/workflow-instances";
    private static final String PLAN_NAME = "dh_full_sync_7_0123456789abcdef";

    private final DolphinSchedulerHttp http = mock(DolphinSchedulerHttp.class);
    private final FullSyncDsRuntime runtime = new FullSyncDsRuntime();
    private final FullSyncWizardDO row = new FullSyncWizardDO();
    private final FullSyncWizardConfigVO config = new FullSyncWizardConfigVO();

    @BeforeEach
    void setUp() {
        var client = mock(DolphinSchedulerClient.class);
        when(client.workflowDefinition()).thenReturn(new WorkflowDefinitionApi(http));
        when(client.taskDefinition()).thenReturn(new TaskDefinitionApi(http));
        when(client.schedule()).thenReturn(new ScheduleApi(http));
        when(client.workflowInstance()).thenReturn(new WorkflowInstanceApi(http));
        ReflectionTestUtils.setField(runtime, "client", client);
        row.setId(7L);
        row.setDsProjectCode(21L);
        row.setDsWorkflowCode(WORKFLOW_CODE);
        row.setDsTenantCode("analytics");
        row.setDsWorkerGroup("sync-group");
        config.setNativePlanFingerprint("0123456789abcdef1234567890abcdef");
    }

    @Test
    void revisesTheOriginalWorkflowOfflineWithTheNewGraphAndRuntimeSettings() {
        config.setRetryTimes(2);
        config.setRetryInterval(3);
        config.setDelayTime(4);
        List<Node> nodes = List.of(new Node("source", "采集", "SEATUNNEL", Map.of("plan", "new"), List.of()),
                new Node("target", "同步", "SEATUNNEL", Map.of(), List.of("source")));
        String codes = "/projects/21/task-definition/gen-task-codes";
        when(http.get(codes, Map.of("genNum", 2))).thenReturn(ok(List.of(99L, 101L)));
        when(http.putForm(eq(DEFINITION), anyMap())).thenReturn(ok(null));

        runtime.updateWorkflow(row, config, nodes, 17L);

        ArgumentCaptor<Map<String, Object>> form = ArgumentCaptor.captor();
        verify(http).get(codes, Map.of("genNum", 2));
        verify(http).putForm(eq(DEFINITION), form.capture());
        verifyNoMoreInteractions(http);
        assertThat(form.getValue()).containsEntry("name", PLAN_NAME).containsEntry("executionType", "SERIAL_WAIT")
                .containsEntry("releaseState", "OFFLINE").containsEntry("globalParams", "[]");
        var definition = new JSONArray(form.getValue().get("taskDefinitionJson").toString()).getJSONObject(0);
        assertThat(definition.getLong("environmentCode")).isEqualTo(17L);
        assertThat(definition.getStr("workerGroup")).isEqualTo("sync-group");
        assertThat(definition.getInt("failRetryTimes")).isEqualTo(2);
        assertThat(definition.getInt("failRetryInterval")).isEqualTo(3);
        assertThat(definition.getInt("delayTime")).isEqualTo(4);
        assertThat(definition.getJSONObject("taskParams").getStr("plan")).isEqualTo("new");
        var relation = new JSONArray(form.getValue().get("taskRelationJson").toString()).getJSONObject(1);
        assertThat(relation.getLong("preTaskCode")).isEqualTo(99L);
        assertThat(relation.getLong("postTaskCode")).isEqualTo(101L);
    }

    @Test
    void verifiesBothTheReturnedWorkflowCodeAndFrozenPlanName() {
        when(http.get(DEFINITION, Map.of())).thenReturn(
                workflow(WORKFLOW_CODE, PLAN_NAME), workflow(WORKFLOW_CODE, "older"),
                workflow(WORKFLOW_CODE + 1, PLAN_NAME), workflow(WORKFLOW_CODE, null));
        assertThat(runtime.matchesWorkflowPlan(row, config)).isTrue();
        assertThat(runtime.matchesWorkflowPlan(row, config)).isFalse();
        assertThatIllegalStateException().isThrownBy(() -> runtime.matchesWorkflowPlan(row, config));
        assertThatIllegalStateException().isThrownBy(() -> runtime.matchesWorkflowPlan(row, config));
    }

    @Test
    void updatesOnlyTheExistingScheduleWithTheEditedCronAndFrozenPolicy() {
        config.setCron("0 15 5 * * ?");
        config.setTaskPriority("HIGH");
        config.setErrorContinue(true);
        String path = "/projects/21/schedules/18";
        when(http.putForm(eq(path), anyMap())).thenReturn(ok(null), new JSONObject().set("code", 501));
        runtime.updateSchedule(row, 18, config, 17L);

        ArgumentCaptor<Map<String, Object>> form = ArgumentCaptor.captor();
        verify(http).putForm(eq(path), form.capture());
        verifyNoMoreInteractions(http);
        assertThat(form.getValue()).containsEntry("failureStrategy", "CONTINUE").containsEntry("workerGroup", "sync-group")
                .containsEntry("tenantCode", "analytics").containsEntry("environmentCode", 17L)
                .containsEntry("workflowInstancePriority", "HIGH");
        var schedule = new JSONObject(form.getValue().get("schedule").toString());
        assertThat(schedule.getStr("timezoneId")).isEqualTo("Asia/Shanghai");
        assertThat(schedule.getStr("crontab")).isEqualTo("0 15 5 * * ?");
        assertThat(schedule.getLong("endTime")).isGreaterThan(schedule.getLong("startTime"));
        assertThatIllegalStateException().isThrownBy(() -> runtime.updateSchedule(row, 18, config, 17L));
    }

    @Test
    void olderPausedInstancesAndTriggerReceiptsAreFoundBeyondTheFirstPage() {
        var finished = new JSONArray();
        for (int id = 3; id <= 102; id++) {
            finished.add(instance(id, "SUCCESS"));
        }
        var paused = instance(2, "PAUSE")
                .set("globalParams", List.of(Map.of("prop", "full_sync_request_id", "value", "req")));
        row.setSubmitRequestId("req");
        when(http.get(INSTANCES, page(1))).thenReturn(ok(Map.of("total", 102, "totalList", finished)));
        when(http.get(INSTANCES, page(2))).thenReturn(ok(Map.of("total", 102, "totalList",
                List.of(paused, instance(1, "RUNNING_EXECUTION").set("workflowDefinitionCode", WORKFLOW_CODE + 1)))));

        assertThat(runtime.activeInstances(row)).containsExactly(new FullSyncDsRuntime.ActiveInstance(2, "PAUSE"));
        assertThat(runtime.findTriggeredInstance(row)).isEqualTo(2);
    }

    @Test
    void rejectsAnIncompleteHistoryInsteadOfTreatingTheWorkflowAsInactive() {
        when(http.get(INSTANCES, page(1))).thenReturn(ok(Map.of("total", 101, "totalList", List.of(instance(1, "STOP")))));
        assertThatIllegalStateException().isThrownBy(() -> runtime.activeInstances(row));
    }

    private static JSONObject ok(Object data) {
        return new JSONObject().set("code", 0).set("data", data);
    }

    private static JSONObject workflow(long code, String name) {
        return ok(Map.of("workflowDefinition", new JSONObject().set("code", code).set("name", name)));
    }

    private static JSONObject instance(int id, String state) {
        return new JSONObject().set("id", id).set("state", state).set("workflowDefinitionCode", WORKFLOW_CODE);
    }

    private static Map<String, Object> page(int number) {
        return Map.of("workflowDefinitionCode", WORKFLOW_CODE, "pageNo", number, "pageSize", 100);
    }
}
