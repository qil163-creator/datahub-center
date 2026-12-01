package cn.iocoder.yudao.module.dataforge.service.fill;

import cn.iocoder.yudao.module.bpm.api.task.dto.BpmStartSelectNodeRespDTO;
import cn.hutool.core.collection.CollUtil;
import cn.hutool.core.util.IdUtil;
import cn.hutool.core.util.StrUtil;
import cn.hutool.crypto.digest.DigestUtil;
import cn.iocoder.yudao.framework.common.util.json.JsonUtils;
import cn.iocoder.yudao.framework.security.core.util.SecurityFrameworkUtils;
import cn.iocoder.yudao.module.dataforge.controller.admin.fill.vo.FillDraftSnapshotRespVO;
import cn.iocoder.yudao.module.dataforge.controller.admin.fill.vo.FillOperationApplyReqVO;
import cn.iocoder.yudao.module.dataforge.controller.admin.fill.vo.FillSubmissionPreviewRespVO;
import cn.iocoder.yudao.module.dataforge.controller.admin.fill.vo.FillSubmissionRespVO;
import cn.iocoder.yudao.module.dataforge.controller.admin.fill.vo.FillSubmitReqVO;
import cn.iocoder.yudao.module.dataforge.controller.admin.fill.vo.FillSubmitRespVO;
import cn.iocoder.yudao.module.dataforge.dal.dataobject.fill.*;
import cn.iocoder.yudao.module.dataforge.dal.mysql.fill.*;
import cn.iocoder.yudao.module.dataforge.enums.fill.*;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.validation.annotation.Validated;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static cn.iocoder.yudao.framework.common.exception.util.ServiceExceptionUtil.exception;
import static cn.iocoder.yudao.framework.common.util.collection.CollectionUtils.convertList;
import static cn.iocoder.yudao.module.dataforge.enums.ErrorCodeConstants.*;

/**
 * 在线填报-提交服务实现类
 *
 * 冻结语义：compareAndSetStatusWithVersion 同时匹配状态与 serverVersion——
 * 任何在冻结前读取、冻结后才提交的旧编辑事务都会 CAS 失败，不可能写入快照之后的草稿
 *
 * @author Li
 */
@Slf4j
@Service
@Validated
public class FillSubmissionServiceImpl implements FillSubmissionService {

    private static final int MAX_ISSUES = 500;

    public static final String WS_STATUS_CHANGED = "fill-work-item-status-changed";

    /** 协同房间消息：下级实例状态变化（上级工作台刷新“下级单位”） */
    public static final String WS_CHILDREN_CHANGED = "fill-children-changed";

    @Resource
    private FillWorkItemMapper workItemMapper;

    @Resource
    private FillDraftRowMapper draftRowMapper;

    @Resource
    private FillDraftService draftService;

    @Resource
    private FillSubmissionMapper submissionMapper;

    @Resource
    private FillSubmissionRowMapper submissionRowMapper;

    @Resource
    private FillValidationIssueMapper validationIssueMapper;

    @Resource
    private FillTaskMapper taskMapper;

    @Resource
    private FillAssigneeMapper assigneeMapper;

    @Resource
    private FillEventOutboxMapper outboxMapper;

    @Resource
    private FillWorkItemService workItemService;

    @Resource
    private FillTableVersionService tableVersionService;

    @Resource
    private FillNotifyService notifyService;

    @Resource
    private FillCollabService collabService;

    @Resource
    private FillBpmAdapter bpmAdapter;

    @Resource
    private FillCorrectionService correctionService;

    @Resource
    private FillPreviousPeriodService previousPeriodService;

    @Resource
    private FillControlService controlService;

    @Resource
    private FillHierarchyService hierarchyService;

    @Override
    public List<BpmStartSelectNodeRespDTO> getApprovalNodes(Long workItemId, boolean emptyReport) {
        Long userId = SecurityFrameworkUtils.getLoginUserId();
        FillWorkItemDO item = workItemService.getWorkItemValidated(workItemId);
        workItemService.checkEditPermission(item, userId);
        if (item.getParentWorkItemId() != null) {
            return List.of();
        }
        int rowCount = emptyReport ? 0 : Objects.requireNonNullElse(item.getDraftRowCount(), 0);
        return bpmAdapter.getStartSelectNodes(item, taskMapper.selectById(item.getTaskId()), userId, rowCount);
    }

    /**
     * 提交：状态与 serverVersion 的工作项 CAS 冻结草稿（旧编辑事务此后必然 CAS 失败），
     *  服务端重读草稿执行强校验；通过则生成不可变快照并经 Outbox 可靠启动 BPM，
     *  失败则返回结构化问题清单并回到填报中/整改中
     *
     * @param workItemId 工作项编号
     * @param reqVO 请求参数
     * @return 填报提交响应数据
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public FillSubmitRespVO submit(Long workItemId, FillSubmitReqVO reqVO) {
        Long userId = SecurityFrameworkUtils.getLoginUserId();
        FillWorkItemDO item = workItemService.getWorkItemValidated(workItemId);
        workItemService.checkEditPermission(item, userId);
        Integer fromStatus = item.getStatus();
        // 有下级时：下级须全部审核通过，且已按最新数据汇总
        hierarchyService.checkReadyToSubmit(item);
        FillTaskDO task = taskMapper.selectById(item.getTaskId());
        Map<String, List<Long>> selected = reqVO.getStartUserSelectAssignees() == null
                ? Map.of() : reqVO.getStartUserSelectAssignees();
        if (item.getParentWorkItemId() == null) {
            int count = FillSubmissionTypeEnum.EMPTY.getType().equals(reqVO.getSubmissionType())
                    ? 0 : Objects.requireNonNullElse(item.getDraftRowCount(), 0);
            if (task == null) {
                throw exception(FILL_TASK_NOT_EXISTS);
            }
            boolean needsFreeze = StrUtil.isBlank(task.getProcessDefinitionId());
            if (needsFreeze) {
                task.setProcessDefinitionId(bpmAdapter.requireActiveDefinition(task.getProcessDefinitionKey()));
            }
            bpmAdapter.validateSelection(bpmAdapter.getStartSelectNodes(item, task, userId, count), selected);
            if (needsFreeze && taskMapper.freezeProcessDefinitionIfAbsent(task.getId(), task.getProcessDefinitionId()) == 0
                    && !Objects.equals(task.getProcessDefinitionId(), taskMapper.selectById(task.getId()).getProcessDefinitionId())) {
                throw exception(FILL_OPERATION_INVALID, "审批流程版本已变化，请重新选择审批人");
            }
        }
        // 人员、部门字段的可选范围来自 system 服务：在冻结（持有行锁）之前预取
        FillTableVersionDO version = tableVersionService.getTableVersion(item.getTableVersionId());
        Map<String, java.util.Set<String>> personScopes =
                controlService.preloadPersonScopes(item, parseFields(version.getFieldSchema()));

        long expectedVersion = reqVO.getExpectedVersion();
        boolean clearDraft = Boolean.TRUE.equals(reqVO.getClearDraftRows());
        if (clearDraft) {
            if (!FillSubmissionTypeEnum.EMPTY.getType().equals(reqVO.getSubmissionType())
                    || correctionService.hasActiveCorrection(workItemId)) {
                throw exception(FILL_OPERATION_INVALID, "仅零上报时允许清空草稿，更正提交请保留数据行");
            }
            // 删除操作、版本推进、冻结和提交快照共用事务；下游任一步失败都保留原草稿。
            List<FillDraftRowDO> draftRows = draftRowMapper.selectListByWorkItemId(workItemId);
            if (!draftRows.isEmpty()) {
                expectedVersion = clearRowsForEmptyReport(workItemId, expectedVersion, draftRows);
                fromStatus = workItemMapper.selectById(workItemId).getStatus();
            }
        }

        // 1. 冻结 CAS：状态 + serverVersion 同时匹配，并发提交只有一个成功
        int frozen = workItemMapper.compareAndSetStatusWithVersion(workItemId, fromStatus,
                FillWorkItemStatusEnum.SUBMIT_VALIDATING.getStatus(), expectedVersion);
        if (frozen == 0) {
            FillWorkItemDO latest = workItemMapper.selectById(workItemId);
            if (latest != null && !FillWorkItemStatusEnum.EDITABLE_STATUSES.contains(latest.getStatus())) {
                throw exception(FILL_WORK_ITEM_SUBMITTED_BY_OTHER, "其他填报人");
            }
            throw exception(FILL_WORK_ITEM_VERSION_CONFLICT);
        }

        // 2. 重读服务器草稿并执行强校验（前端"校验通过"永远不作数）
        List<FillDraftRowDO> rows = draftRowMapper.selectListByWorkItemId(workItemId);
        // 公式字段以服务端重算结果为准，重算后的值进入校验与不可变快照
        applyFormulas(version, rows);
        // 存在进行中的数据更正时，本次提交强制为"更正"类型（含更正提交被驳回、撤回后的再次提交）
        boolean correcting = correctionService.hasActiveCorrection(workItemId);
        int submissionType = correcting ? FillSubmissionTypeEnum.CORRECTION.getType()
                : (reqVO.getSubmissionType() != null
                ? reqVO.getSubmissionType() : FillSubmissionTypeEnum.NORMAL.getType());
        List<FillSubmitRespVO.Issue> issues = validate(version, rows, submissionType,
                () -> previousPeriodService.findApprovedRows(item));
        if (!FillSubmissionTypeEnum.EMPTY.getType().equals(submissionType)) {
            validateControls(item, version, rows, issues, personScopes);
        }

        validationIssueMapper.deleteDraftIssuesByWorkItemId(workItemId);
        boolean hasError = issues.stream()
                .anyMatch(issue -> FillValidationSeverityEnum.ERROR.getSeverity().equals(issue.getSeverity()));
        // 错误和警告都落问题清单：警告不阻断提交，但留给审批人参考
        issues.forEach(issue -> validationIssueMapper.insert(FillValidationIssueDO.builder()
                .workItemId(workItemId)
                .ruleCode(issue.getRuleCode())
                .severity(issue.getSeverity())
                .rowId(issue.getRowId())
                .fieldCode(issue.getFieldCode())
                .displayRowNo(issue.getDisplayRowNo())
                .message(issue.getMessage())
                .build()));
        FillSubmitRespVO respVO = new FillSubmitRespVO();
        respVO.setServerVersion(expectedVersion + 1);
        respVO.setIssues(issues);
        if (hasError) {
            if (clearDraft) {
                // 结构化校验失败通常会提交问题清单；已请求清空时必须整体回滚。
                throw exception(FILL_SUBMISSION_VALIDATE_FAILED, issues.size());
            }
            // 3a. 校验失败：回到原状态（首提回填报中，整改提回整改中）
            workItemMapper.compareAndSetStatus(workItemId,
                    FillWorkItemStatusEnum.SUBMIT_VALIDATING.getStatus(), fromStatus);
            respVO.setSuccess(false);
            return respVO;
        }

        // 3b. 校验通过：生成不可变快照
        int attemptNo = item.getAttemptCount() == null ? 1 : item.getAttemptCount() + 1;
        FillSubmissionDO submission = FillSubmissionDO.builder()
                .workItemId(workItemId)
                .taskId(item.getTaskId())
                .attemptNo(attemptNo)
                .submissionType(submissionType)
                .tableVersionId(item.getTableVersionId())
                .rowCount(rows.size())
                .snapshotHash(computeSnapshotHash(rows))
                .emptyReason(FillSubmissionTypeEnum.EMPTY.getType().equals(submissionType)
                        ? reqVO.getEmptyReason() : null)
                .serverVersionAtSubmit(respVO.getServerVersion())
                .submitterUserId(userId)
                .submitTime(LocalDateTime.now())
                .approvalStatus(item.getParentWorkItemId() != null
                        ? FillApprovalStatusEnum.APPROVING.getStatus() : FillApprovalStatusEnum.WAIT_START.getStatus())
                .reviewMode(item.getParentWorkItemId() != null
                        ? FillSubmissionDO.REVIEW_PARENT : FillSubmissionDO.REVIEW_BPM)
                .build();
        submissionMapper.insert(submission);
        // 快照引用的附件绑定到本次提交：绑定后不再过期清理（汇总行的附件已绑定在下级提交上）
        controlService.bindAttachments(parseFields(version.getFieldSchema()),
                convertList(rows.stream().filter(row -> row.getSourceKind() == null).toList(),
                        row -> parseRowData(row.getData())), submission.getId());
        rows.forEach(row -> submissionRowMapper.insert(FillSubmissionRowDO.builder()
                .submissionId(submission.getId())
                .rowId(row.getRowId())
                .rowOrder(row.getRowOrder())
                .data(row.getData())
                .createUserId(row.getCreateUserId())
                .lastModifyUserId(row.getLastModifyUserId())
                .sourceKind(row.getSourceKind())
                .sourceOrgId(row.getSourceOrgId())
                .sourceWorkItemId(row.getSourceWorkItemId())
                .sourceSubmissionId(row.getSourceSubmissionId())
                .sourceRowId(row.getSourceRowId())
                .build()));

        // 4'. 下级实例：报给上级单位审核，不启动审批流程
        boolean toParent = item.getParentWorkItemId() != null;
        if (toParent) {
            workItemMapper.compareAndSetStatus(workItemId,
                    FillWorkItemStatusEnum.SUBMIT_VALIDATING.getStatus(), FillWorkItemStatusEnum.APPROVING.getStatus());
            FillWorkItemDO update = new FillWorkItemDO();
            update.setId(workItemId);
            update.setCurrentSubmissionId(submission.getId());
            update.setAttemptCount(attemptNo);
            update.setSubmissionType(submissionType);
            workItemMapper.updateById(update);
            List<Long> parentAssignees = convertList(assigneeMapper.selectValidListByWorkItemId(
                    item.getParentWorkItemId()), FillAssigneeDO::getUserId);
            notifyService.sendToUsers(FillNotifyTypeEnum.CHILD_SUBMITTED, task, item, parentAssignees, null);
            List<Long> otherAssignees = convertList(assigneeMapper.selectValidListByWorkItemId(workItemId),
                    FillAssigneeDO::getUserId).stream().filter(id -> !Objects.equals(id, userId)).toList();
            notifyService.sendToUsers(FillNotifyTypeEnum.SUBMITTED_BY_OTHER, task, item, otherAssignees, null);
            registerStatusBroadcast(workItemId, FillWorkItemStatusEnum.APPROVING.getStatus());
            hierarchyService.notifyChildrenChanged(item.getParentWorkItemId());
            respVO.setSuccess(true);
            respVO.setSubmissionId(submission.getId());
            respVO.setAttemptNo(attemptNo);
            respVO.setRowCount(rows.size());
            return respVO;
        }

        // 4. 实例进入"待启动审批"，其余在线人员立即只读
        workItemMapper.compareAndSetStatus(workItemId,
                FillWorkItemStatusEnum.SUBMIT_VALIDATING.getStatus(),
                FillWorkItemStatusEnum.WAIT_BPM_START.getStatus());
        FillWorkItemDO update = new FillWorkItemDO();
        update.setId(workItemId);
        update.setCurrentSubmissionId(submission.getId());
        update.setAttemptCount(attemptNo);
        update.setSubmissionType(submissionType);
        workItemMapper.updateById(update);

        // 4b. 更正流程：绑定新快照并转审批中
        if (correcting) {
            correctionService.bindSubmissionIfCorrecting(workItemId, submission.getId());
        }

        // 5. 可靠事件：Outbox 启动 BPM（BPM 短暂不可用不丢提交，Job 自动重试）
        insertOutbox(FillEventTypeEnum.FILL_BPM_START_REQUESTED, "SUBMISSION", submission.getId(),
                Map.of("submissionId", submission.getId(), "workItemId", workItemId, "startUserSelectAssignees", selected));

        // 6. 通知其他填报人 + 房间广播状态变化
        List<Long> otherAssignees = convertList(assigneeMapper.selectValidListByWorkItemId(workItemId),
                FillAssigneeDO::getUserId).stream().filter(id -> !Objects.equals(id, userId)).toList();
        notifyService.sendToUsers(FillNotifyTypeEnum.SUBMITTED_BY_OTHER, task, item, otherAssignees, null);
        registerStatusBroadcast(workItemId, FillWorkItemStatusEnum.WAIT_BPM_START.getStatus());

        respVO.setSuccess(true);
        respVO.setSubmissionId(submission.getId());
        respVO.setAttemptNo(attemptNo);
        respVO.setRowCount(rows.size());
        return respVO;
    }

    private long clearRowsForEmptyReport(Long workItemId, long expectedVersion, List<FillDraftRowDO> rows) {
        FillOperationApplyReqVO request = new FillOperationApplyReqVO();
        request.setClientSessionId("empty-report");
        request.setExpectedVersion(expectedVersion);
        request.setOperations(convertList(rows, row -> {
            FillOperationApplyReqVO.OperationItem op = new FillOperationApplyReqVO.OperationItem();
            op.setClientOpId("empty-" + IdUtil.fastSimpleUUID());
            op.setOpType(FillOperationTypeEnum.REMOVE_ROW.getType());
            op.setRowId(row.getRowId());
            return op;
        }));
        return draftService.applyOperations(workItemId, request).getServerVersion();
    }

    /**
     * 撤回审批中的提交（仅实际提交人）：先经 BPM 成功终止流程实例，
     *  保留原快照，实例转入整改中重新开放草稿
     *
     * @param submissionId 提交编号
     * @param reason 操作原因
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public void withdraw(Long submissionId, String reason) {
        Long userId = SecurityFrameworkUtils.getLoginUserId();
        FillSubmissionDO submission = validateSubmissionExists(submissionId);
        // 撤回默认只能由该次实际提交人发起（V1.0 §11.3）
        if (!Objects.equals(submission.getSubmitterUserId(), userId)) {
            throw exception(FILL_SUBMISSION_NOT_SUBMITTER);
        }
        if (Integer.valueOf(FillSubmissionDO.REVIEW_PARENT).equals(submission.getReviewMode())) {
            // 上级单位审核中：没有审批流程实例，直接撤回（与上级审核并发时以 CAS 为准）
            if (submissionMapper.markReviewed(submission.getId(), FillApprovalStatusEnum.WITHDRAWN.getStatus(),
                    null, StrUtil.nullToDefault(reason, "提交人撤回"), LocalDateTime.now()) == 0
                    || workItemMapper.compareAndSetStatus(submission.getWorkItemId(),
                    FillWorkItemStatusEnum.APPROVING.getStatus(), FillWorkItemStatusEnum.REWORKING.getStatus()) == 0) {
                throw exception(FILL_WORK_ITEM_STATUS_INVALID, "上级已审核");
            }
            registerStatusBroadcast(submission.getWorkItemId(), FillWorkItemStatusEnum.REWORKING.getStatus());
            return;
        }
        if (FillApprovalStatusEnum.WAIT_START.getStatus().equals(submission.getApprovalStatus())
                && StrUtil.isBlank(submission.getProcessInstanceId())) {
            withdrawWaiting(submission, reason);
            return;
        }
        if (!FillApprovalStatusEnum.APPROVING.getStatus().equals(submission.getApprovalStatus())
                || StrUtil.isBlank(submission.getProcessInstanceId())) {
            throw exception(FILL_WORK_ITEM_STATUS_INVALID, "非审批中");
        }
        // 先经 BPM 成功终止流程实例，失败则整体回滚不改本地状态
        bpmAdapter.cancelProcessBySubmitter(userId, submission.getProcessInstanceId(),
                StrUtil.nullToDefault(reason, "提交人撤回"));

        markApprovalFinished(submission.getId(), FillApprovalStatusEnum.WITHDRAWN, reason);
        workItemMapper.compareAndSetStatus(submission.getWorkItemId(),
                FillWorkItemStatusEnum.APPROVING.getStatus(), FillWorkItemStatusEnum.REWORKING.getStatus());
        // 撤回的是更正提交时，更正回到草拟，重新提交后继续按更正处理
        correctionService.reopenBySubmissionId(submission.getId());
        registerStatusBroadcast(submission.getWorkItemId(), FillWorkItemStatusEnum.REWORKING.getStatus());
    }

    @Override
    public void retryApprovalStart(Long submissionId) {
        FillSubmissionDO submission = validateSubmissionExists(submissionId);
        if (!Objects.equals(submission.getSubmitterUserId(), SecurityFrameworkUtils.getLoginUserId())) {
            throw exception(FILL_SUBMISSION_NOT_SUBMITTER);
        }
        if (!FillApprovalStatusEnum.WAIT_START.getStatus().equals(submission.getApprovalStatus())
                || outboxMapper.rescheduleFailedStart(submissionId,
                FillEventTypeEnum.FILL_BPM_START_REQUESTED.getType(), LocalDateTime.now()) != 1) {
            throw exception(FILL_WORK_ITEM_STATUS_INVALID, "没有可重试的审批启动事件，请刷新提交历史");
        }
    }

    private void withdrawWaiting(FillSubmissionDO submission, String reason) {
        FillEventOutboxDO event = outboxMapper.selectStartEvent(
                FillEventTypeEnum.FILL_BPM_START_REQUESTED.getType(), submission.getId());
        FillTaskDO task = taskMapper.selectById(submission.getTaskId());
        // 未领取的事件可直接撤回。对已失败的事件只接受能够确定发生在启动前的配置错误。
        String noVersion = exception(FILL_TASK_PROCESS_NO_ACTIVE_VERSION, task.getProcessDefinitionKey()).getMessage();
        boolean unclaimed = event != null && FillOutboxStatusEnum.PENDING.getStatus().equals(event.getStatus())
                && Integer.valueOf(0).equals(event.getRetryCount());
        boolean refused = event != null && FillOutboxStatusEnum.FAILED.getStatus().equals(event.getStatus())
                && (noVersion.equals(event.getErrorMessage()) || StrUtil.startWith(event.getErrorMessage(),
                        FillBpmAdapter.START_REJECTED_PREFIX));
        if (!(unclaimed || refused)
                || outboxMapper.cancelUnclaimedStart(event.getId(), event.getStatus(), event.getRetryCount()) != 1) {
            throw exception(FILL_WORK_ITEM_STATUS_INVALID, "审批启动正在处理，请稍后刷新后撤回");
        }
        if (refused && StrUtil.isNotBlank(bpmAdapter.findProcessInstanceIdByBusinessKey(
                task.getProcessDefinitionKey(), submission.getId()))) {
            throw exception(FILL_WORK_ITEM_STATUS_INVALID, "流程已启动，请刷新审批状态后撤回");
        }
        if (workItemMapper.compareAndSetStatus(submission.getWorkItemId(),
                FillWorkItemStatusEnum.WAIT_BPM_START.getStatus(), FillWorkItemStatusEnum.REWORKING.getStatus()) != 1) {
            throw exception(FILL_WORK_ITEM_STATUS_INVALID, "审批状态已变化");
        }
        markApprovalFinished(submission.getId(), FillApprovalStatusEnum.WITHDRAWN,
                StrUtil.blankToDefault(reason, "提交人撤回"));
        correctionService.reopenBySubmissionId(submission.getId());
        registerStatusBroadcast(submission.getWorkItemId(), FillWorkItemStatusEnum.REWORKING.getStatus());
    }

    /**
     * 工作项的全部提交记录（按提交次数倒序）
     *
     * @param workItemId 工作项编号
     * @return 工作项的全部提交记录（按提交次数倒序）结果集合
     */
    @Override
    public List<FillSubmissionRespVO> getSubmissionsByWorkItem(Long workItemId) {
        Long userId = SecurityFrameworkUtils.getLoginUserId();
        FillWorkItemDO item = workItemService.getWorkItemValidated(workItemId);
        workItemService.checkViewPermission(item, userId);
        var submissions = convertList(submissionMapper.selectListByWorkItemId(workItemId), this::convert);
        // 每个工作项同时最多有一次待启动审批，历史已完成记录无需读取投递状态。
        submissions.stream().filter(s -> FillApprovalStatusEnum.WAIT_START.getStatus().equals(s.getApprovalStatus()))
                .findFirst().ifPresent(waiting -> {
                    var event = outboxMapper.selectStartEvent(FillEventTypeEnum.FILL_BPM_START_REQUESTED.getType(),
                            waiting.getId());
                    if (event == null) {
                        return;
                    }
                    waiting.setStartDeliveryStatus(event.getStatus());
                    if (FillOutboxStatusEnum.FAILED.getStatus().equals(event.getStatus())) {
                        waiting.setStartNextRetryTime(event.getNextRetryTime());
                        String error = event.getErrorMessage();
                        if (StrUtil.startWith(error, FillBpmAdapter.START_REJECTED_PREFIX)
                                || StrUtil.startWith(error, "审批流程【")) {
                            waiting.setStartFailureReason(error);
                        } else {
                            waiting.setStartFailureReason("审批服务未确认启动，系统将在重试前核对已有流程实例");
                        }
                    }
                });
        return submissions;
    }

    /**
     * 提交快照只读预览（审批人从 BPM 业务表单打开；含模板 schema 与全部快照行）
     *
     * @param submissionId 提交编号
     * @return 填报提交预览响应数据
     */
    @Override
    public FillSubmissionPreviewRespVO getSubmissionPreview(Long submissionId) {
        // 接口权限码 dataforge:fill-submission:preview 之外，再按对象收紧：
        // 填报关系（有效填报人 / 任务发起人 / 报送组织负责人）或该提交审批流程的参与者（发起人、审批人、候选人、抄送人）
        FillSubmissionDO submission = validateSubmissionExists(submissionId);
        FillWorkItemDO item = workItemMapper.selectById(submission.getWorkItemId());
        checkPreviewPermission(submission, item, SecurityFrameworkUtils.getLoginUserId());
        FillTaskDO task = taskMapper.selectById(submission.getTaskId());
        FillTableVersionDO version = tableVersionService.getTableVersion(submission.getTableVersionId());

        FillSubmissionPreviewRespVO respVO = new FillSubmissionPreviewRespVO();
        copyTo(submission, respVO);
        if (item != null) {
            respVO.setOrgName(item.getOrgName());
        }
        if (task != null) {
            respVO.setTaskName(task.getName());
            respVO.setPeriodKey(task.getPeriodKey());
        }
        respVO.setFieldSchema(version.getFieldSchema());
        List<FillSubmissionRowDO> snapshotRows = submissionRowMapper.selectListBySubmissionId(submissionId);
        Map<Long, String> orgNames = new java.util.HashMap<>();
        if (snapshotRows.stream().anyMatch(row -> row.getSourceOrgId() != null)) {
            workItemMapper.selectListByTaskId(submission.getTaskId())
                    .forEach(other -> orgNames.putIfAbsent(other.getReportingOrgId(), other.getOrgName()));
        }
        respVO.setRows(convertList(snapshotRows, row -> {
            FillSubmissionPreviewRespVO.Row rowVO = new FillSubmissionPreviewRespVO.Row();
            rowVO.setRowId(row.getRowId());
            rowVO.setRowOrder(row.getRowOrder());
            rowVO.setData(parseRowData(row.getData()));
            rowVO.setSourceKind(row.getSourceKind());
            rowVO.setSourceOrgName(row.getSourceOrgId() == null ? null
                    : orgNames.getOrDefault(row.getSourceOrgId(), String.valueOf(row.getSourceOrgId())));
            return rowVO;
        }));
        // 人员、部门、附件编号的显示名称（只解析快照中出现的编号）
        Map<String, List<FillDraftSnapshotRespVO.RefOption>> refLabels = new LinkedHashMap<>();
        controlService.resolveLabels(item, parseFields(version.getFieldSchema()),
                        respVO.getRows().stream().map(FillSubmissionPreviewRespVO.Row::getData).toList())
                .forEach((code, options) -> refLabels.put(code, convertList(options, option -> {
                    FillDraftSnapshotRespVO.RefOption vo = new FillDraftSnapshotRespVO.RefOption();
                    vo.setValue(option.value());
                    vo.setLabel(option.label());
                    return vo;
                })));
        respVO.setRefLabels(refLabels);
        // 上一次提交：供审批人对比整改前后的差异（预览权限即可读取，不依赖填报人专用的提交历史接口）
        respVO.setPreviousSubmissionId(submissionMapper.selectListByWorkItemId(submission.getWorkItemId()).stream()
                .filter(other -> other.getAttemptNo() != null && submission.getAttemptNo() != null
                        && other.getAttemptNo() < submission.getAttemptNo())
                .max(java.util.Comparator.comparing(FillSubmissionDO::getAttemptNo))
                .map(FillSubmissionDO::getId).orElse(null));
        // 警告按填报实例保存，只对当前有效提交展示，避免把新提交的警告挂到历史提交上
        if (item != null && Objects.equals(item.getCurrentSubmissionId(), submissionId)) {
            respVO.setWarnings(validationIssueMapper.selectListByWorkItemId(item.getId()).stream()
                    .filter(issue -> FillValidationSeverityEnum.WARNING.getSeverity().equals(issue.getSeverity()))
                    .map(issue -> {
                        FillSubmitRespVO.Issue warning = new FillSubmitRespVO.Issue();
                        warning.setRuleCode(issue.getRuleCode());
                        warning.setSeverity(issue.getSeverity());
                        warning.setRowId(issue.getRowId());
                        warning.setFieldCode(issue.getFieldCode());
                        warning.setDisplayRowNo(issue.getDisplayRowNo());
                        warning.setMessage(issue.getMessage());
                        return warning;
                    }).toList());
        }
        return respVO;
    }

    /**
     * 校验提交快照预览权限：先查本地填报关系，不满足时再向 BPM 查询是否为该提交审批实例的参与者。
     * BPM 不可用时拒绝访问（fail closed），不放宽为仅凭接口权限码访问。
     */
    @Override
    public void checkSubmissionViewPermission(Long submissionId, Long userId) {
        FillSubmissionDO submission = validateSubmissionExists(submissionId);
        checkPreviewPermission(submission, workItemService.getWorkItemValidated(submission.getWorkItemId()), userId);
    }

    private void checkPreviewPermission(FillSubmissionDO submission, FillWorkItemDO item, Long userId) {
        if (userId == null) {
            throw exception(FILL_SUBMISSION_PREVIEW_DENIED);
        }
        if (Objects.equals(submission.getSubmitterUserId(), userId) || workItemService.hasViewPermission(item, userId)) {
            return;
        }
        if (StrUtil.isNotBlank(submission.getProcessInstanceId())) {
            boolean participant;
            try {
                participant = bpmAdapter.isProcessInstanceParticipant(submission.getProcessInstanceId(), userId);
            } catch (RuntimeException ex) {
                log.warn("[checkPreviewPermission][提交({}) 查询审批参与者失败，拒绝访问]", submission.getId(), ex);
                participant = false;
            }
            if (participant) {
                return;
            }
        }
        throw exception(FILL_SUBMISSION_PREVIEW_DENIED);
    }

    // ---------------------------------------------------------------- 强校验

    /**
     * 校验填报提交输入及状态。
     *
     * @param version 版本
     * @param rows 待处理的行数据
     * @param submissionType 提交类型
     * @return 校验填报提交输入及状态结果集合
     */
    private List<FillSubmitRespVO.Issue> validate(FillTableVersionDO version,
            List<FillDraftRowDO> rows, int submissionType,
            java.util.function.Supplier<List<Map<String, Object>>> previousRows) {
        List<FillSubmitRespVO.Issue> issues = new ArrayList<>();
        // 零上报：要求无数据行；正常提交：要求至少一行
        if (FillSubmissionTypeEnum.EMPTY.getType().equals(submissionType)) {
            if (!rows.isEmpty()) {
                issues.add(issue("EMPTY_REPORT", null, null, null, "零上报要求没有数据行，请删除数据或改为正常提交"));
            }
            return issues;
        }
        if (rows.isEmpty()) {
            issues.add(issue("NO_DATA", null, null, null, "没有数据行；本期确无数据请使用零上报"));
            return issues;
        }

        List<Map<String, Object>> fields = parseFields(version.getFieldSchema());
        int displayNo = 0;
        for (FillDraftRowDO row : rows) {
            displayNo++;
            if (issues.size() >= MAX_ISSUES) {
                issues.add(
                        issue("TOO_MANY_ISSUES", null, null, null, "问题数量超过 " + MAX_ISSUES + "，请先修正后再提交"));
                break;
            }
            Map<String, Object> data = parseRowData(row.getData());
            for (Map<String, Object> field : fields) {
                String fieldCode = String.valueOf(field.get("fieldCode"));
                String fieldName = String.valueOf(field.getOrDefault("name", fieldCode));
                Object value = data.get(fieldCode);
                String text = value == null ? "" : String.valueOf(value).trim();
                // 必填
                if (Boolean.TRUE.equals(field.get("required")) && StrUtil.isBlank(text)) {
                    issues.add(issue("REQUIRED", row.getRowId(), fieldCode, displayNo,
                            String.format("第 %s 行【%s】不能为空", displayNo, fieldName)));
                    continue;
                }
                if (StrUtil.isBlank(text)) {
                    continue;
                }
                // 字典
                Object dictOptions = field.get("dictOptions");
                if (dictOptions instanceof List<?> options
                        && !FillFieldRuleValidator.optionsAllowed(options, Boolean.TRUE.equals(field.get("multiple")), text)) {
                    issues.add(issue("DICT", row.getRowId(), fieldCode, displayNo,
                            String.format("第 %s 行【%s】的值不在选择范围内", displayNo, fieldName)));
                    continue;
                }
                // 类型：与合并写入正式表共用同一套转换规则，提交通过的值合并时一定能转换
                Object fieldType = field.get("fieldType");
                int type = fieldType instanceof Number number ? number.intValue() : -1;
                FillValueConverter.TypeViolation typeViolation = FillValueConverter.check(type, text);
                if (typeViolation != null) {
                    issues.add(issue(typeViolation.ruleCode(), row.getRowId(), fieldCode, displayNo,
                            String.format("第 %s 行【%s】%s", displayNo, fieldName, typeViolation.detail())));
                    continue;
                }
                // 长度
                Object length = field.get("length");
                if (type != 1 && type != 5 && type != 6 && length instanceof Number maxLength
                        && maxLength.intValue() > 0 && text.length() > maxLength.intValue()) {
                    issues.add(issue("MAX_LENGTH", row.getRowId(), fieldCode, displayNo,
                            String.format("第 %s 行【%s】长度超过 %s", displayNo, fieldName, maxLength)));
                    continue;
                }
                // 取值范围、小数位与格式规则（级别由字段配置决定，警告不阻断提交）
                for (FillFieldRuleValidator.Violation violation : FillFieldRuleValidator.checkValue(field, text)) {
                    issues.add(issue(violation.ruleCode(), row.getRowId(), fieldCode, displayNo,
                            String.format("第 %s 行【%s】%s", displayNo, fieldName, violation.detail()),
                            violation.severity()));
                }
            }
        }
        validateFieldUnique(fields, rows, issues);
        // UPSERT 策略：业务键组合在草稿内必须唯一，否则合并覆盖行为不确定
        validateBusinessKeyUnique(version, rows, issues);
        validateExpressionRules(version, rows, issues, previousRows);
        return issues;
    }

    /**
     * 模板配置的行级、表级、跨期表达式规则；级别由规则配置决定，警告不阻断提交。
     */
    private void validateExpressionRules(FillTableVersionDO version, List<FillDraftRowDO> rows,
            List<FillSubmitRespVO.Issue> issues,
            java.util.function.Supplier<List<Map<String, Object>>> previousRows) {
        List<Map<String, Object>> data = convertList(rows, row -> parseRowData(row.getData()));
        for (FillTemplateEvaluator.Violation violation
                : FillTemplateEvaluator.evaluateRules(version.getValidationSchema(), data, previousRows)) {
            if (issues.size() >= MAX_ISSUES) {
                issues.add(issue("TOO_MANY_ISSUES", null, null, null, "问题数量超过 " + MAX_ISSUES + "，请先修正后再提交"));
                return;
            }
            Integer index = violation.rowIndex();
            if (index != null) {
                issues.add(issue(violation.ruleCode(), rows.get(index).getRowId(), violation.fieldCode(), index + 1,
                        String.format("第 %s 行：%s", index + 1, violation.message()), violation.severity()));
            } else {
                issues.add(issue(violation.ruleCode(), null, violation.fieldCode(), null,
                        violation.message(), violation.severity()));
            }
        }
    }

    /** 级联、人员、部门、附件、图片字段：取值必须在当前可选范围内、附件必须属于本实例 */
    private void validateControls(FillWorkItemDO item, FillTableVersionDO version, List<FillDraftRowDO> rows,
            List<FillSubmitRespVO.Issue> issues, Map<String, java.util.Set<String>> personScopes) {
        // 下级汇总生成的行已在下级提交时校验过（人员范围、附件归属都属于下级），只校验本单位录入的行
        List<Integer> ownIndexes = new ArrayList<>();
        for (int index = 0; index < rows.size(); index++) {
            if (rows.get(index).getSourceKind() == null) {
                ownIndexes.add(index);
            }
        }
        List<Map<String, Object>> data = convertList(ownIndexes, index -> parseRowData(rows.get(index).getData()));
        for (FillControlService.Issue issue
                : controlService.validate(item, parseFields(version.getFieldSchema()), data, personScopes)) {
            if (issues.size() >= MAX_ISSUES) {
                return;
            }
            int rowIndex = ownIndexes.get(issue.rowIndex());
            issues.add(issue(issue.ruleCode(), rows.get(rowIndex).getRowId(), issue.fieldCode(),
                    rowIndex + 1, issue.message()));
        }
    }

    /** 按模板公式重算每一行（仅修改内存中的行数据，草稿本身不变） */
    private void applyFormulas(FillTableVersionDO version, List<FillDraftRowDO> rows) {
        List<Map<String, Object>> data = convertList(rows, row -> parseRowData(row.getData()));
        if (!FillTemplateEvaluator.applyFormulas(version.getFormulaSchema(), data)) {
            return;
        }
        for (int index = 0; index < rows.size(); index++) {
            rows.get(index).setData(JsonUtils.toJsonString(data.get(index)));
        }
    }

    /**
     * 校验配置了“唯一”的字段：同一次填报内取值不得重复（空值不参与比较）。
     */
    private void validateFieldUnique(List<Map<String, Object>> fields, List<FillDraftRowDO> rows,
            List<FillSubmitRespVO.Issue> issues) {
        for (Map<String, Object> field : fields) {
            if (!Boolean.TRUE.equals(field.get("unique"))) {
                continue;
            }
            String fieldCode = String.valueOf(field.get("fieldCode"));
            String fieldName = String.valueOf(field.getOrDefault("name", fieldCode));
            int severity = field.get("ruleSeverity") instanceof Number number
                    && number.intValue() == FillFieldRuleValidator.SEVERITY_WARNING
                    ? FillFieldRuleValidator.SEVERITY_WARNING : FillFieldRuleValidator.SEVERITY_ERROR;
            Map<String, Integer> seenRowNo = new LinkedHashMap<>();
            int displayNo = 0;
            for (FillDraftRowDO row : rows) {
                displayNo++;
                if (issues.size() >= MAX_ISSUES) {
                    return;
                }
                Object value = parseRowData(row.getData()).get(fieldCode);
                String text = value == null ? "" : String.valueOf(value).trim();
                if (text.isEmpty()) {
                    continue;
                }
                Integer firstRowNo = seenRowNo.putIfAbsent(text, displayNo);
                if (firstRowNo != null) {
                    issues.add(issue("UNIQUE", row.getRowId(), fieldCode, displayNo,
                            String.format("第 %s 行【%s】与第 %s 行重复，该字段取值必须唯一",
                                    displayNo, fieldName, firstRowNo), severity));
                }
            }
        }
    }

    /**
     * 校验业务键唯一性。
     *
     * @param version 版本
     * @param rows 待处理的行数据
     * @param issues 问题
     */
    private void validateBusinessKeyUnique(FillTableVersionDO version, List<FillDraftRowDO> rows,
            List<FillSubmitRespVO.Issue> issues) {
        if (!FillMergeStrategyEnum.UPSERT.getStrategy().equals(version.getMergeStrategy())
                || StrUtil.isBlank(version.getBusinessKeyFields())) {
            return;
        }
        List<String> keyFields = StrUtil.split(version.getBusinessKeyFields(), ',');
        Map<String, Integer> seenRowNo = new LinkedHashMap<>();
        int displayNo = 0;
        for (FillDraftRowDO row : rows) {
            displayNo++;
            Map<String, Object> data = parseRowData(row.getData());
            StringBuilder key = new StringBuilder();
            boolean hasBlankKey = false;
            for (String keyField : keyFields) {
                Object value = data.get(keyField.trim());
                String text = value == null ? "" : String.valueOf(value).trim();
                if (text.isEmpty()) {
                    // 键字段为空由必填规则负责提示，这里跳过查重
                    hasBlankKey = true;
                    break;
                }
                key.append(text).append('\u0001');
            }
            if (hasBlankKey) {
                continue;
            }
            Integer firstRowNo = seenRowNo.putIfAbsent(key.toString(), displayNo);
            if (firstRowNo != null) {
                issues.add(issue("BUSINESS_KEY_DUPLICATE", row.getRowId(), keyFields.get(0).trim(), displayNo,
                        String.format("第 %s 行与第 %s 行的业务键（%s）重复，UPSERT 合并要求业务键唯一",
                                displayNo, firstRowNo, version.getBusinessKeyFields())));
            }
        }
    }

    /**
     * 获取填报提交的问题。
     *
     * @param ruleCode 规则编码
     * @param rowId 行编号
     * @param fieldCode 字段编码
     * @param displayRowNo 展示行序号
     * @param message 消息
     * @return 问题
     */
    private FillSubmitRespVO.Issue issue(String ruleCode, String rowId, String fieldCode,
            Integer displayRowNo, String message) {
        return issue(ruleCode, rowId, fieldCode, displayRowNo, message,
                FillValidationSeverityEnum.ERROR.getSeverity());
    }

    private FillSubmitRespVO.Issue issue(String ruleCode, String rowId, String fieldCode,
            Integer displayRowNo, String message, int severity) {
        FillSubmitRespVO.Issue issue = new FillSubmitRespVO.Issue();
        issue.setRuleCode(ruleCode);
        issue.setSeverity(severity);
        issue.setRowId(rowId);
        issue.setFieldCode(fieldCode);
        issue.setDisplayRowNo(displayRowNo);
        issue.setMessage(message);
        return issue;
    }

    // ---------------------------------------------------------------- 内部方法

    /**
     * 校验提交存在性。
     *
     * @param id 记录编号
     * @return 填报提交
     */
    private FillSubmissionDO validateSubmissionExists(Long id) {
        FillSubmissionDO submission = submissionMapper.selectById(id);
        if (submission == null) {
            throw exception(FILL_SUBMISSION_NOT_EXISTS);
        }
        return submission;
    }

    /**
     * 标记审批已完成。
     *
     * @param submissionId 提交编号
     * @param status 目标状态
     * @param reason 操作原因
     */
    private void markApprovalFinished(Long submissionId, FillApprovalStatusEnum status, String reason) {
        FillSubmissionDO update = new FillSubmissionDO();
        update.setId(submissionId);
        update.setApprovalStatus(status.getStatus());
        update.setApprovalEndTime(LocalDateTime.now());
        update.setApprovalReason(reason);
        submissionMapper.updateById(update);
    }

    /**
     * 新增发件箱。
     *
     * @param eventType 事件类型
     * @param bizType 业务类型
     * @param bizId 业务编号
     * @param payload 载荷
     */
    private void insertOutbox(FillEventTypeEnum eventType, String bizType, Long bizId,
            Map<String, Object> payload) {
        outboxMapper.insert(FillEventOutboxDO.builder()
                .eventId(IdUtil.fastSimpleUUID())
                .eventType(eventType.getType())
                .bizType(bizType)
                .bizId(bizId)
                .payload(JsonUtils.toJsonString(payload))
                .status(FillOutboxStatusEnum.PENDING.getStatus())
                .retryCount(0)
                .build());
    }

    /**
     * 注册状态广播。
     *
     * @param workItemId 工作项编号
     * @param status 目标状态
     */
    private void registerStatusBroadcast(Long workItemId, Integer status) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            /**
             * 在本地事务成功提交后触发对应的后续处理。
             */
            @Override
            public void afterCommit() {
                collabService.broadcast(workItemId, WS_STATUS_CHANGED,
                        Map.of("workItemId", workItemId, "status", status));
            }
        });
    }

    /**
     * 计算快照摘要。
     *
     * @param rows 待处理的行数据
     * @return 计算后的摘要或签名字符串
     */
    private String computeSnapshotHash(List<FillDraftRowDO> rows) {
        StringBuilder canonical = new StringBuilder();
        rows.forEach(row -> canonical.append(row.getRowId()).append('|')
                .append(StrUtil.nullToEmpty(row.getData())).append('\n'));
        return DigestUtil.sha256Hex(canonical.toString());
    }

    /**
     * 转换填报提交。
     *
     * @param submission 提交
     * @return 填报提交响应数据
     */
    private FillSubmissionRespVO convert(FillSubmissionDO submission) {
        FillSubmissionRespVO respVO = new FillSubmissionRespVO();
        copyTo(submission, respVO);
        return respVO;
    }

    /**
     * 复制目标。
     *
     * @param submission 提交
     * @param respVO 响应数据
     */
    private void copyTo(FillSubmissionDO submission, FillSubmissionRespVO respVO) {
        respVO.setId(submission.getId());
        respVO.setWorkItemId(submission.getWorkItemId());
        respVO.setTaskId(submission.getTaskId());
        respVO.setAttemptNo(submission.getAttemptNo());
        respVO.setSubmissionType(submission.getSubmissionType());
        respVO.setTableVersionId(submission.getTableVersionId());
        respVO.setRowCount(submission.getRowCount());
        respVO.setSnapshotHash(submission.getSnapshotHash());
        respVO.setSubmitterUserId(submission.getSubmitterUserId());
        respVO.setSubmitTime(submission.getSubmitTime());
        respVO.setProcessInstanceId(submission.getProcessInstanceId());
        respVO.setApprovalStatus(submission.getApprovalStatus());
        respVO.setApprovalEndTime(submission.getApprovalEndTime());
        respVO.setApprovalReason(submission.getApprovalReason());
        respVO.setEmptyReason(submission.getEmptyReason());
    }

    /**
     * 解析行数据。
     *
     * @param dataJson 数据JSON
     * @return 处理后的键值映射
     */
    @SuppressWarnings("unchecked")
    private Map<String, Object> parseRowData(String dataJson) {
        if (StrUtil.isBlank(dataJson)) {
            return new LinkedHashMap<>();
        }
        Map<String, Object> data = JsonUtils.parseObject(dataJson, Map.class);
        return data != null ? data : new LinkedHashMap<>();
    }

    /**
     * 解析填报提交的字段。
     *
     * @param fieldSchemaJson 字段结构JSON
     * @return 解析填报提交的字段结果集合
     */
    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> parseFields(String fieldSchemaJson) {
        List<Map<String, Object>> fields = JsonUtils.parseObject(fieldSchemaJson, List.class);
        return fields != null ? fields : List.of();
    }

}
