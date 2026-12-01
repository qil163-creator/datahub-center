package cn.iocoder.yudao.module.dataforge.service.fill;

import cn.hutool.core.util.StrUtil;
import cn.iocoder.yudao.module.bpm.api.task.BpmProcessInstanceApi;
import cn.iocoder.yudao.module.bpm.api.task.dto.BpmProcessInstanceCreateReqDTO;
import cn.iocoder.yudao.module.bpm.api.task.dto.BpmProcessInstanceResultRespDTO;
import cn.iocoder.yudao.module.bpm.api.task.dto.BpmStartSelectNodeRespDTO;
import cn.iocoder.yudao.module.dataforge.dal.dataobject.fill.FillSubmissionDO;
import cn.iocoder.yudao.module.dataforge.dal.dataobject.fill.FillTaskDO;
import cn.iocoder.yudao.module.dataforge.dal.dataobject.fill.FillWorkItemDO;
import cn.iocoder.yudao.module.system.api.user.AdminUserApi;
import jakarta.annotation.Resource;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static cn.iocoder.yudao.framework.common.exception.util.ServiceExceptionUtil.exception;
import static cn.iocoder.yudao.module.dataforge.enums.ErrorCodeConstants.FILL_OPERATION_INVALID;
import static cn.iocoder.yudao.module.dataforge.enums.ErrorCodeConstants.FILL_TASK_NOT_EXISTS;
import static cn.iocoder.yudao.module.dataforge.enums.ErrorCodeConstants.FILL_TASK_PROCESS_NOT_CONFIGURED;
import static cn.iocoder.yudao.module.dataforge.enums.ErrorCodeConstants.FILL_TASK_PROCESS_NO_ACTIVE_VERSION;

/**
 * 在线填报-BPM 适配器（对 BPM 依赖的唯一出入口）
 *
 * 约定：流程发起人 = 实际提交人（撤回/我的流程/审批展示自然成立）；
 * businessKey = 提交快照编号（审批与合并只认快照）。
 *
 * 幂等与对账：Outbox 重试启动前先按 businessKey 查询既有实例（消除"已创建但
 * 响应丢失"的双实例窗口）；fillBpmReconcileJob 定期按实例状态对账补偿丢失回调
 *
 * @author Li
 */
@Component
public class FillBpmAdapter {

    /** 标记 BPM 明确拒绝发起的配置错误，以区分请求超时等结果未知的情形。 */
    public static final String START_REJECTED_PREFIX = "审批启动前校验失败：";

    @Resource
    private BpmProcessInstanceApi bpmProcessInstanceApi;

    @Resource
    private AdminUserApi adminUserApi;

    /** 未部署和 RPC 异常分别向调用方报告，均在冻结草稿前返回。 */
    public String requireActiveDefinition(String key) {
        if (StrUtil.isBlank(key)) {
            throw exception(FILL_TASK_PROCESS_NOT_CONFIGURED);
        }
        String active = getActiveProcessDefinitionId(key);
        if (StrUtil.isBlank(active)) {
            throw exception(FILL_TASK_PROCESS_NO_ACTIVE_VERSION, key);
        }
        return active;
    }

    /** 工作台选人与提交校验使用相同的预测参数。 */
    public List<BpmStartSelectNodeRespDTO> getStartSelectNodes(FillWorkItemDO item, FillTaskDO task,
            Long userId, int rowCount) {
        if (task == null) {
            throw exception(FILL_TASK_NOT_EXISTS);
        }
        String definitionId = task.getProcessDefinitionId();
        if (StrUtil.isBlank(definitionId)) {
            definitionId = requireActiveDefinition(task.getProcessDefinitionKey());
        }
        int attempt = item.getAttemptCount() == null ? 1 : item.getAttemptCount() + 1;
        var variables = processVariables(task, item, userId, rowCount, attempt);
        return bpmProcessInstanceApi.getStartSelectNodes(userId, definitionId,
                task.getProcessDefinitionKey(), variables).getCheckedData();
    }

    public void validateSelection(List<BpmStartSelectNodeRespDTO> nodes, Map<String, List<Long>> selected) {
        for (BpmStartSelectNodeRespDTO node : nodes) {
            List<Long> users = selected.get(node.id());
            if (users == null || users.isEmpty()) {
                throw exception(FILL_OPERATION_INVALID, "请选择【" + node.name() + "】的审批人");
            }
        }
        if (selected.size() != nodes.size()) {
            throw exception(FILL_OPERATION_INVALID, "审批节点已变化，请重新选择审批人");
        }
        if (!selected.isEmpty()) {
            adminUserApi.validateUserList(selected.values().stream().flatMap(List::stream).distinct().toList())
                    .checkError();
        }
    }

    /**
     * 以实际提交人身份启动审批流程
     *
     * @return BPM 流程实例编号
     */
    public String startProcess(FillSubmissionDO submission, FillWorkItemDO workItem, FillTaskDO task,
            Map<String, List<Long>> selected) {
        var variables = processVariables(task, workItem, submission.getSubmitterUserId(),
                submission.getRowCount(), submission.getAttemptNo());
        variables.put("submissionId", submission.getId());
        return bpmProcessInstanceApi.createProcessInstance(submission.getSubmitterUserId(),
                        new BpmProcessInstanceCreateReqDTO()
                                .setProcessDefinitionKey(task.getProcessDefinitionKey())
                                .setProcessDefinitionId(task.getProcessDefinitionId())
                                .setBusinessKey(String.valueOf(submission.getId()))
                                .setStartUserSelectAssignees(selected)
                                .setVariables(variables))
                .getCheckedData();
    }

    private Map<String, Object> processVariables(FillTaskDO task, FillWorkItemDO workItem, Long userId,
            Integer rowCount, Integer attemptNo) {
        Map<String, Object> variables = new HashMap<>();
        variables.put("taskId", task.getId());
        variables.put("taskName", task.getName());
        variables.put("periodKey", task.getPeriodKey());
        variables.put("workItemId", workItem.getId());
        variables.put("orgId", workItem.getReportingOrgId());
        variables.put("orgName", workItem.getOrgName());
        variables.put("attemptNo", attemptNo);
        variables.put("rowCount", rowCount);
        variables.put("submitterUserId", userId);
        return variables;
    }

    /**
     * 以提交人身份撤回（终止）流程实例
     */
    public void cancelProcessBySubmitter(Long submitterUserId, String processInstanceId, String reason) {
        bpmProcessInstanceApi.cancelProcessInstanceByStartUser(submitterUserId, processInstanceId, reason)
                .getCheckedData();
    }

    /**
     * 按流程定义 + 业务标识查询既有流程实例编号（幂等启动检查；不存在返回 null）
     */
    public String findProcessInstanceIdByBusinessKey(String processDefinitionKey, Long submissionId) {
        return bpmProcessInstanceApi.getProcessInstanceIdByBusinessKey(
                processDefinitionKey, String.valueOf(submissionId)).getCheckedData();
    }

    /**
     * 查询流程定义标识当前生效的版本编号（不存在或已挂起返回 null）
     */
    public String getActiveProcessDefinitionId(String processDefinitionKey) {
        return bpmProcessInstanceApi.getActiveProcessDefinitionId(processDefinitionKey).getCheckedData();
    }

    /**
     * 判断用户是否为流程实例参与者（发起人、审批人/候选人、抄送人）
     */
    public boolean isProcessInstanceParticipant(String processInstanceId, Long userId) {
        return Boolean.TRUE.equals(bpmProcessInstanceApi
                .isProcessInstanceParticipant(processInstanceId, userId).getCheckedData());
    }

    /** 查询指定流程定义下单个已结束实例的权威回执。 */
    public BpmProcessInstanceResultRespDTO getCompletedResult(String key, String instanceId) {
        return bpmProcessInstanceApi.getCompletedResults(key, Set.of(instanceId))
                .getCheckedData().stream().findFirst().orElse(null);
    }

    /**
     * 查询流程实例状态（BpmProcessInstanceStatusEnum 值；实例不存在返回 null）
     */
    public Integer getProcessInstanceStatus(String processInstanceId) {
        return bpmProcessInstanceApi.getProcessInstanceStatus(processInstanceId).getCheckedData();
    }

}
