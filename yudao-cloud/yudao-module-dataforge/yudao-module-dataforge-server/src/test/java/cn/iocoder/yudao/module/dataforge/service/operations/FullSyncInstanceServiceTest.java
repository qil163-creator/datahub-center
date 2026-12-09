package cn.iocoder.yudao.module.dataforge.service.operations;

import cn.hutool.json.JSONUtil;
import cn.iocoder.yudao.framework.common.exception.ServiceException;
import cn.iocoder.yudao.framework.common.pojo.PageParam;
import cn.iocoder.yudao.framework.dolphinscheduler.DolphinSchedulerClient;
import cn.iocoder.yudao.framework.dolphinscheduler.DolphinSchedulerException;
import cn.iocoder.yudao.framework.dolphinscheduler.api.ExecutorApi;
import cn.iocoder.yudao.framework.dolphinscheduler.api.LogApi;
import cn.iocoder.yudao.framework.dolphinscheduler.api.WorkflowInstanceApi;
import cn.iocoder.yudao.framework.dolphinscheduler.model.TaskLogPage;
import cn.iocoder.yudao.framework.dolphinscheduler.request.QueryWorkflowInstanceListRequest;
import cn.iocoder.yudao.module.dataforge.dal.dataobject.fullsync.FullSyncWizardDO;
import cn.iocoder.yudao.module.dataforge.dal.mysql.fullsync.FullSyncWizardMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import static cn.iocoder.yudao.module.dataforge.service.fullsync.FullSyncWizardService.EXECUTION_MODE_DOLPHIN_SEATUNNEL;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class FullSyncInstanceServiceTest {

    private final FullSyncInstanceService service = new FullSyncInstanceService();
    private final FullSyncWizardMapper mapper = mock(FullSyncWizardMapper.class);
    private final FullSyncWizardDO wizard = new FullSyncWizardDO();
    private final WorkflowInstanceApi workflows = mock(WorkflowInstanceApi.class);
    private final ExecutorApi executor = mock(ExecutorApi.class);
    private final LogApi logs = mock(LogApi.class);

    @BeforeEach
    void setUp() {
        var scheduler = mock(DolphinSchedulerClient.class);
        when(scheduler.workflowInstance()).thenReturn(workflows);
        when(scheduler.executor()).thenReturn(executor);
        when(scheduler.log()).thenReturn(logs);
        wizard.setId(17L);
        wizard.setExecutionMode(EXECUTION_MODE_DOLPHIN_SEATUNNEL);
        wizard.setConfigJson("{\"executionMethod\":\"CRON\"}");
        wizard.setDsProjectCode(123L);
        wizard.setDsWorkflowCode(9007199254740993L);
        when(mapper.selectById(17L)).thenReturn(wizard);
        ReflectionTestUtils.setField(service, "wizardMapper", mapper);
        ReflectionTestUtils.setField(service, "scheduler", scheduler);
    }

    @Test
    void pagesAllInstancesByFrozenDefinitionWithExactLongIdentity() {
        when(workflows.queryWorkflowInstanceList(eq(123L), any())).thenReturn(JSONUtil.parseObj("""
                {"code":0,"data":{"total":12,"totalList":[
                  {"id":8,"projectCode":123,"workflowDefinitionCode":"9007199254740993","name":"同步任务",
                   "state":"SUCCESS","startTime":"2026-11-01 02:00:00"}]}}
                """));
        var request = new PageParam();
        request.setPageNo(2);
        var page = service.page(17L, request);
        assertEquals(12L, page.getTotal());
        assertEquals("SUCCESS", page.getList().getFirst().status());
        assertEquals("2026-11-01T02:00+08:00", page.getList().getFirst().startTime());
        var captured = ArgumentCaptor.forClass(QueryWorkflowInstanceListRequest.class);
        verify(workflows).queryWorkflowInstanceList(eq(123L), captured.capture());
        assertEquals(9007199254740993L, captured.getValue().getWorkflowDefinitionCode());
        assertEquals(2, captured.getValue().getPageNo());
    }

    @Test
    void refusesAnotherWorkflowBeforeFetchingItsTaskLogs() {
        when(workflows.queryWorkflowInstanceById(123L, 8)).thenReturn(JSONUtil.parseObj("""
                {"code":0,"data":{"id":8,"projectCode":123,"workflowDefinitionCode":"9007199254740992"}}
                """));
        assertThrows(ServiceException.class, () -> service.log(17L, 8));
        verify(workflows, never()).queryTaskListByWorkflowInstanceId(any(), any());
        verifyNoInteractions(logs);
    }

    @Test
    void readsOnlyMatchingTaskLogsAndRedactsSecrets() {
        when(workflows.queryWorkflowInstanceById(123L, 8)).thenReturn(JSONUtil.parseObj("""
                {"code":0,"data":{"id":8,"projectCode":123,"workflowDefinitionCode":"9007199254740993"}}
                """));
        when(workflows.queryTaskListByWorkflowInstanceId(123L, 8)).thenReturn(JSONUtil.parseObj("""
                {"code":0,"data":{"taskList":[{"id":6,"projectCode":123,"workflowInstanceId":8,"name":"表A"}]}}
                """));
        when(logs.queryLogPage(6, 0, 200)).thenReturn(
                new TaskLogPage("written rows: 3\npassword=secret-value\n", 2, 2, false, false));
        var result = service.log(17L, 8);
        assertTrue(result.available());
        assertTrue(result.message().contains("written rows: 3"));
        assertFalse(result.message().contains("secret-value"));
    }

    @Test
    void exposesDsStateAndStopCapabilityWithoutPromotingStopToTerminal() {
        when(workflows.queryWorkflowInstanceList(eq(123L), any())).thenReturn(JSONUtil.parseObj("""
                {"code":0,"data":{"total":4,"totalList":[
                  {"id":8,"projectCode":123,"workflowDefinitionCode":"9007199254740993","state":"READY_STOP"},
                  {"id":9,"projectCode":123,"workflowDefinitionCode":"9007199254740993","state":"SUBMITTED_SUCCESS"},
                  {"id":10,"projectCode":123,"workflowDefinitionCode":"9007199254740993","state":"SERIAL_WAIT"},
                  {"id":11,"projectCode":123,"workflowDefinitionCode":"9007199254740993","state":"STOP"}]}}
                """));

        var result = service.page(17L, new PageParam()).getList();

        assertEquals("STOP_REQUESTED", result.get(0).status());
        assertFalse(result.get(0).canStop());
        assertFalse(result.get(1).canStop());
        assertTrue(result.get(2).canStop());
        assertEquals("STOPPED", result.get(3).status());
        assertFalse(result.get(3).canStop());
    }

    @Test
    void requestsStopForAnOwnedRunningInstance() {
        stubOwnedInstance("RUNNING_EXECUTION");
        when(executor.controlWorkflowInstance(123L, 8, "STOP")).thenReturn(JSONUtil.parseObj("{\"code\":0}"));

        service.stop(17L, 8);

        var calls = inOrder(workflows, executor);
        calls.verify(workflows).queryWorkflowInstanceById(123L, 8);
        calls.verify(executor).controlWorkflowInstance(123L, 8, "STOP");
        calls.verifyNoMoreInteractions();
    }

    @Test
    void refusesStoppingAnotherWorkflow() {
        when(workflows.queryWorkflowInstanceById(123L, 8)).thenReturn(JSONUtil.parseObj("""
                {"code":0,"data":{"id":8,"projectCode":123,"workflowDefinitionCode":"9007199254740992",
                "state":"RUNNING_EXECUTION"}}
                """));

        assertThrows(ServiceException.class, () -> service.stop(17L, 8));
        verifyNoInteractions(executor);
    }

    @Test
    void unpublishedTaskDoesNotQueryOrControlDs() {
        wizard.setDsWorkflowCode(null);

        assertTrue(service.page(17L, new PageParam()).getList().isEmpty());
        assertThrows(ServiceException.class, () -> service.stop(17L, 8));
        verifyNoInteractions(workflows, executor);
    }

    @Test
    void realtimeInstancesAreListedButStoppedOnlyThroughTheTaskSwitch() {
        wizard.setConfigJson("{\"executionMethod\":\"REALTIME\",\"taskType\":1}");
        when(workflows.queryWorkflowInstanceList(eq(123L), any())).thenReturn(JSONUtil.parseObj("""
                {"code":0,"data":{"total":2,"totalList":[
                  {"id":8,"projectCode":123,"workflowDefinitionCode":"9007199254740993","state":"RUNNING_EXECUTION"},
                  {"id":7,"projectCode":123,"workflowDefinitionCode":"9007199254740993","state":"FAILURE"}]}}
                """));

        var result = service.page(17L, new PageParam()).getList();

        assertEquals("RUNNING", result.get(0).status());
        assertFalse(result.get(0).canStop());
        assertEquals("FAILURE", result.get(1).status());
        var failure = assertThrows(ServiceException.class, () -> service.stop(17L, 8));
        assertTrue(failure.getMessage().contains("实时同步请在任务列表使用停止"));
        verify(workflows, never()).queryWorkflowInstanceById(any(), any());
        verifyNoInteractions(executor);
    }

    @ParameterizedTest
    @ValueSource(strings = {"READY_STOP", "STOP"})
    void alreadyRequestedOrStoppedDoesNotSendAnotherCommand(String state) {
        stubOwnedInstance(state);

        service.stop(17L, 8);
        verifyNoInteractions(executor);
    }

    @ParameterizedTest
    @ValueSource(strings = {"SUBMITTED_SUCCESS", "FAILURE", "SUCCESS"})
    void refusesStoppingStatesThatDsDoesNotAllow(String state) {
        stubOwnedInstance(state);

        assertThrows(ServiceException.class, () -> service.stop(17L, 8));
        verifyNoInteractions(executor);
    }

    @Test
    void reportsUncertainStopReceipt() {
        stubOwnedInstance("RUNNING_EXECUTION");
        when(executor.controlWorkflowInstance(123L, 8, "STOP"))
                .thenThrow(new DolphinSchedulerException("请求超时"));

        var failure = assertThrows(ServiceException.class, () -> service.stop(17L, 8));
        assertTrue(failure.getMessage().contains("刷新实例状态"));
    }

    @Test
    void failedTablesAreShownFirstAndTablesLeftOutAreCounted() {
        stubOwnedInstance("FAILURE");
        stubTasks(30, 28);
        when(logs.queryLogPage(anyInt(), anyInt(), eq(200))).thenAnswer(call -> {
            int cursor = call.getArgument(1);
            return cursor == 0 ? new TaskLogPage("log of table " + call.getArgument(0) + "\n", 1, 1, true, false)
                    : new TaskLogPage("", 0, cursor, false, false);
        });

        String message = service.log(17L, 8).message();

        assertTrue(message.contains("表28（失败）"), message);
        assertTrue(message.contains("log of table 28"), message);
        assertTrue(message.indexOf("表28") < message.indexOf("表1（成功）"), message);
        // 排不进展示额度的只会是成功的表，并说明还有多少没有展示。
        assertFalse(message.contains("表30"), message);
        assertTrue(message.matches("(?s).*另有 \\d+ 个节点未展示.*"), message);
    }

    @Test
    void oneLongLogDoesNotUseUpTheBudgetOfTheOtherTables() {
        stubOwnedInstance("SUCCESS");
        stubTasks(12, -1);
        // 每个节点的日志都很长，永远还有下一页。
        when(logs.queryLogPage(anyInt(), anyInt(), eq(200))).thenAnswer(call -> new TaskLogPage(
                "log of table " + call.getArgument(0) + "\n", 200, call.<Integer>getArgument(1) + 200, true, false));

        String message = service.log(17L, 8).message();

        for (int table = 1; table <= 12; table++) {
            assertTrue(message.contains("log of table " + table + "\n"), "表" + table);
        }
    }

    /** 实例下有 count 个表节点，编号从 1 开始；failed 指定哪一个失败，其余成功。 */
    private void stubTasks(int count, int failed) {
        var tasks = new StringBuilder();
        for (int id = 1; id <= count; id++) {
            tasks.append(id == 1 ? "" : ",").append("""
                    {"id":%d,"projectCode":123,"workflowInstanceId":8,"name":"表%d","state":"%s"}"""
                    .formatted(id, id, id == failed ? "FAILURE" : "SUCCESS"));
        }
        when(workflows.queryTaskListByWorkflowInstanceId(123L, 8)).thenReturn(JSONUtil.parseObj(
                "{\"code\":0,\"data\":{\"taskList\":[" + tasks + "]}}"));
    }

    private void stubOwnedInstance(String state) {
        when(workflows.queryWorkflowInstanceById(123L, 8)).thenReturn(JSONUtil.parseObj("""
                {"code":0,"data":{"id":8,"projectCode":123,"workflowDefinitionCode":"9007199254740993","state":"%s"}}
                """.formatted(state)));
    }
}
