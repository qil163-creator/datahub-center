package cn.iocoder.yudao.module.governance.service.metadata;
import cn.iocoder.yudao.framework.tenant.core.context.TenantContextHolder;
import cn.iocoder.yudao.module.governance.dal.dataobject.metadata.MetaCollectTaskDO;
import cn.iocoder.yudao.module.governance.dal.mysql.metadata.MetaCollectTaskMapper;
import cn.iocoder.yudao.module.governance.job.metadata.MetaCollectTaskJob;
import cn.iocoder.yudao.module.governance.service.metadata.core.MetaCollectExecutor;
import cn.iocoder.yudao.module.governance.service.metadata.core.MetaChangeAlertDelivery;
import com.xxl.job.core.context.XxlJobContext;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.*;
import org.mockito.junit.jupiter.MockitoExtension;
import java.util.List;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class MetaCollectTenantRecoveryTest {
    @Mock MetaCollectTaskMapper taskMapper;
    @Mock MetaCollectExecutor collectExecutor;
    @Mock MetaChangeAlertDelivery changeAlerts;
    @InjectMocks MetaCollectTaskJob job;
    @AfterEach void clear() { TenantContextHolder.clear(); XxlJobContext.setXxlJobContext(null); }
    @Test void globalScanWithoutTenantContextContinuesAfterOneFailure() {
        TenantContextHolder.clear();
        MetaCollectTaskDO first=due(1L);
        MetaCollectTaskDO second=due(2L);
        var result = jobContext();
        when(taskMapper.selectDueList(any())).thenReturn(List.of(first,second));
        when(collectExecutor.submitScheduled(eq(1L),any(),any())).thenAnswer(i -> {
            assertThat(TenantContextHolder.getTenantId()).isNull();
            throw new IllegalStateException("queue full");
        });
        when(collectExecutor.submitScheduled(eq(2L),any(),any())).thenAnswer(i -> {
            assertThat(TenantContextHolder.getTenantId()).isNull();
            assertThat(TenantContextHolder.isIgnore()).isFalse();return MetaCollectExecutor.ScheduledSubmission.ENQUEUED;
        });
        job.execute();
        verify(collectExecutor).submitScheduled(eq(2L),any(),any());
        verify(collectExecutor).recoverAndDispatch();
        verify(collectExecutor).dispatchQueued();
        verify(changeAlerts).deliverDue();
        assertThat(result.getHandleCode()).isEqualTo(XxlJobContext.HANDLE_CODE_FAIL);
        assertThat(result.getHandleMsg()).contains("已入队 1 个", "提交失败 1 个", "失败任务 [1]");
        assertThat(TenantContextHolder.isIgnore()).isFalse();
        assertThat(TenantContextHolder.getTenantId()).isNull();
    }

    @Test void policyDiscardAndConcurrentScheduleChangeAreSuccessfulSkips() {
        when(taskMapper.selectDueList(any())).thenReturn(List.of(due(1L), due(2L)));
        when(collectExecutor.submitScheduled(eq(1L), any(), any())).thenReturn(MetaCollectExecutor.ScheduledSubmission.DISCARDED);
        when(collectExecutor.submitScheduled(eq(2L), any(), any())).thenReturn(MetaCollectExecutor.ScheduledSubmission.SCHEDULE_CHANGED);
        var result = jobContext();
        job.execute();
        assertThat(result.getHandleCode()).isEqualTo(XxlJobContext.HANDLE_CODE_SUCCESS);
        assertThat(result.getHandleMsg()).contains("已入队 0 个", "策略丢弃 1 个", "调度已变化 1 个", "提交失败 0 个");
    }

    @Test void allSubmissionsFailedIncludesInvalidCronAndDoesNotReportSuccess() {
        var invalid = due(1L);
        invalid.setCron("invalid");
        when(taskMapper.selectDueList(any())).thenReturn(List.of(invalid, due(2L)));
        when(collectExecutor.submitScheduled(eq(2L), any(), any())).thenThrow(new IllegalStateException());
        var result = jobContext();
        job.execute();
        assertThat(result.getHandleCode()).isEqualTo(XxlJobContext.HANDLE_CODE_FAIL);
        assertThat(result.getHandleMsg()).contains("已入队 0 个", "提交失败 2 个", "失败任务 [1, 2]");
    }

    private MetaCollectTaskDO due(long id) {
        return MetaCollectTaskDO.builder().id(id).cron("0 * * * * *").nextRunTime(java.time.LocalDateTime.now()).build();
    }

    private XxlJobContext jobContext() {
        var context = new XxlJobContext(1L, "", "", 0, 1);
        XxlJobContext.setXxlJobContext(context);
        return context;
    }
}
