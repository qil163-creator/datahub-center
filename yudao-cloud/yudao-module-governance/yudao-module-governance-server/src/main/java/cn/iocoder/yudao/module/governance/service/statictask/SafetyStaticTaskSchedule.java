package cn.iocoder.yudao.module.governance.service.statictask;

import cn.hutool.core.util.StrUtil;
import cn.iocoder.yudao.module.governance.dal.dataobject.statictask.SafetyStaticTaskDO;
import cn.iocoder.yudao.module.governance.dal.dataobject.statictask.SafetyStaticTaskLogDO;
import cn.iocoder.yudao.module.governance.dal.mysql.statictask.SafetyStaticTaskLogMapper;
import cn.iocoder.yudao.module.governance.dal.mysql.statictask.SafetyStaticTaskMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;

@Service
@RequiredArgsConstructor
class SafetyStaticTaskSchedule {

    private final SafetyStaticTaskMapper tasks;
    private final SafetyStaticTaskLogMapper logs;

    record Run(SafetyStaticTaskDO task, SafetyStaticTaskLogDO log) { }

    /** 同一事务内锁定计划，先记录唯一执行时点再允许写目标库。 */
    @Transactional(rollbackFor = Exception.class)
    public Run reserve(long id, LocalDateTime until) {
        var task = tasks.selectOneForUpdate(SafetyStaticTaskDO::getId, id);
        if (task == null || !SafetyStaticTaskDO.STATUS_ENABLE.equals(task.getStatus())
                || StrUtil.isBlank(task.getCronExpression())) {
            return null;
        }
        var slot = CronExpression.parse(task.getCronExpression()).next(task.getScheduleCursor());
        if (slot == null || slot.isAfter(until)) {
            return null;
        }
        logs.finishInterruptedSchedules(id);
        var log = SafetyStaticTaskLogDO.builder().taskId(id).scheduledFor(slot)
                .runType(SafetyStaticTaskLogDO.RUN_TYPE_SCHEDULE)
                .runStatus(SafetyStaticTaskLogDO.RUN_STATUS_RUNNING)
                .startTime(LocalDateTime.now()).dataCount(0L).maskedColumnCount(0).build();
        logs.insert(log);
        tasks.advanceSchedule(id, slot);
        return new Run(task, log);
    }
}
