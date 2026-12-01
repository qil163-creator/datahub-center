package cn.iocoder.yudao.module.dataforge.job.fill;

import cn.iocoder.yudao.module.dataforge.dal.dataobject.fill.FillSubmissionDO;
import cn.iocoder.yudao.module.dataforge.dal.dataobject.fill.FillWorkItemDO;
import cn.iocoder.yudao.module.dataforge.dal.mysql.fill.FillSubmissionMapper;
import cn.iocoder.yudao.module.dataforge.dal.mysql.fill.FillWorkItemMapper;
import cn.iocoder.yudao.module.dataforge.service.fill.FillBpmEventService;
import com.xxl.job.core.context.XxlJobHelper;
import com.xxl.job.core.handler.annotation.XxlJob;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 在线填报-BPM 状态对账 Job
 *
 * 建议在 XXL-Job 控制台按每 30 分钟执行配置。
 * 扫描长时间停留在"审批中"的提交，主动查询 BPM 实例实际状态；发现流程已结束而
 * 本地未收到回调（HTTP 回调丢失）时，构造状态事件走原有 Inbox 幂等链路补偿处理，
 * 与正常回调重复到达时由 Inbox 事件号去重，不会重复建合并批次
 *
 * @author Li
 */
@Component
@Slf4j
public class FillBpmReconcileJob {

    private static final int SCAN_LIMIT = 100;

    /** 提交后至少经过该时长才参与对账（给正常回调留足时间） */
    private static final int MIN_APPROVING_HOURS = 2;

    @Resource
    private FillSubmissionMapper submissionMapper;

    @Resource
    private FillWorkItemMapper workItemMapper;

    @Resource
    private FillBpmEventService bpmEventService;

    /**
     * 执行填报BPM对账任务处理。
     */
    @XxlJob("fillBpmReconcileJob")

    public void execute() {
        List<FillSubmissionDO> submissions = submissionMapper.selectApprovingBefore(
                LocalDateTime.now().minusHours(MIN_APPROVING_HOURS), SCAN_LIMIT);
        int compensated = 0;
        for (FillSubmissionDO submission : submissions) {
            try {
                FillWorkItemDO item = workItemMapper.selectById(submission.getWorkItemId());
                if (item == null) {
                    continue;
                }
                if (bpmEventService.syncStatus(submission.getId(), submission.getProcessInstanceId())) {
                    compensated++;
                }
            } catch (Exception ex) {
                log.error("[execute][提交({}) BPM 状态对账失败]", submission.getId(), ex);
            }
        }
        XxlJobHelper.handleSuccess(String.format("扫描到 %s 个审批中提交，补偿 %s 个", submissions.size(), compensated));
    }

}
