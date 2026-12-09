package cn.iocoder.yudao.module.dataforge.service.fullsync;

import cn.hutool.json.JSONArray;
import cn.hutool.json.JSONObject;
import cn.iocoder.yudao.framework.dolphinscheduler.DolphinSchedulerClient;
import cn.iocoder.yudao.framework.dolphinscheduler.DolphinSchedulerException;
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

    @Test
    void tellsAnExplicitRejectionByDsApartFromAMissingOrIncompleteReceipt() {
        String path = "/projects/21/schedules/18";
        when(http.putForm(eq(path), anyMap())).thenReturn(new JSONObject().set("code", 501), new JSONObject(), null);

        var rejected = catchThrowableOfType(IllegalStateException.class, () -> runtime.updateSchedule(row, 18, config, 17L));
        assertThat(FullSyncDsRuntime.rejectionCode(rejected)).isEqualTo(501);
        // 回执不完整或没有回执时，请求可能已经执行，不能当作被拒绝。
        for (int attempt = 0; attempt < 2; attempt++) {
            var unknown = catchThrowableOfType(IllegalStateException.class,
                    () -> runtime.updateSchedule(row, 18, config, 17L));
            assertThat(unknown).isNotNull();
            assertThat(FullSyncDsRuntime.rejectionCode(unknown)).isNull();
        }
        // 客户端默认在业务失败时直接抛出，异常带着 DS 的错误码；网络或网关错误没有错误码。
        assertThat(FullSyncDsRuntime.rejectionCode(new DolphinSchedulerException("business failed", 50004, null)))
                .isEqualTo(50004);
        assertThat(FullSyncDsRuntime.rejectionCode(new DolphinSchedulerException("HTTP 502"))).isNull();
        assertThat(FullSyncDsRuntime.rejectionCode(new IllegalStateException("read timed out"))).isNull();
    }

    @Test
    void looksUpTheCreatedWorkflowByItsPlanNameAndReportsAbsenceOnlyWhenTheListingIsComplete() {
        String listing = "/projects/21/workflow-definition";
        var search = Map.<String, Object>of("searchVal", PLAN_NAME, "pageNo", 1, "pageSize", 2);
        when(http.get(listing, search)).thenReturn(
                ok(Map.of("totalList", List.of(Map.of("name", PLAN_NAME, "code", 88L)))),
                ok(Map.of("totalList", List.of())),
                ok(Map.of("totalList", List.of(Map.of("name", PLAN_NAME, "code", 88L),
                        Map.of("name", PLAN_NAME, "code", 89L)))),
                ok(Map.of("totalList", List.of(Map.of("name", PLAN_NAME + "_a", "code", 90L),
                        Map.of("name", PLAN_NAME + "_b", "code", 91L)))));

        assertThat(runtime.findCreatedWorkflow(row, config)).isEqualTo(88L);
        assertThat(runtime.findCreatedWorkflow(row, config)).isNull();
        // 重名，或一页被别的名字占满而看不全时，都不能下结论。
        assertThatIllegalStateException().isThrownBy(() -> runtime.findCreatedWorkflow(row, config));
        assertThatIllegalStateException().isThrownBy(() -> runtime.findCreatedWorkflow(row, config));
    }

    @Test
    void classifiesTheLastRunOfAManualTaskFromTheInstanceListedForItsWorkflow() {
        when(http.get(INSTANCES, page(1))).thenReturn(ok(Map.of("total", 7, "totalList", List.of(
                instance(1, "SUCCESS"), instance(2, "FAILURE"), instance(3, "STOP"), instance(4, "KILL"),
                instance(5, "RUNNING_EXECUTION"), instance(6, "PAUSE"),
                instance(7, "SUCCESS").set("workflowDefinitionCode", WORKFLOW_CODE + 1)))));

        assertThat(runtime.lastRun(row, 1)).isEqualTo(FullSyncDsRuntime.LastRun.SUCCEEDED);
        for (int unsuccessful : List.of(2, 3, 4)) {
            assertThat(runtime.lastRun(row, unsuccessful)).isEqualTo(FullSyncDsRuntime.LastRun.UNSUCCESSFUL);
        }
        // 暂停中的实例还能恢复，不算结束。
        for (int active : List.of(5, 6)) {
            assertThat(runtime.lastRun(row, active)).isEqualTo(FullSyncDsRuntime.LastRun.ACTIVE);
        }
        // 别的工作流的实例和已被清理的实例，都不能当作本任务的执行结果。
        for (int missing : List.of(7, 8)) {
            assertThat(runtime.lastRun(row, missing)).isEqualTo(FullSyncDsRuntime.LastRun.MISSING);
        }
    }

    @Test
    void scheduleDeletedInDsCountsAsNoScheduleButOneCreatedBySomeoneElseIsStillRefused() {
        row.setDsScheduleId(18);
        var foreign = new JSONObject().set("id", 19).set("workflowDefinitionCode", WORKFLOW_CODE)
                .set("releaseState", "ONLINE");
        when(http.get(eq("/projects/21/schedules"), anyMap())).thenReturn(
                ok(Map.of("total", 0, "totalList", List.of())), ok(Map.of("total", 1, "totalList", List.of(foreign))));

        // 调度被人在 DS 上删掉：按没有调度处理，之后可以重新创建。
        assertThat(runtime.findSchedule(row)).isEqualTo(new FullSyncDsRuntime.Schedule(null, false));
        assertThatIllegalStateException().isThrownBy(() -> runtime.findSchedule(row));
    }

    @Test
    void removingATaskDeletesItsWorkflowDefinitionAndReportsARefusal() {
        when(http.delete(DEFINITION, Map.of())).thenReturn(ok(null), new JSONObject().set("code", 50021));

        runtime.remove(row);

        verify(http).delete(DEFINITION, Map.of());
        // 工作流在线或仍有实例运行时 DS 会拒绝，调用方据此决定怎么处理。
        assertThatIllegalStateException().isThrownBy(() -> runtime.remove(row));
    }

    @Test
    void longHistoryIsProvenFinishedByStateCountsInsteadOfReadingEveryPage() {
        var recent = new JSONArray();
        recent.add(instance(5000, "RUNNING_EXECUTION"));
        // 旧版本 DS 的 KILL 不能按状态计数，只要它在第一页上就不影响结论。
        recent.add(instance(4999, "KILL"));
        for (int id = 4998; id > 4900; id--) {
            recent.add(instance(id, "SUCCESS"));
        }
        when(http.get(INSTANCES, page(1))).thenReturn(ok(Map.of("total", 5000, "totalList", recent)));
        when(http.get(INSTANCES, count("SUCCESS"))).thenReturn(ok(Map.of("total", 4000, "totalList", List.of())));
        when(http.get(INSTANCES, count("FAILURE"))).thenReturn(ok(Map.of("total", 900, "totalList", List.of())));
        when(http.get(INSTANCES, count("STOP"))).thenReturn(ok(Map.of("total", 98, "totalList", List.of())));

        assertThat(runtime.activeInstances(row))
                .containsExactly(new FullSyncDsRuntime.ActiveInstance(5000, "RUNNING_EXECUTION"));

        verify(http, never()).get(INSTANCES, page(2));
    }

    @Test
    void countsThatLeaveAnInstanceUnaccountedForFallBackToReadingEveryPage() {
        var finished = new JSONArray();
        for (int id = 3; id <= 102; id++) {
            finished.add(instance(id, "SUCCESS"));
        }
        when(http.get(INSTANCES, page(1))).thenReturn(ok(Map.of("total", 102, "totalList", finished)));
        when(http.get(INSTANCES, page(2))).thenReturn(ok(Map.of("total", 102, "totalList",
                List.of(instance(2, "PAUSE"), instance(1, "SUCCESS")))));
        when(http.get(INSTANCES, count("SUCCESS"))).thenReturn(ok(Map.of("total", 101, "totalList", List.of())));
        when(http.get(INSTANCES, count("FAILURE"))).thenReturn(ok(Map.of("total", 0, "totalList", List.of())));
        when(http.get(INSTANCES, count("STOP"))).thenReturn(ok(Map.of("total", 0, "totalList", List.of())));

        assertThat(runtime.activeInstances(row)).containsExactly(new FullSyncDsRuntime.ActiveInstance(2, "PAUSE"));
    }

    @Test
    void anInstanceFinishingWhileTheCountsAreTakenDoesNotHideAPausedOneFurtherBack() {
        // 第一页读到 102 还在运行；随后它结束了，于是按状态计数时它已被算进成功数。
        var first = new JSONArray();
        first.add(instance(102, "RUNNING_EXECUTION"));
        var later = new JSONArray();
        later.add(instance(102, "SUCCESS"));
        for (int id = 101; id >= 3; id--) {
            first.add(instance(id, "SUCCESS"));
            later.add(instance(id, "SUCCESS"));
        }
        when(http.get(INSTANCES, page(1))).thenReturn(ok(Map.of("total", 102, "totalList", first)),
                ok(Map.of("total", 102, "totalList", later)));
        when(http.get(INSTANCES, page(2))).thenReturn(ok(Map.of("total", 102, "totalList",
                List.of(instance(2, "PAUSE"), instance(1, "SUCCESS")))));
        when(http.get(INSTANCES, count("SUCCESS"))).thenReturn(ok(Map.of("total", 101, "totalList", List.of())));
        when(http.get(INSTANCES, count("FAILURE"))).thenReturn(ok(Map.of("total", 0, "totalList", List.of())));
        when(http.get(INSTANCES, count("STOP"))).thenReturn(ok(Map.of("total", 0, "totalList", List.of())));

        assertThat(runtime.activeInstances(row)).contains(new FullSyncDsRuntime.ActiveInstance(2, "PAUSE"));
    }

    @Test
    void historyThatMovesWhileItIsReadIsReadAgainAndFailsOnlyIfItKeepsMoving() {
        var before = new JSONArray();
        for (int id = 150; id > 50; id--) {
            before.add(instance(id, "SUCCESS"));
        }
        // 读第二页之前触发了一个新实例：列表整体后移一位。
        var after = new JSONArray();
        after.add(instance(151, "RUNNING_EXECUTION"));
        for (int id = 150; id > 51; id--) {
            after.add(instance(id, "SUCCESS"));
        }
        var rest = new JSONArray();
        for (int id = 51; id >= 1; id--) {
            rest.add(instance(id, "SUCCESS"));
        }
        when(http.get(INSTANCES, page(1))).thenReturn(ok(Map.of("total", 150, "totalList", before)),
                ok(Map.of("total", 151, "totalList", after)));
        when(http.get(INSTANCES, page(2))).thenReturn(ok(Map.of("total", 151, "totalList", rest)));

        assertThat(runtime.activeInstances(row))
                .containsExactly(new FullSyncDsRuntime.ActiveInstance(151, "RUNNING_EXECUTION"));

        when(http.get(INSTANCES, page(1))).thenReturn(ok(Map.of("total", 150, "totalList", before)));
        assertThatIllegalStateException().isThrownBy(() -> runtime.activeInstances(row));
    }

    /** 只取总数的按状态查询。 */
    private static Map<String, Object> count(String state) {
        return Map.of("workflowDefinitionCode", WORKFLOW_CODE, "stateType", state, "pageNo", 1, "pageSize", 1);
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
