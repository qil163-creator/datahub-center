package cn.iocoder.yudao.module.governance.job.statictask;

import cn.iocoder.yudao.module.governance.dal.dataobject.statictask.SafetyStaticTaskDO;
import cn.iocoder.yudao.module.governance.dal.mysql.statictask.SafetyStaticTaskMapper;
import cn.iocoder.yudao.module.governance.service.statictask.SafetyStaticTaskService;
import com.xxl.job.core.context.XxlJobHelper;
import com.xxl.job.core.handler.annotation.XxlJob;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 静态脱敏任务定时调度 Job
 *
 * 建议在 XXL-Job 控制台按每分钟执行配置：
 * 扫描上线且配置了 cron 的任务，到期触发执行；执行器内部有防同任务并发保护。
 *
 * @author Li
 */
@Component
@Slf4j
public class SafetyStaticTaskJob {

    @Resource
    private SafetyStaticTaskMapper taskMapper;

    @Resource
    private SafetyStaticTaskService taskService;

    /**
     * 执行静态脱敏任务处理流程，并维护相应运行结果。
     */
    @XxlJob("governanceSafetyStaticTaskJob")
    public void execute() {
        LocalDateTime now = LocalDateTime.now();
        List<SafetyStaticTaskDO> tasks = taskMapper.selectTimerOnlineList();
        int succeeded = 0;
        int failed = 0;
        int busy = 0;
        for (SafetyStaticTaskDO task : tasks) {
            try {
                // 每轮最多追赶八个时点，其余进度留给后续扫描。
                for (int i = 0; i < 8; i++) {
                    var result = taskService.executeTaskBySchedule(task.getId(), now);
                    if (result == SafetyStaticTaskService.ScheduleResult.SUCCESS) {
                        succeeded++;
                        continue;
                    }
                    if (result == SafetyStaticTaskService.ScheduleResult.BUSY) {
                        busy++;
                    } else if (result == SafetyStaticTaskService.ScheduleResult.FAILED) {
                        failed++;
                    }
                    break;
                }
            } catch (Exception ex) {
                failed++;
                log.warn("[execute][静态脱敏任务({}) 调度异常]", task.getId(), ex);
            }
        }
        String summary = String.format("扫描 %d 个任务，执行成功 %d 次，失败 %d 次，忙碌 %d 次", tasks.size(), succeeded, failed, busy);
        if (failed == 0) {
            XxlJobHelper.handleSuccess(summary);
        } else {
            XxlJobHelper.handleFail(summary);
        }
    }
}
