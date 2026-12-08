package cn.iocoder.yudao.module.dataforge.service.fullsync;

import cn.hutool.json.JSONObject;
import cn.iocoder.yudao.framework.dolphinscheduler.DolphinSchedulerClient;
import cn.iocoder.yudao.framework.dolphinscheduler.request.CreateScheduleRequest;
import cn.iocoder.yudao.framework.dolphinscheduler.request.TriggerWorkflowDefinitionRequest;
import cn.iocoder.yudao.module.dataforge.controller.admin.fullsync.vo.FullSyncWizardConfigVO;
import cn.iocoder.yudao.module.dataforge.dal.dataobject.fullsync.FullSyncWizardDO;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.*;

class FullSyncDsRuntimePolicyTest {
    @ParameterizedTest
    @CsvSource({"false,END", "true,CONTINUE"})
    void passesTheFrozenTableFailurePolicyToBothTriggersAndSchedules(boolean errorContinue, String expected) {
        var client = mock(DolphinSchedulerClient.class, RETURNS_DEEP_STUBS);
        var runtime = new FullSyncDsRuntime();
        ReflectionTestUtils.setField(runtime, "client", client);
        var row = new FullSyncWizardDO();
        row.setDsProjectCode(21L);
        row.setDsWorkflowCode(37L);
        var config = new FullSyncWizardConfigVO();
        config.setErrorContinue(errorContinue);
        config.setCron("0 0 3 * * ?");
        var scheduleApi = client.schedule();
        var executorApi = client.executor();
        when(scheduleApi.createSchedule(eq(21L), any())).thenReturn(new JSONObject("{\"code\":0,\"data\":{\"id\":18}}"));
        when(executorApi.triggerWorkflowDefinition(eq(21L), any())).thenReturn(new JSONObject("{\"code\":0,\"data\":[19]}"));

        assertEquals(18, runtime.createSchedule(row, config, 5L));
        assertEquals(19, runtime.trigger(row, config, 5L));
        var schedule = ArgumentCaptor.forClass(CreateScheduleRequest.class);
        var trigger = ArgumentCaptor.forClass(TriggerWorkflowDefinitionRequest.class);
        verify(scheduleApi).createSchedule(eq(21L), schedule.capture());
        verify(executorApi).triggerWorkflowDefinition(eq(21L), trigger.capture());
        assertEquals(expected, schedule.getValue().getFailureStrategy());
        assertEquals(expected, trigger.getValue().getFailureStrategy());
    }
}
