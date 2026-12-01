package cn.iocoder.yudao.module.dataforge.service.job;

import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import cn.iocoder.yudao.framework.common.exception.ServiceException;
import cn.iocoder.yudao.framework.dolphinscheduler.DolphinSchedulerClient;
import cn.iocoder.yudao.framework.dolphinscheduler.core.DolphinCronSchedule;
import cn.iocoder.yudao.framework.dolphinscheduler.request.QueryWorkflowInstanceListRequest;
import cn.iocoder.yudao.module.dataforge.controller.admin.job.vo.JobModels.ScheduleReq;
import cn.iocoder.yudao.module.dataforge.controller.admin.job.vo.JobModels.TaskResp;
import cn.iocoder.yudao.module.dataforge.dal.dataobject.job.JobRecordDO;
import cn.iocoder.yudao.module.dataforge.dal.dataobject.job.JobTaskDO;
import cn.iocoder.yudao.module.dataforge.dal.mysql.job.JobTaskMapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import jakarta.annotation.Resource;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import static cn.iocoder.yudao.framework.common.exception.util.ServiceExceptionUtil.exception;
import static cn.iocoder.yudao.module.dataforge.enums.ErrorCodeConstants.JOB_CONFIG_INVALID;
import static cn.iocoder.yudao.module.dataforge.enums.ErrorCodeConstants.JOB_CONFLICT;
import static cn.iocoder.yudao.module.dataforge.enums.ErrorCodeConstants.JOB_NOT_EXISTS;
import static cn.iocoder.yudao.module.dataforge.enums.ErrorCodeConstants.JOB_RUNTIME_FAILED;
import static cn.iocoder.yudao.module.dataforge.enums.ErrorCodeConstants.JOB_STATE_INVALID;

/** 按确定的旧周期身份接管。持久意图先于远端变更，确认停用和在途收敛后才提交平台周期。 */
@Service
public class JobScheduleTakeoverService {
    private static final int PAGE_SIZE = 100;
    private static final int MAX_ATTEMPTS = 8;
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final Set<String> LEGACY_TERMINAL = Set.of("SUCCESS", "FORCED_SUCCESS", "FAILURE", "STOP", "KILL");
    // DS 3.4.2 列表只接受单个 stateType。暂停旧实例仍可恢复，也需要阻止接管。
    private static final List<String> LEGACY_UNSETTLED = List.of("SUBMITTED_SUCCESS", "SERIAL_WAIT", "FAILOVER",
            "RUNNING_EXECUTION", "READY_PAUSE", "READY_STOP", "PAUSE");
    private static final String IN_FLIGHT = "旧定义仍有在途实例，等待原父子运行结束";
    private static final String RETRY = "请核对旧 DS 周期和冻结执行配置后，保存同一周期重试或提交关闭";

    @Resource
    private JobTaskMapper jobs;
    @Resource
    private JobQueueCoordinator queue;
    @Resource
    private JobManagedRunService managedRuns;
    @Resource
    private DolphinSchedulerClient ds;
    @Resource
    private TransactionTemplate transaction;

    void request(JobTaskDO observed, ScheduleReq request, Long actor, String snapshot) {
        if (request.getScheduleStatus() == 1 && observed.getStatus() != 1) {
            throw exception(JOB_STATE_INVALID);
        }
        var pending = observed.getScheduleTakeoverJson() == null ? null
                : JSONUtil.parseObj(observed.getScheduleTakeoverJson());
        boolean cancelActivation = pending != null && Objects.equals(pending.getInt("scheduleStatus"), 1)
                && request.getScheduleStatus() == 0;
        Integer scheduleId;
        if (cancelActivation) {
            // 关闭与旧领取者的远端停用同向；即使 DS 暂不可用，也可先撤回尚未提交的平台周期。
            scheduleId = pending.getInt("scheduleId");
        } else {
            var current = legacySchedule(observed);
            scheduleId = current == null ? null : current.id();
        }
        if (request.getScheduleStatus() == 1 && pending == null && !legacyQuiescent(observed)) {
            throw invalid(IN_FLIGHT + "后再接管");
        }
        var intent = new JSONObject().set("scheduleStatus", request.getScheduleStatus())
                .set("cronExpression", request.getCronExpression()).set("actor", actor)
                .set("snapshot", snapshot).set("scheduleId", scheduleId);
        reserve(observed, request, intent, snapshot, cancelActivation);
    }

    private void reserve(JobTaskDO observed, ScheduleReq request, JSONObject intent, String snapshot,
                         boolean cancelActivation) {
        transaction.executeWithoutResult(status -> {
            var job = jobs.selectForUpdate(observed.getId());
            if (job == null) {
                throw exception(JOB_NOT_EXISTS);
            }
            if (!Objects.equals(job.getRevision(), request.getRevision())
                    || !Objects.equals(job.getDsProjectCode(), observed.getDsProjectCode())
                    || !Objects.equals(job.getDsDefinitionCode(), observed.getDsDefinitionCode())
                    || !Objects.equals(job.getScheduleTakeoverJson(), observed.getScheduleTakeoverJson())) {
                throw exception(JOB_CONFLICT);
            }
            if (request.getScheduleStatus() == 1 && (job.getStatus() != 1 || snapshot == null || snapshot.isBlank())) {
                throw exception(JOB_STATE_INVALID);
            }
            var due = now();
            if (job.getScheduleTakeoverJson() != null) {
                if (!cancelActivation && job.getScheduleTakeoverOwner() != null
                        && job.getScheduleTakeoverDueAt().isAfter(due)) {
                    throw invalid("旧 DS 周期正在核验，请刷新状态后重试");
                }
                var pending = JSONUtil.parseObj(job.getScheduleTakeoverJson());
                if (request.getScheduleStatus() == 1 && (!Objects.equals(pending.getInt("scheduleStatus"), 1)
                        || !Objects.equals(pending.getStr("cronExpression"), request.getCronExpression())
                        || !Objects.equals(pending.getLong("actor"), intent.getLong("actor")))) {
                    throw invalid("已有待处理的旧周期接管，请由原操作人重试相同周期，或先提交关闭");
                }
                if (!cancelActivation && job.getScheduleTakeoverDueAt().isAfter(due)) {
                    due = job.getScheduleTakeoverDueAt();
                }
            } else if (!"IDLE".equals(job.getOperationState())) {
                throw exception(JOB_CONFLICT);
            }
            var changed = new JobTaskDO();
            changed.setScheduleTakeoverJson(intent.toString());
            changed.setOperationState("BUSY");
            changed.setUpdater(String.valueOf(intent.getLong("actor")));
            changed.setUpdateTime(now());
            if (jobs.update(changed, Wrappers.<JobTaskDO>lambdaUpdate().eq(JobTaskDO::getId, job.getId())
                    .set(JobTaskDO::getScheduleTakeoverDueAt, due)
                    .set(JobTaskDO::getScheduleTakeoverOwner, null)
                    .set(JobTaskDO::getScheduleTakeoverAttempts, 0)
                    .set(JobTaskDO::getScheduleTakeoverError, null)) != 1) {
                throw exception(JOB_CONFLICT);
            }
        });
    }

    int maintain() {
        int failures = 0;
        var due = jobs.selectList(Wrappers.<JobTaskDO>lambdaQuery().select(JobTaskDO::getId)
                .le(JobTaskDO::getScheduleTakeoverDueAt, now())
                .lt(JobTaskDO::getScheduleTakeoverAttempts, MAX_ATTEMPTS)
                .orderByAsc(JobTaskDO::getScheduleTakeoverDueAt, JobTaskDO::getId).last("LIMIT 1"));
        for (var job : due) {
            try {
                if (!process(job.getId())) {
                    failures++;
                }
            } catch (RuntimeException unavailable) {
                failures++;
            }
        }
        return failures;
    }

    private boolean process(Long id) {
        String owner = UUID.randomUUID().toString();
        var claimedAt = now();
        if (jobs.update(null, Wrappers.<JobTaskDO>lambdaUpdate().eq(JobTaskDO::getId, id)
                .isNotNull(JobTaskDO::getScheduleTakeoverJson)
                .le(JobTaskDO::getScheduleTakeoverDueAt, claimedAt)
                .lt(JobTaskDO::getScheduleTakeoverAttempts, MAX_ATTEMPTS)
                .set(JobTaskDO::getScheduleTakeoverOwner, owner)
                .set(JobTaskDO::getScheduleTakeoverDueAt, claimedAt.plusMinutes(5))) != 1) {
            return true;
        }
        var job = jobs.selectById(id);
        if (job == null || !owner.equals(job.getScheduleTakeoverOwner())) {
            return true;
        }
        String failureReason = "冻结执行配置未通过核验";
        try {
            var intent = JSONUtil.parseObj(job.getScheduleTakeoverJson());
            var request = new ScheduleReq();
            request.setId(job.getId());
            request.setRevision(job.getRevision());
            request.setScheduleStatus(intent.getInt("scheduleStatus"));
            request.setCronExpression(intent.getStr("cronExpression"));
            Long actor = intent.getLong("actor");
            String snapshot = intent.getStr("snapshot");
            boolean enabled = request.getScheduleStatus() == 1;
            if (enabled) {
                if (DolphinCronSchedule.parse(request.getCronExpression()).next(now(), ZONE) == null) {
                    throw invalid("周期没有未来可执行时间");
                }
                var frozen = new JobRecordDO();
                frozen.setJobId(id);
                frozen.setExecutionUserId(actor);
                frozen.setRunSnapshotJson(snapshot);
                managedRuns.validateFrozen(frozen);
            }
            failureReason = "旧 DS 周期或在途状态未确认";
            Integer expectedId = intent.getInt("scheduleId");
            var schedule = checkedBinding(job, expectedId);
            if (schedule != null && schedule.online()) {
                if (enabled && !legacyQuiescent(job)) {
                    retry(id, owner, job.getScheduleTakeoverAttempts(), IN_FLIGHT);
                    return true;
                }
                extendLease(id, owner);
                checked(ds.schedule().offlineSchedule(job.getDsProjectCode(), schedule.id()));
                schedule = checkedBinding(job, expectedId);
                if (schedule != null && schedule.online()) {
                    throw invalid("旧 DS 周期尚未确认停用");
                }
                if (enabled) {
                    // 已进入 DS 调度回调的触发可能稍后才出现实例，留出核对窗口并交给下一轮领取。
                    retry(id, owner, job.getScheduleTakeoverAttempts(), "旧 DS 周期已停用，等待核对最后一批触发");
                    return true;
                }
            }
            if (enabled && !legacyQuiescent(job)) {
                retry(id, owner, job.getScheduleTakeoverAttempts(), IN_FLIGHT);
                return true;
            }
            failureReason = "旧 DS 周期已确认停用，平台周期提交待确认";
            queue.finishScheduleTakeover(request, actor, snapshot, owner, schedule == null ? null : schedule.id());
            return true;
        } catch (RuntimeException failure) {
            int attempts = job.getScheduleTakeoverAttempts() + 1;
            retry(id, owner, attempts, failureReason + (attempts >= MAX_ATTEMPTS
                    ? "。自动重试已暂停，" + RETRY : "，后台将继续重试"));
            return false;
        }
    }

    private void extendLease(Long id, String owner) {
        if (jobs.update(null, leased(id, owner).set(JobTaskDO::getScheduleTakeoverDueAt, now().plusMinutes(5))) != 1) {
            throw exception(JOB_CONFLICT);
        }
    }

    private void retry(Long id, String owner, int attempts, String error) {
        long seconds = Math.min(300L, 30L << Math.min(attempts, MAX_ATTEMPTS));
        jobs.update(null, leased(id, owner).set(JobTaskDO::getScheduleTakeoverOwner, null)
                .set(JobTaskDO::getScheduleTakeoverDueAt, now().plusSeconds(seconds))
                .set(JobTaskDO::getScheduleTakeoverAttempts, attempts)
                .set(JobTaskDO::getScheduleTakeoverError, error));
    }

    private LambdaUpdateWrapper<JobTaskDO> leased(Long id, String owner) {
        return Wrappers.<JobTaskDO>lambdaUpdate().eq(JobTaskDO::getId, id)
                .eq(JobTaskDO::getScheduleTakeoverOwner, owner).gt(JobTaskDO::getScheduleTakeoverDueAt, now());
    }

    void requireManualRunQuiescence(JobTaskDO job) {
        if (job.getDsDefinitionCode() == null) {
            return;
        }
        var schedule = legacySchedule(job);
        if (schedule != null && schedule.online()) {
            throw invalid("旧 DS 周期尚未停用，请先在周期配置中显式关闭或接管");
        }
        if (!legacyQuiescent(job)) {
            throw invalid(IN_FLIGHT + "后再执行");
        }
    }

    private LegacySchedule checkedBinding(JobTaskDO job, Integer expectedId) {
        var actual = legacySchedule(job);
        if (actual != null && !Objects.equals(actual.id(), expectedId)) {
            throw invalid("旧 DS 周期标识已变化，请核对后重新保存");
        }
        return actual;
    }

    private LegacySchedule legacySchedule(JobTaskDO job) {
        if (job.getDsProjectCode() == null || job.getDsDefinitionCode() == null) {
            throw invalid("旧 DS 项目或定义没有有效绑定");
        }
        var data = checked(ds.schedule().queryScheduleListPaging(job.getDsProjectCode(), job.getDsDefinitionCode(),
                null, 1, PAGE_SIZE)).getJSONObject("data");
        var rows = data == null ? null : data.getJSONArray("totalList");
        if (rows == null || rows.size() > 1 || !Objects.equals(data.getInt("total"), rows.size())) {
            throw invalid("旧 DS 周期不可唯一确认");
        }
        if (rows.isEmpty()) {
            return null;
        }
        var row = rows.getJSONObject(0);
        Integer id = row == null ? null : row.getInt("id");
        String state = row == null ? null : row.getStr("releaseState");
        if (id == null || id <= 0 || !Objects.equals(row.getLong("workflowDefinitionCode"), job.getDsDefinitionCode())
                || !("ONLINE".equals(state) || "OFFLINE".equals(state))) {
            throw invalid("旧 DS 周期标识或状态不可确认");
        }
        return new LegacySchedule(id, "ONLINE".equals(state));
    }

    private boolean legacyQuiescent(JobTaskDO job) {
        var data = legacyInstances(job, null, PAGE_SIZE);
        var rows = data.getJSONArray("totalList");
        for (Object raw : rows) {
            if (!(raw instanceof JSONObject row)
                    || !Objects.equals(row.getLong("workflowDefinitionCode"), job.getDsDefinitionCode())
                    || !Objects.equals(row.getLong("projectCode"), job.getDsProjectCode())) {
                throw invalid("旧 DS 实例身份不可确认");
            }
            if (!LEGACY_TERMINAL.contains(row.getStr("state", ""))) {
                return false;
            }
        }
        if (Objects.equals(data.getLong("total"), (long) rows.size())) {
            return true;
        }
        for (String unsettled : LEGACY_UNSETTLED) {
            var result = legacyInstances(job, unsettled, 1);
            if (result.getLong("total") > 0) {
                return false;
            }
        }
        return true;
    }

    private JSONObject legacyInstances(JobTaskDO job, String state, int pageSize) {
        var request = new QueryWorkflowInstanceListRequest().setWorkflowDefinitionCode(job.getDsDefinitionCode())
                .setStateType(state).setPageNo(1).setPageSize(pageSize);
        var result = checked(ds.workflowInstance().queryWorkflowInstanceList(job.getDsProjectCode(), request))
                .getJSONObject("data");
        var rows = result == null ? null : result.getJSONArray("totalList");
        Long total = result == null ? null : result.getLong("total");
        if (rows == null || total == null || rows.size() != Math.min(total, pageSize)) {
            throw invalid("旧 DS 实例查询不完整");
        }
        return result;
    }

    static void fillStatus(JobTaskDO job, TaskResp response) {
        response.setScheduleTakeoverPending(job.getScheduleTakeoverJson() != null);
        if (job.getScheduleTakeoverJson() != null) {
            var intent = JSONUtil.parseObj(job.getScheduleTakeoverJson());
            response.setScheduleTakeoverDesiredStatus(intent.getInt("scheduleStatus"));
            response.setScheduleTakeoverCronExpression(intent.getStr("cronExpression"));
            response.setScheduleTakeoverError(job.getScheduleTakeoverError());
        }
    }

    private static JSONObject checked(JSONObject response) {
        if (response == null || response.getInt("code", -1) != 0) {
            throw exception(JOB_RUNTIME_FAILED);
        }
        return response;
    }

    private static ServiceException invalid(String message) {
        return exception(JOB_CONFIG_INVALID, message);
    }

    private static LocalDateTime now() {
        return LocalDateTime.now(ZONE);
    }

    private record LegacySchedule(Integer id, boolean online) {
    }
}
