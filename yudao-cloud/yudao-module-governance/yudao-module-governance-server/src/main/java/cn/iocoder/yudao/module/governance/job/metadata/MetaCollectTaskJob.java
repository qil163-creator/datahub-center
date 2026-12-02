package cn.iocoder.yudao.module.governance.job.metadata;

import cn.iocoder.yudao.module.governance.dal.dataobject.metadata.MetaCollectTaskDO;
import cn.iocoder.yudao.module.governance.dal.mysql.metadata.MetaCollectTaskMapper;
import cn.iocoder.yudao.module.governance.service.metadata.core.MetaCollectExecutor;
import cn.iocoder.yudao.module.governance.service.metadata.core.MetaChangeAlertDelivery;
import com.xxl.job.core.context.XxlJobHelper;
import com.xxl.job.core.handler.annotation.XxlJob;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * 元数据采集定时调度 Job
 *
 * 建议在 XXL-Job 控制台按每分钟执行配置：扫描已上线且调度开启的采集任务，
 * 在同一事务内核对并推进计划时间、记录排队或丢弃的实例。扫描完成后统一派发并回报各类结果。
 *
 * @author Li
 */
@Component
@Slf4j
public class MetaCollectTaskJob {

    @Resource
    private MetaCollectTaskMapper taskMapper;

    @Resource
    private MetaCollectExecutor collectExecutor;

    @Resource
    private MetaChangeAlertDelivery changeAlerts;

    /**
     * 执行元数据采集任务处理流程，并维护相应运行结果。
     */
    @XxlJob("metaCollectTaskJob")
    public void execute() {
        LocalDateTime now = LocalDateTime.now();
        List<String> failures = new ArrayList<>();
        try {
            collectExecutor.recoverAndDispatch();
        } catch (RuntimeException ex) {
            failures.add("租约恢复或派发");
            log.warn("[execute][恢复采集队列失败，继续扫描，异常类型={}]", ex.getClass().getSimpleName());
        }
        List<MetaCollectTaskDO> dueList = taskMapper.selectDueList(now);
        int queued = 0, discarded = 0, changed = 0;
        List<Long> failedTasks = new ArrayList<>();
        for (MetaCollectTaskDO task : dueList) {
            try {
                LocalDateTime next = CronExpression.parse(task.getCron()).next(now);
                if (next == null) {
                    throw new IllegalArgumentException("表达式没有下一次触发时间");
                }
                switch (collectExecutor.submitScheduled(task.getId(), task.getNextRunTime(), next)) {
                    case ENQUEUED -> queued++;
                    case DISCARDED -> discarded++;
                    case SCHEDULE_CHANGED -> changed++;
                }
            } catch (RuntimeException ex) {
                failedTasks.add(task.getId());
                log.warn("[execute][采集任务({}) 提交失败，异常类型={}]", task.getId(), ex.getClass().getSimpleName());
            }
        }
        if (queued > 0) {
            try {
                collectExecutor.dispatchQueued();
            } catch (RuntimeException ex) {
                failures.add("已入队请求派发");
                log.warn("[execute][派发采集队列失败，异常类型={}]", ex.getClass().getSimpleName());
            }
        }
        String summary = String.format("扫描到期 %d 个，已入队 %d 个，策略丢弃 %d 个，调度已变化 %d 个，提交失败 %d 个",
                dueList.size(), queued, discarded, changed, failedTasks.size());
        try {
            summary += String.format("，结构变更站内信已投递 %d 条", changeAlerts.deliverDue());
        } catch (RuntimeException ex) {
            failures.add("结构变更通知投递");
            log.warn("结构变更通知投递失败，异常类型={}", ex.getClass().getSimpleName());
        }
        if (!failedTasks.isEmpty()) {
            failures.add("失败任务 " + failedTasks);
        }
        if (failures.isEmpty()) {
            XxlJobHelper.handleSuccess(summary);
        } else {
            XxlJobHelper.handleFail(summary + "。" + String.join("，", failures));
        }
    }

}
