package cn.iocoder.yudao.module.dataforge.service.runalert;

import cn.hutool.json.JSONUtil;
import cn.iocoder.yudao.framework.common.pojo.PageParam;
import cn.iocoder.yudao.module.dataforge.dal.dataobject.runalert.RunAlertCandidate;
import cn.iocoder.yudao.module.dataforge.dal.dataobject.runalert.RunAlertDO;
import cn.iocoder.yudao.module.dataforge.dal.mysql.fullsync.FullSyncWizardMapper;
import cn.iocoder.yudao.module.dataforge.dal.mysql.runalert.RunAlertMapper;
import cn.iocoder.yudao.module.dataforge.service.operations.FullSyncInstanceService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;

@Slf4j
@Service
@RequiredArgsConstructor
class RunAlertFullSyncProbe {

    private static final int INSTANCE_PAGE_SIZE = 20;

    private final RunAlertMapper alerts;
    private final FullSyncWizardMapper wizards;
    private final FullSyncInstanceService instances;

    List<RunAlertCandidate> poll(LocalDateTime now, RunAlertProperties properties, long deadline) {
        List<RunAlertCandidate> result = new ArrayList<>();
        for (Long wizardId : alerts.selectFullSyncProbes(properties.getFullSyncProbeLimit())) {
            if (System.nanoTime() >= deadline) {
                break;
            }
            try {
                var wizard = wizards.selectById(wizardId);
                if (wizard == null) {
                    continue;
                }
                var config = JSONUtil.parseObj(wizard.getConfigJson());
                var query = new PageParam();
                query.setPageSize(INSTANCE_PAGE_SIZE);
                for (var instance : instances.page(wizardId, query).getList()) {
                    var event = fromInstance(wizardId, instance, now, properties);
                    if (event == null || alerts.fullSyncObserved(wizardId, event.getEventType(), event.getEventKey())) {
                        continue;
                    }
                    event.setTaskName(config.getStr("taskName"));
                    event.setOwnerId(config.getLong("responsibleUserId"));
                    event.setCreatorId(userId(wizard.getCreator()));
                    result.add(event);
                }
            } catch (RuntimeException failure) {
                // 无法核对调度器时继续检查其他任务，不能推断远端实例状态。
                log.warn("整库同步告警观测未完成，任务={}，异常={}", wizardId, failure.getClass().getSimpleName());
            } finally {
                alerts.markFullSyncProbed(wizardId);
            }
        }
        return result;
    }

    static RunAlertCandidate fromInstance(Long wizardId, FullSyncInstanceService.Instance instance,
            LocalDateTime now, RunAlertProperties properties) {
        if (instance.id() == null || instance.id() <= 0) {
            return null;
        }
        boolean failed = "FAILURE".equals(instance.status());
        boolean queued = "WAITING".equals(instance.status());
        if (!failed && !queued) {
            return null;
        }
        LocalDateTime observed = localTime(failed ? instance.endTime() : instance.queuedTime());
        if (observed == null || observed.isBefore(now.minusHours(properties.getLookbackHours()))
                || observed.isAfter(now.minusMinutes(failed ? 0 : properties.getQueueGraceMinutes()))) {
            return null;
        }
        var event = new RunAlertCandidate();
        event.setSourceKind("FULL_SYNC");
        event.setRunId(wizardId);
        event.setTaskId(wizardId);
        event.setEventType(failed ? RunAlertDO.EVENT_FAILURE : RunAlertDO.EVENT_QUEUED);
        event.setEventKey("DS:" + instance.id());
        event.setDsInstanceId(instance.id());
        event.setRunName(instance.name());
        event.setOccurredTime(observed);
        if (instance.workflowVersion() != null) {
            event.setVersionId(instance.workflowVersion().longValue());
        }
        return event;
    }

    private static LocalDateTime localTime(String value) {
        try {
            return value == null ? null : OffsetDateTime.parse(value).atZoneSameInstant(ZoneId.systemDefault())
                    .toLocalDateTime();
        } catch (DateTimeParseException failure) {
            return null;
        }
    }

    private static Long userId(String value) {
        return value != null && value.matches("[1-9][0-9]{0,17}") ? Long.valueOf(value) : null;
    }
}
