package cn.iocoder.yudao.module.dataforge.service.operations;

import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import cn.iocoder.yudao.framework.common.pojo.PageParam;
import cn.iocoder.yudao.framework.common.pojo.PageResult;
import cn.iocoder.yudao.framework.dolphinscheduler.DolphinSchedulerClient;
import cn.iocoder.yudao.framework.dolphinscheduler.DolphinSchedulerException;
import cn.iocoder.yudao.framework.dolphinscheduler.request.QueryWorkflowInstanceListRequest;
import cn.iocoder.yudao.module.dataforge.dal.dataobject.fullsync.FullSyncWizardDO;
import cn.iocoder.yudao.module.dataforge.dal.mysql.fullsync.FullSyncWizardMapper;
import jakarta.annotation.Resource;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Objects;

import static cn.iocoder.yudao.framework.common.exception.util.ServiceExceptionUtil.exception;
import static cn.iocoder.yudao.module.dataforge.enums.ErrorCodeConstants.FULL_SYNC_WIZARD_DS_CONTROL_FAILED;
import static cn.iocoder.yudao.module.dataforge.enums.ErrorCodeConstants.FULL_SYNC_WIZARD_DS_INSTANCE_QUERY_FAILED;
import static cn.iocoder.yudao.module.dataforge.enums.ErrorCodeConstants.FULL_SYNC_WIZARD_NOT_EXISTS;

/** 通过整库任务冻结的项目和工作流身份读取和控制实际实例。 */
@Service
public class FullSyncInstanceService {

    private static final ZoneId SCHEDULE_ZONE = ZoneId.of("Asia/Shanghai");
    /** 一次查看最多向调度器读取的日志页数，所有表节点共用。 */
    private static final int LOG_PAGES = 20;
    /** 失败的节点至少可读的页数：失败原因通常打印在调度器自己的启动信息之后。 */
    private static final int FAILED_NODE_PAGES = 3;
    private static final int LOG_LINES = 200;
    private static final int LOG_CHARS = 160_000;

    @Resource
    private FullSyncWizardMapper wizardMapper;

    @Resource
    private DolphinSchedulerClient scheduler;

    public PageResult<Instance> page(Long id, PageParam req) {
        FullSyncWizardDO wizard = requireWizard(id);
        if (!hasWorkflow(wizard)) {
            return PageResult.empty();
        }
        boolean realtime = realtime(wizard);
        try {
            JSONObject result = checkedData(scheduler.workflowInstance().queryWorkflowInstanceList(
                    wizard.getDsProjectCode(), new QueryWorkflowInstanceListRequest()
                            .setWorkflowDefinitionCode(wizard.getDsWorkflowCode())
                            .setPageNo(req.getPageNo()).setPageSize(req.getPageSize())));
            var rows = result.getJSONArray("totalList");
            Long total = result.getLong("total");
            if (rows == null || total == null || total < rows.size() || rows.size() > req.getPageSize()) {
                throw exception(FULL_SYNC_WIZARD_DS_INSTANCE_QUERY_FAILED);
            }
            var instances = new ArrayList<Instance>(rows.size());
            for (int index = 0; index < rows.size(); index++) {
                JSONObject row = rows.getJSONObject(index);
                Integer instanceId = row.getInt("id");
                verifyWorkflow(wizard, row, instanceId);
                instances.add(toInstance(row, realtime));
            }
            return new PageResult<>(instances, total);
        } catch (DolphinSchedulerException failure) {
            throw exception(FULL_SYNC_WIZARD_DS_INSTANCE_QUERY_FAILED);
        }
    }

    /** 读取已核对工作流归属的单次运行及其真实版本。 */
    public Instance get(Long id, Integer instanceId) {
        var wizard = requireWizard(id);
        return toInstance(requireOwnedInstance(wizard, instanceId), realtime(wizard));
    }

    /** 实时同步的实例由向导的启动、停止入口管理，实例列表不提供停止，避免开关与实际状态不一致。 */
    private static Instance toInstance(JSONObject row, boolean realtime) {
        String state = row.getStr("state");
        Integer version = row.getInt("workflowDefinitionVersion");
        return new Instance(row.getInt("id"), row.getStr("name"), status(state),
                time(row.get("startTime")), time(row.get("endTime")), !realtime && canStop(state),
                version != null && version > 0 ? version : null, time(row.get("commandStartTime")));
    }

    public Log log(Long id, Integer instanceId) {
        FullSyncWizardDO wizard = requireWizard(id);
        requireOwnedInstance(wizard, instanceId);
        try {
            Long projectCode = wizard.getDsProjectCode();
            var tasks = checkedData(scheduler.workflowInstance()
                    .queryTaskListByWorkflowInstanceId(projectCode, instanceId)).getJSONArray("taskList");
            if (tasks == null) {
                throw exception(FULL_SYNC_WIZARD_DS_INSTANCE_QUERY_FAILED);
            }
            var nodes = new ArrayList<JSONObject>(tasks.size());
            for (int index = 0; index < tasks.size(); index++) {
                JSONObject task = tasks.getJSONObject(index);
                Integer taskId = task.getInt("id");
                if (taskId == null || taskId <= 0 || !Objects.equals(task.getLong("projectCode"), projectCode)
                        || !Objects.equals(task.getInt("workflowInstanceId"), instanceId)) {
                    throw exception(FULL_SYNC_WIZARD_DS_INSTANCE_QUERY_FAILED);
                }
                nodes.add(task);
            }
            // 每张表一个节点，表多时读不完全部日志：失败的排最前，其次是还没结束的，被省略的只会是成功的表。
            nodes.sort(Comparator.comparingInt(task -> logOrder(task.getStr("state"))));
            var message = new StringBuilder();
            boolean clipped = false;
            int pages = 0;
            int shown = 0;
            for (int index = 0; index < nodes.size() && !clipped && pages < LOG_PAGES; index++) {
                JSONObject task = nodes.get(index);
                String state = task.getStr("state");
                // 剩余额度在还没读的节点之间均分，一个很长的日志不会占掉其他表的额度。
                int share = Math.max(1, (LOG_PAGES - pages) / (nodes.size() - index));
                int allowance = logOrder(state) == 0 ? Math.max(FAILED_NODE_PAGES, share) : share;
                int cursor = 0;
                boolean header = false;
                boolean more = true;
                for (int read = 0; more && read < allowance && pages < LOG_PAGES; read++) {
                    var page = scheduler.log().queryLogPage(task.getInt("id"), cursor, LOG_LINES);
                    pages++;
                    String body = OpsInstanceService.safeLog(page.message());
                    if (!body.isBlank()) {
                        if (!header) {
                            String label = nodeState(state);
                            message.append("\n--- ").append(OpsInstanceService.safeLog(task.getStr("name", "任务节点")))
                                    .append(label == null ? "" : "（" + label + "）").append(" ---\n");
                            header = true;
                        }
                        message.append(body);
                    }
                    if (page.truncated() || message.length() >= LOG_CHARS) {
                        clipped = true;
                        break;
                    }
                    more = page.mayHaveMore() && page.nextSkipLineNum() > cursor;
                    cursor = page.nextSkipLineNum();
                }
                shown++;
                // 只有一个节点时额度全归它，读到额度用完仍有后续才算截断。
                clipped |= nodes.size() == 1 && more && pages >= LOG_PAGES;
            }
            if (message.length() > LOG_CHARS) {
                message.setLength(LOG_CHARS);
            }
            int omitted = nodes.size() - shown;
            if (omitted > 0) {
                message.append("\n[日志已达到展示上限，另有 ").append(omitted).append(" 个节点未展示；失败的节点排在最前]");
            } else if (clipped) {
                message.append("\n[日志已达到展示上限]");
            }
            return message.isEmpty() ? new Log("调度器尚未生成节点日志", false) : new Log(message.toString(), true);
        } catch (DolphinSchedulerException failure) {
            throw exception(FULL_SYNC_WIZARD_DS_INSTANCE_QUERY_FAILED);
        }
    }

    public void stop(Long id, Integer instanceId) {
        FullSyncWizardDO wizard = requireWizard(id);
        if (realtime(wizard)) {
            throw exception(FULL_SYNC_WIZARD_DS_CONTROL_FAILED, "实时同步请在任务列表使用停止");
        }
        String state = requireOwnedInstance(wizard, instanceId).getStr("state");
        if ("READY_STOP".equals(state) || "STOP".equals(state) || "KILL".equals(state)) {
            return;
        }
        if (!canStop(state)) {
            throw exception(FULL_SYNC_WIZARD_DS_CONTROL_FAILED, "实例当前状态不支持停止，请刷新后查看");
        }
        JSONObject receipt;
        try {
            receipt = scheduler.executor().controlWorkflowInstance(wizard.getDsProjectCode(), instanceId, "STOP");
        } catch (DolphinSchedulerException failure) {
            throw exception(FULL_SYNC_WIZARD_DS_CONTROL_FAILED, "未能确认停止请求，请刷新实例状态");
        }
        if (receipt == null || receipt.getInt("code", -1) != 0) {
            throw exception(FULL_SYNC_WIZARD_DS_CONTROL_FAILED, "未取得停止请求的成功回执，请刷新实例状态");
        }
    }

    private JSONObject requireOwnedInstance(FullSyncWizardDO wizard, Integer instanceId) {
        if (!hasWorkflow(wizard)) {
            throw exception(FULL_SYNC_WIZARD_DS_INSTANCE_QUERY_FAILED);
        }
        try {
            JSONObject instance = checkedData(scheduler.workflowInstance()
                    .queryWorkflowInstanceById(wizard.getDsProjectCode(), instanceId));
            verifyWorkflow(wizard, instance, instanceId);
            return instance;
        } catch (DolphinSchedulerException failure) {
            throw exception(FULL_SYNC_WIZARD_DS_INSTANCE_QUERY_FAILED);
        }
    }

    private FullSyncWizardDO requireWizard(Long id) {
        var wizard = wizardMapper.selectById(id);
        if (wizard == null) {
            throw exception(FULL_SYNC_WIZARD_NOT_EXISTS);
        }
        return wizard;
    }

    private static boolean hasWorkflow(FullSyncWizardDO wizard) {
        return wizard.getDsProjectCode() != null && wizard.getDsProjectCode() > 0
                && wizard.getDsWorkflowCode() != null && wizard.getDsWorkflowCode() > 0;
    }

    private static boolean realtime(FullSyncWizardDO wizard) {
        try {
            return "REALTIME".equals(JSONUtil.parseObj(wizard.getConfigJson()).getStr("executionMethod"));
        } catch (RuntimeException unreadable) {
            return false;
        }
    }

    private static JSONObject checkedData(JSONObject response) {
        if (response == null || response.getInt("code", -1) != 0 || response.getJSONObject("data") == null) {
            throw exception(FULL_SYNC_WIZARD_DS_INSTANCE_QUERY_FAILED);
        }
        return response.getJSONObject("data");
    }

    private static void verifyWorkflow(FullSyncWizardDO wizard, JSONObject row, Integer instanceId) {
        if (instanceId == null || instanceId <= 0 || !Objects.equals(row.getInt("id"), instanceId)
                || !Objects.equals(row.getLong("projectCode"), wizard.getDsProjectCode())
                || !Objects.equals(row.getLong("workflowDefinitionCode"), wizard.getDsWorkflowCode())) {
            throw exception(FULL_SYNC_WIZARD_DS_INSTANCE_QUERY_FAILED);
        }
    }

    /** 日志的展示顺序：0 失败，1 还没结束或状态未知，2 成功。 */
    private static int logOrder(String state) {
        return switch (String.valueOf(state)) {
            case "FAILURE", "NEED_FAULT_TOLERANCE", "KILL" -> 0;
            case "SUCCESS", "FORCED_SUCCESS" -> 2;
            default -> 1;
        };
    }

    /** 节点状态的展示文字；调度器没有返回状态时不展示。 */
    private static String nodeState(String state) {
        return switch (String.valueOf(state)) {
            case "SUCCESS", "FORCED_SUCCESS" -> "成功";
            case "FAILURE", "NEED_FAULT_TOLERANCE" -> "失败";
            case "KILL" -> "已终止";
            case "RUNNING_EXECUTION" -> "运行中";
            case "SUBMITTED_SUCCESS", "DISPATCH", "DELAY_EXECUTION" -> "等待中";
            default -> null;
        };
    }

    private static boolean canStop(String state) {
        return "RUNNING_EXECUTION".equals(state) || "READY_PAUSE".equals(state) || "SERIAL_WAIT".equals(state);
    }

    private static String status(String state) {
        return switch (String.valueOf(state)) {
            case "SUCCESS" -> "SUCCESS";
            case "FAILURE" -> "FAILURE";
            case "STOP", "KILL" -> "STOPPED";
            case "READY_STOP" -> "STOP_REQUESTED";
            case "RUNNING_EXECUTION", "READY_PAUSE" -> "RUNNING";
            case "SUBMITTED_SUCCESS", "DISPATCH", "DELAY_EXECUTION", "SERIAL_WAIT" -> "WAITING";
            default -> "UNKNOWN";
        };
    }

    private static String time(Object value) {
        if (value instanceof Number number) {
            return Instant.ofEpochMilli(number.longValue()).atZone(SCHEDULE_ZONE).toOffsetDateTime().toString();
        }
        if (value instanceof String text) {
            try {
                var parsed = DateTimeFormatter.ISO_DATE_TIME.parseBest(
                        text.replace(' ', 'T'), OffsetDateTime::from, LocalDateTime::from);
                if (parsed instanceof OffsetDateTime offsetTime) {
                    return offsetTime.toString();
                }
                return LocalDateTime.from(parsed).atZone(SCHEDULE_ZONE).toOffsetDateTime().toString();
            } catch (DateTimeParseException ignored) {
                return null;
            }
        }
        return null;
    }

    public record Instance(Integer id, String name, String status, String startTime, String endTime, boolean canStop,
                           Integer workflowVersion, String queuedTime) {
    }

    public record Log(String message, boolean available) {
    }
}
