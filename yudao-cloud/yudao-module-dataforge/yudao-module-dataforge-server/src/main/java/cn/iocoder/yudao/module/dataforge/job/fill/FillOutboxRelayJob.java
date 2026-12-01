package cn.iocoder.yudao.module.dataforge.job.fill;

import cn.hutool.core.util.StrUtil;
import cn.iocoder.yudao.framework.common.exception.ServiceException;
import cn.iocoder.yudao.framework.common.util.json.JsonUtils;
import cn.iocoder.yudao.module.bpm.enums.ErrorCodeConstants;
import cn.iocoder.yudao.module.dataforge.dal.dataobject.fill.FillEventOutboxDO;
import cn.iocoder.yudao.module.dataforge.dal.dataobject.fill.FillSubmissionDO;
import cn.iocoder.yudao.module.dataforge.dal.dataobject.fill.FillTaskDO;
import cn.iocoder.yudao.module.dataforge.dal.dataobject.fill.FillWorkItemDO;
import cn.iocoder.yudao.module.dataforge.dal.mysql.fill.FillEventOutboxMapper;
import cn.iocoder.yudao.module.dataforge.dal.mysql.fill.FillSubmissionMapper;
import cn.iocoder.yudao.module.dataforge.dal.mysql.fill.FillTaskMapper;
import cn.iocoder.yudao.module.dataforge.dal.mysql.fill.FillWorkItemMapper;
import cn.iocoder.yudao.module.dataforge.enums.fill.FillApprovalStatusEnum;
import cn.iocoder.yudao.module.dataforge.enums.fill.FillEventTypeEnum;
import cn.iocoder.yudao.module.dataforge.enums.fill.FillOutboxStatusEnum;
import cn.iocoder.yudao.module.dataforge.enums.fill.FillWorkItemStatusEnum;
import cn.iocoder.yudao.module.dataforge.service.fill.FillBpmAdapter;
import cn.iocoder.yudao.module.dataforge.service.fill.FillTaskService;
import com.xxl.job.core.context.XxlJobHelper;
import com.xxl.job.core.handler.annotation.XxlJob;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/**
 * 在线填报-可靠事件投递 Job
 *
 * 建议在 XXL-Job 控制台按每分钟执行配置。
 * 扫描待发送/到期重试的 Outbox 事件，CAS 抢占后按事件执行外部动作；
 * BPM 短暂不可用时提交快照不丢失，恢复后自动启动审批
 *
 * @author Li
 */
@Component
@Slf4j
public class FillOutboxRelayJob {

    private static final int SCAN_LIMIT = 100;

    private static final long RETRY_BASE_MINUTES = 2;

    private static final long RETRY_MAX_MINUTES = 120;

    /** 事件处于“发送中”超过该时长视为进程中断遗留，允许重新投递（启动审批可重放，已有流程实例会被复用） */
    private static final long STALE_SENDING_MINUTES = 10;

    @Resource
    private FillEventOutboxMapper outboxMapper;

    @Resource
    private cn.iocoder.yudao.module.dataforge.service.fill.FillNotifyService notifyService;

    @Resource
    private FillSubmissionMapper submissionMapper;

    @Resource
    private FillWorkItemMapper workItemMapper;

    @Resource
    private FillTaskMapper taskMapper;

    @Resource
    private FillBpmAdapter bpmAdapter;

    @Resource
    private FillTaskService fillTaskService;

    /**
     * 执行填报发件箱转发任务处理。
     */
    @XxlJob("fillOutboxRelayJob")

    public void execute() {
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime staleBefore = now.minusMinutes(STALE_SENDING_MINUTES);
        List<FillEventOutboxDO> events = outboxMapper.selectListToSend(now, staleBefore, SCAN_LIMIT);
        int success = 0;
        for (FillEventOutboxDO event : events) {
            // 投递抢占 CAS，多实例安全；超时的“发送中”事件按更新时间抢占接管
            boolean acquired = FillOutboxStatusEnum.SENDING.getStatus().equals(event.getStatus())
                    ? outboxMapper.takeOverStaleSending(event.getId(), staleBefore) > 0
                    : outboxMapper.compareAndSetSending(event.getId(), event.getStatus()) > 0;
            if (!acquired) {
                continue;
            }
            try {
                dispatch(event);
                markSuccess(event);
                success++;
            } catch (Exception ex) {
                log.error("[execute][Outbox 事件({}/{}) 投递失败]", event.getId(), event.getEventType(), ex);
                markFailed(event, ex);
            }
        }
        // 发送失败或中断遗留的填报通知在这里按次数与时间窗重试
        int notifyRetried = 0;
        try {
            notifyRetried = notifyService.retryFailed(now);
        } catch (Exception ex) {
            log.error("[execute][填报通知重试失败]", ex);
        }
        XxlJobHelper.handleSuccess(String.format("扫描到 %s 个待投递事件，成功 %s 个；重试通知成功 %s 条",
                events.size(), success, notifyRetried));
    }

    /**
     * 派发填报发件箱转发任务。
     *
     * @param event 事件
     */
    private void dispatch(FillEventOutboxDO event) {
        if (FillEventTypeEnum.FILL_BPM_START_REQUESTED.getType().equals(event.getEventType())) {
            startBpmProcess(event);
            return;
        }
        // 其他事件类型（通知等）当前无需外部投递，直接视为成功
        log.info("[dispatch][事件类型({}) 无需投递，跳过]", event.getEventType());
    }

    /**
     * 启动 BPM 审批：submission.processInstanceId 已存在则视为重放，只做状态对齐；
     * 为空时先按 businessKey 查询既有实例（"已创建但响应丢失"时复用，不创建第二个流程）
     */
    private void startBpmProcess(FillEventOutboxDO event) {
        Long submissionId = event.getBizId();
        FillSubmissionDO submission = submissionMapper.selectById(submissionId);
        if (submission == null) {
            log.warn("[startBpmProcess][提交({}) 不存在，跳过]", submissionId);
            return;
        }
        FillWorkItemDO workItem = workItemMapper.selectById(submission.getWorkItemId());
        if (StrUtil.isBlank(submission.getProcessInstanceId())) {
            FillTaskDO task = taskMapper.selectById(submission.getTaskId());
            String processInstanceId = bpmAdapter.findProcessInstanceIdByBusinessKey(
                    task.getProcessDefinitionKey(), submission.getId());
            if (StrUtil.isBlank(processInstanceId)) {
                var payload = JsonUtils.parseMap(event.getPayload());
                Map<String, List<Long>> selected = payload == null ? null : JsonUtils.convertObject(
                        payload.get("startUserSelectAssignees"), new TypeReference<Map<String, List<Long>>>() {});
                processInstanceId = startWithFrozenDefinition(submission, workItem, task, selected);
            } else {
                log.info("[startBpmProcess][提交({}) 已存在流程实例({})，复用不重建]", submissionId, processInstanceId);
            }
            FillSubmissionDO update = new FillSubmissionDO();
            update.setId(submission.getId());
            update.setProcessInstanceId(processInstanceId);
            update.setApprovalStatus(FillApprovalStatusEnum.APPROVING.getStatus());
            submissionMapper.updateById(update);
        } else if (FillApprovalStatusEnum.WAIT_START.getStatus().equals(submission.getApprovalStatus())) {
            FillSubmissionDO update = new FillSubmissionDO();
            update.setId(submission.getId());
            update.setApprovalStatus(FillApprovalStatusEnum.APPROVING.getStatus());
            submissionMapper.updateById(update);
        }
        workItemMapper.compareAndSetStatus(submission.getWorkItemId(),
                FillWorkItemStatusEnum.WAIT_BPM_START.getStatus(), FillWorkItemStatusEnum.APPROVING.getStatus());
    }

    /**
     * 按任务冻结的流程版本启动审批：尚未冻结时先冻结当前生效版本；冻结版本已被新部署挂起时
     * 不回退到当前版本，保留失败事件并提示管理员在任务上切换版本（切换后事件立即重新投递）。
     */
    private String startWithFrozenDefinition(FillSubmissionDO submission, FillWorkItemDO workItem, FillTaskDO task,
            Map<String, List<Long>> selected) {
        if (StrUtil.isNotBlank(task.getProcessDefinitionKey()) && StrUtil.isBlank(task.getProcessDefinitionId())) {
            task.setProcessDefinitionId(fillTaskService.freezeProcessDefinition(
                    task.getId(), task.getProcessDefinitionKey()));
        }
        try {
            return bpmAdapter.startProcess(submission, workItem, task, selected);
        } catch (ServiceException ex) {
            if (ErrorCodeConstants.PROCESS_DEFINITION_IS_SUSPENDED.getCode().equals(ex.getCode())
                    || ErrorCodeConstants.PROCESS_DEFINITION_NOT_EXISTS.getCode().equals(ex.getCode())) {
                throw new IllegalStateException(FillBpmAdapter.START_REJECTED_PREFIX + "任务冻结的审批流程版本(" + task.getProcessDefinitionId()
                        + ")已停用或不存在，请管理员在采集任务上执行“切换到当前流程版本”", ex);
            }
            if (ErrorCodeConstants.PROCESS_INSTANCE_START_USER_SELECT_ASSIGNEES_NOT_CONFIG.getCode().equals(ex.getCode())
                    || ErrorCodeConstants.PROCESS_INSTANCE_START_USER_SELECT_ASSIGNEES_NOT_EXISTS.getCode().equals(ex.getCode())) {
                throw new IllegalStateException(FillBpmAdapter.START_REJECTED_PREFIX + ex.getMessage(), ex);
            }
            throw ex;
        }
    }

    /**
     * 标记成功。
     *
     * @param event 事件
     */
    private void markSuccess(FillEventOutboxDO event) {
        FillEventOutboxDO update = new FillEventOutboxDO();
        update.setId(event.getId());
        update.setStatus(FillOutboxStatusEnum.SUCCESS.getStatus());
        update.setErrorMessage(null);
        outboxMapper.updateById(update);
    }

    /**
     * 标记失败。
     *
     * @param event 事件
     * @param ex 异常信息
     */
    private void markFailed(FillEventOutboxDO event, Exception ex) {
        int retryCount = (event.getRetryCount() == null ? 0 : event.getRetryCount()) + 1;
        long delayMinutes = Math.min(RETRY_BASE_MINUTES * (1L << Math.min(retryCount - 1, 10)), RETRY_MAX_MINUTES);
        FillEventOutboxDO update = new FillEventOutboxDO();
        update.setId(event.getId());
        update.setStatus(FillOutboxStatusEnum.FAILED.getStatus());
        update.setRetryCount(retryCount);
        update.setNextRetryTime(LocalDateTime.now().plusMinutes(delayMinutes));
        update.setErrorMessage(StrUtil.brief(ex.getMessage(), 2000));
        outboxMapper.updateById(update);
    }

}
