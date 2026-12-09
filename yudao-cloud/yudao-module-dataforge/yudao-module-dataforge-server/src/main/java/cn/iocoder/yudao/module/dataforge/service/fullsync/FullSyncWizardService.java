package cn.iocoder.yudao.module.dataforge.service.fullsync;

import cn.hutool.core.util.StrUtil;
import cn.iocoder.yudao.framework.common.exception.ServiceException;
import cn.iocoder.yudao.framework.common.util.json.JsonUtils;
import cn.iocoder.yudao.framework.common.util.object.BeanUtils;
import cn.iocoder.yudao.framework.dolphinscheduler.core.DolphinCronSchedule;
import cn.iocoder.yudao.framework.common.pojo.PageResult;
import cn.iocoder.yudao.framework.mybatis.core.query.LambdaQueryWrapperX;
import cn.iocoder.yudao.module.dataforge.controller.admin.fullsync.vo.*;
import cn.iocoder.yudao.module.dataforge.dal.dataobject.fullsync.FullSyncWizardDO;
import cn.iocoder.yudao.module.dataforge.dal.mysql.fullsync.FullSyncWizardMapper;
import cn.iocoder.yudao.module.dataforge.service.access.config.AccessNameMapping;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.validation.annotation.Validated;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import static cn.iocoder.yudao.framework.common.exception.util.ServiceExceptionUtil.exception;
import static cn.iocoder.yudao.module.dataforge.enums.ErrorCodeConstants.*;

/**
 * 整库同步四步向导服务。
 *
 * <p>草稿与 DolphinScheduler 的发布、周期调度、人工执行和实时同步启停分别维护，异步提交结果未知时保留记录供对账。</p>
 *
 * <p>运行统一由 DolphinScheduler 调度 SeaTunnel Zeta：手动和周期任务每次运行一个批实例；
 * 实时同步由一个常驻的 DS 实例守护 Zeta 上的 CDC 作业，实例在即作业在。</p>
 */
@Slf4j
@Service
@Validated
public class FullSyncWizardService {

    /** 唯一的执行模式：由 DolphinScheduler 调度 SeaTunnel Zeta。 */
    public static final String EXECUTION_MODE_DOLPHIN_SEATUNNEL = "DOLPHIN_SEATUNNEL";

    public static final String STATUS_DRAFT = "DRAFT";
    public static final String STATUS_SUBMITTING = "SUBMITTING";
    public static final String STATUS_SUBMITTED = "SUBMITTED";
    public static final String STATUS_FAILED = "FAILED";
    public static final String STATUS_UNKNOWN = "UNKNOWN";

    /** Zeta 作业编号 = 任务编号 × 1000000 + 启动序号；平台、Worker 启动器和运维文档使用同一公式。 */
    private static final long STREAM_JOB_ID_SPAN = 1_000_000L;
    private static final int MAX_STREAM_RUN = 999_999;
    /** PostgreSQL 来源的复制槽和发布名前缀，后接任务编号；与 Worker 启动器保持一致。 */
    private static final String STREAM_NAME_PREFIX = "dh_full_sync_";
    /** DS 可能稍晚才反映刚收到的请求；失败后超过这段时间，远端的状态才算这次操作的最终结果。 */
    private static final Duration OUTCOME_GRACE = Duration.ofMinutes(2);
    /** 停在「提交中」超过这段时间，说明处理它的请求已经中断，可以按远端状态核对。 */
    private static final Duration STALE_SUBMISSION = Duration.ofMinutes(10);
    /** 这些操作没有生效时不影响任务的其他状态，核对时直接记下 DS 上的现状。 */
    private static final Set<String> ADOPTS_REMOTE_STATE = Set.of("OFFLINE", "SCHEDULE_ON", "SCHEDULE_OFF");

    @Resource
    private FullSyncWizardMapper mapper;

    @Resource
    private FullSyncDsRuntime runtime;

    @Resource
    private FullSyncPlanCompiler planCompiler;

    @Resource
    private FullSyncCdcPrecheck cdcPrecheck;

    @Resource
    private TransactionTemplate transactionTemplate;

    /** 具有查询权限的用户可查看平台范围内的配置；不触发源端访问或执行。 */
    public PageResult<FullSyncWizardRespVO> page(FullSyncWizardPageReqVO req) {
        var query = new LambdaQueryWrapperX<FullSyncWizardDO>()
                .apply(StrUtil.isNotBlank(req.getTaskName()),
                        "position(lower({0}) in lower(config_json ->> 'taskName')) > 0", req.getTaskName())
                .apply(req.getSourceDatabaseId() != null,
                        "config_json ->> 'sourceDatabaseId' = {0}", Objects.toString(req.getSourceDatabaseId(), ""))
                .apply(req.getTargetDatabaseId() != null,
                        "config_json ->> 'targetDatabaseId' = {0}", Objects.toString(req.getTargetDatabaseId(), ""))
                .orderByDesc(FullSyncWizardDO::getId);
        PageResult<FullSyncWizardDO> result = mapper.selectPage(req, query);
        return new PageResult<>(result.getList().stream().map(row -> toResp(row, List.of())).toList(),
                result.getTotal());
    }

    /**
     * 删除仅限未提交执行的草稿，使用与步骤保存相同的行锁避免并发提交。
     *
     * <p>发布过又取消发布的草稿，在调度器上还留着已下线的工作流和调度。本地删除提交之后顺带清理：
     * 清理不成功不影响删除，只在日志里留下工作流编号供运维手工处理，调度器的调用也不占着行锁。</p>
     */
    public void delete(Long id, Long expectedRevision) {
        FullSyncWizardDO removed = transactionTemplate.execute(status -> {
            FullSyncWizardDO wizard = requireForUpdate(id);
            if (expectedRevision == null || !Objects.equals(expectedRevision, wizard.getRevision())) {
                throw exception(FULL_SYNC_WIZARD_REVISION_CONFLICT);
            }
            if (!STATUS_DRAFT.equals(wizard.getStatus()) && !STATUS_FAILED.equals(wizard.getStatus())) {
                throw exception(FULL_SYNC_WIZARD_STATE_INVALID);
            }
            mapper.deleteById(id);
            return wizard;
        });
        if (removed == null || removed.getDsProjectCode() == null || removed.getDsWorkflowCode() == null) {
            return;
        }
        try {
            runtime.remove(removed);
        } catch (RuntimeException failure) {
            log.warn("[fullsync] 任务已删除，调度器上的工作流未能清理 wizard={} project={} workflow={} reason={}",
                    id, removed.getDsProjectCode(), removed.getDsWorkflowCode(), reason(failure));
        }
    }

    /** 创建第 1 步草稿，不触发数据源访问或调度器提交。 */
    public FullSyncWizardRespVO create(FullSyncWizardSaveReqVO req) {
        FullSyncWizardConfigVO config = requestConfig(req.getConfig());
        validateStep(config, 1);
        FullSyncWizardDO wizard = new FullSyncWizardDO();
        wizard.setCurrentStep(1);
        wizard.setRevision(1L);
        wizard.setStatus(STATUS_DRAFT);
        wizard.setExecutionMode(config.getExecutionMode());
        wizard.setConfigJson(JsonUtils.toJsonString(config));
        mapper.insert(wizard);
        return toResp(wizard, List.of());
    }

    /** 保存任意步骤。步骤保存只做本地配置与元数据检查，不提交 DS。 */
    @Transactional(rollbackFor = Exception.class)
    public FullSyncWizardRespVO saveStep(Long id, FullSyncWizardSaveReqVO req) {
        FullSyncWizardDO old = requireForUpdate(id);
        checkCommandRevision(old, req.getExpectedRevision());
        if (!STATUS_DRAFT.equals(old.getStatus()) && !STATUS_FAILED.equals(old.getStatus())) {
            throw exception(FULL_SYNC_WIZARD_STATE_INVALID);
        }
        FullSyncWizardConfigVO config = requestConfig(req.getConfig());
        if (old.getDsWorkflowCode() != null) {
            var prior = parseConfig(old);
            if (Objects.equals(prior.getTargetDatabaseId(), config.getTargetDatabaseId())) {
                config.setNativeCreateTargets(prior.getNativeCreateTargets());
            }
        }
        validateStep(config, req.getStep());
        FullSyncWizardDO update = new FullSyncWizardDO();
        update.setId(id);
        update.setCurrentStep(Math.max(old.getCurrentStep() == null ? 1 : old.getCurrentStep(), req.getStep()));
        update.setRevision(old.getRevision() + 1);
        update.setStatus(STATUS_DRAFT);
        update.setExecutionMode(config.getExecutionMode());
        update.setConfigJson(JsonUtils.toJsonString(config));
        mapper.updateById(update);
        return toResp(require(id), List.of());
    }

    /** 查询向导状态与已保存配置。 */
    public FullSyncWizardRespVO get(Long id) {
        return toResp(require(id), List.of());
    }

    /** 返回四步向导校验结果，不修改草稿。 */
    public FullSyncWizardValidateRespVO validate(Long id) {
        FullSyncWizardDO wizard = require(id);
        FullSyncWizardConfigVO config = parseConfig(wizard);
        List<String> messages = new ArrayList<>();
        List<String> notices = new ArrayList<>();
        try {
            validateStep(config, 4);
            var plan = planCompiler.compile(id, config);
            if ("IGNORE".equals(config.getDirtyDataStrategy())) {
                notices.add("仅跳过 Doris Stream Load 拒绝的行，符合条件的行仍写入目标表。来源读取或连接失败时按表级错误策略处理。");
            }
            if (plan.realtime()) {
                var precheck = cdcPrecheck.check(config);
                messages.addAll(precheck.problems());
                notices.addAll(precheck.notices());
            }
        } catch (ServiceException ex) {
            // 多张表未通过核对时，编译器把每张表的结论附在汇总异常上。
            if (ex.getSuppressed().length == 0) {
                messages.add(ex.getMessage());
            }
            for (Throwable table : ex.getSuppressed()) {
                messages.add(table.getMessage());
            }
        } catch (IllegalArgumentException ex) {
            log.warn("[fullsync] 校验未通过 wizard={} causes={}", id, kinds(ex));
            messages.add("同步参数或受管数据源绑定无法通过校验");
        } catch (RuntimeException ex) {
            log.warn("[fullsync] 校验无法完成 wizard={} causes={}", id, kinds(ex));
            messages.add("无法核对表结构或同步运行配置");
        }
        FullSyncWizardValidateRespVO result = new FullSyncWizardValidateRespVO();
        result.setValid(messages.isEmpty());
        result.setCurrentStep(wizard.getCurrentStep());
        result.setMessages(messages);
        result.setNotices(notices);
        result.setSelectedTableCount(config.getSourceSelectedTables() == null ? 0 : config.getSourceSelectedTables().size());
        result.setExecutionMode(config.getExecutionMode());
        return result;
    }

    /** 发布经验证的整库同步定义。运行和启用周期调度使用独立入口。 */
    public FullSyncWizardRespVO submit(Long id, FullSyncWizardSubmitReqVO req) {
        Long expected = req == null ? null : req.getExpectedRevision();
        if (req != null && Boolean.TRUE.equals(req.getTrigger())) {
            throw exception(FULL_SYNC_WIZARD_STEP_INVALID, "请先发布任务，再使用人工执行入口");
        }
        var current = require(id);
        checkCommandRevision(current, expected);
        var config = parseConfig(current);
        validateStep(config, 4);
        var plan = compile(id, config);
        boolean reviseDefinition = STATUS_DRAFT.equals(current.getStatus()) && current.getDsWorkflowCode() != null;
        if (reviseDefinition) {
            if (!Objects.equals(current.getDsProjectCode(), plan.projectCode())) {
                throw exception(FULL_SYNC_WIZARD_STEP_INVALID, "原工作流属于其他调度项目，请核对项目配置");
            }
            requireInactive(current);
            if (runtime.online(current)) {
                throw exception(FULL_SYNC_WIZARD_STEP_INVALID, "原工作流已在调度器上线，请先核对发布状态");
            }
        } else if (current.getDsWorkflowCode() != null) {
            requireFrozenPlan(current, config, plan);
            if (STATUS_SUBMITTED.equals(current.getStatus()) && config.getTaskStatus() == 1) {
                return toResp(current, List.of());
            }
        }
        requireCdcReady(plan, config);
        config.setNativePlanFingerprint(plan.fingerprint());
        boolean newCheckpointRequired = reviseDefinition && plan.realtime()
                && current.getStreamRunNo() != null && current.getStreamRunNo() > 0
                && !runtime.matchesWorkflowPlan(current, config);
        var prepared = transactionTemplate.execute(status -> {
            var row = begin(id, expected, reviseDefinition ? "REVISE" : "PUBLISH", STATUS_DRAFT, STATUS_SUBMITTED);
            if (newCheckpointRequired) row.setStreamBaseRunNo(0);
            config.setNativePlanRepeatable(plan.repeatable());
            config.setNativeCreateTargets(plan.createTargets().isEmpty() ? null : plan.createTargets());
            config.setTaskStatus(0);
            config.setScheduleEnabled(false);
            row.setConfigJson(JsonUtils.toJsonString(config));
            row.setDsProjectCode(plan.projectCode());
            row.setDsWorkerGroup(plan.workerGroup());
            row.setDsTenantCode(plan.executionUser());
            mapper.updateById(row);
            return row;
        });
        try {
            if (prepared.getDsWorkflowCode() == null) {
                prepared.setDsWorkflowCode(runtime.createWorkflow(prepared, config, plan.nodes(), plan.environmentCode()));
                persistRemoteReferences(prepared);
            } else if (reviseDefinition) {
                runtime.updateWorkflow(prepared, config, plan.nodes(), plan.environmentCode());
            }
            runtime.release(prepared, true);
            if (!runtime.online(prepared)) {
                throw new FullSyncDsRuntime.Unconfirmed("DS 尚未确认工作流上线");
            }
            config.setTaskStatus(1);
            complete(prepared, config, STATUS_SUBMITTING);
        } catch (RuntimeException failure) {
            throw uncertain(prepared, failure);
        }
        return get(id);
    }

    public FullSyncWizardRespVO schedule(Long id, FullSyncWizardCommandReqVO request) {
        if (request.getEnabled() == null) {
            throw exception(FULL_SYNC_WIZARD_STEP_INVALID, "请选择是否启用周期调度");
        }
        boolean enable = request.getEnabled();
        var current = require(id);
        var config = controlConfig(current, request);
        if (!"CRON".equals(config.getExecutionMethod())) {
            throw exception(FULL_SYNC_WIZARD_STATE_INVALID);
        }
        Long environment = runtime.environmentCode(config.getEngine());
        if (enable) {
            var plan = compile(id, config);
            requireFrozenPlan(current, config, plan);
            verifyOnline(current);
            environment = plan.environmentCode();
        }
        // 只读核对放在登记操作之前：读不到 DS 时任务保持原状，不会留下待核对的记录。
        var existing = scheduleOf(current);
        var prepared = prepareControl(id, request, enable ? "SCHEDULE_ON" : "SCHEDULE_OFF");
        try {
            Integer scheduleId = existing.id();
            if (enable && scheduleId == null) {
                scheduleId = runtime.createSchedule(prepared, config, environment);
            } else if (enable && !existing.online()) {
                runtime.updateSchedule(prepared, scheduleId, config, environment);
            }
            if (scheduleId != null) {
                prepared.setDsScheduleId(scheduleId);
                persistRemoteReferences(prepared);
                if (existing.online() != enable) {
                    runtime.setSchedule(prepared, scheduleId, enable);
                }
            }
            if (runtime.findSchedule(prepared).online() != enable) {
                throw new FullSyncDsRuntime.Unconfirmed("DS 尚未确认调度状态");
            }
            config.setScheduleEnabled(enable);
            complete(prepared, config, STATUS_SUBMITTING);
        } catch (RuntimeException failure) {
            throw uncertain(prepared, failure);
        }
        return get(id);
    }

    public FullSyncWizardRespVO run(Long id, FullSyncWizardCommandReqVO request) {
        var current = require(id);
        var config = controlConfig(current, request);
        if (realtime(config)) {
            throw exception(FULL_SYNC_WIZARD_STEP_INVALID, "实时同步没有单次执行，请使用启动和停止");
        }
        var plan = compile(id, config);
        requireFrozenPlan(current, config, plan);
        if (!plan.repeatable() && current.getDsInstanceId() != null) {
            requireRerunnable(current, request);
        }
        verifyOnline(current);
        var prepared = prepareControl(id, request, "RUN");
        try {
            prepared.setDsInstanceId(runtime.trigger(prepared, config, plan.environmentCode()));
            persistRemoteReferences(prepared);
            complete(prepared, config, STATUS_SUBMITTING);
        } catch (RuntimeException failure) {
            throw uncertain(prepared, failure);
        }
        return get(id);
    }

    /**
     * 手动任务只做一次全量追加，执行过之后是否还能再执行取决于上一次的结局。
     *
     * <p>成功或还没结束时不能再执行；失败或被停止后可以整体重新执行，但上一次已经写入的数据不会被清理，
     * 重新执行会把全部表再追加一遍，所以要求调用方明确确认。</p>
     */
    private void requireRerunnable(FullSyncWizardDO row, FullSyncWizardCommandReqVO request) {
        FullSyncDsRuntime.LastRun last;
        try {
            last = runtime.lastRun(row, row.getDsInstanceId());
        } catch (RuntimeException failure) {
            log.warn("[fullsync] 无法核对上一次执行的实例 wizard={} instance={} reason={}",
                    row.getId(), row.getDsInstanceId(), reason(failure));
            throw exception(FULL_SYNC_WIZARD_DS_CONTROL_FAILED, "无法核对上一次执行的实例状态");
        }
        if (last == FullSyncDsRuntime.LastRun.SUCCEEDED) {
            throw exception(FULL_SYNC_WIZARD_STEP_INVALID, "手动任务只做一次全量追加，上一次执行已经成功；如需再次同步请新建任务");
        }
        if (last == FullSyncDsRuntime.LastRun.ACTIVE) {
            throw exception(FULL_SYNC_WIZARD_STEP_INVALID, "上一次执行尚未结束，请在同步实例中查看进度");
        }
        if (!Boolean.TRUE.equals(request.getRerun())) {
            throw exception(FULL_SYNC_WIZARD_STEP_INVALID,
                    "上一次执行没有成功；重新执行会把全部表再追加一遍，请先清理目标表中已写入的数据，再确认重新执行");
        }
    }

    /**
     * 启动或停止实时同步。
     *
     * <p>启动会触发一个 DS 实例，实例里的启动器向 Zeta 提交 CDC 作业并守护它；停止则停掉该实例，
     * 启动器收到信号后停止 Zeta 作业。是否在运行以 DS 的活动实例为准，开关只记录期望状态，
     * 所以作业自行失败后可以直接再次启动，从最近的断点续跑。</p>
     */
    public FullSyncWizardRespVO stream(Long id, FullSyncWizardCommandReqVO request) {
        if (request.getEnabled() == null) {
            throw exception(FULL_SYNC_WIZARD_STEP_INVALID, "请选择启动还是停止实时同步");
        }
        var current = require(id);
        var config = controlConfig(current, request);
        if (!realtime(config)) {
            throw exception(FULL_SYNC_WIZARD_STATE_INVALID);
        }
        return request.getEnabled() ? startStream(id, current, config, request) : stopStream(id, config, request);
    }

    private FullSyncWizardRespVO startStream(Long id, FullSyncWizardDO current, FullSyncWizardConfigVO config,
                                             FullSyncWizardCommandReqVO request) {
        var plan = compile(id, config);
        requireFrozenPlan(current, config, plan);
        verifyOnline(current);
        requireCdcReady(plan, config);
        if (!activeInstances(current).isEmpty()) {
            throw exception(FULL_SYNC_WIZARD_STEP_INVALID, "实时同步已在运行或正在停止，请刷新后查看");
        }
        boolean reset = Boolean.TRUE.equals(request.getReset());
        if (!reset && current.getStreamRunNo() != null && current.getStreamRunNo() > 0
                && Integer.valueOf(0).equals(current.getStreamBaseRunNo())) {
            throw exception(FULL_SYNC_WIZARD_STEP_INVALID, "实时同步配置已变更，请在更多菜单选择「重新同步」以使用新的断点");
        }
        var prepared = transactionTemplate.execute(status -> {
            var row = begin(id, request.getExpectedRevision(), "STREAM_ON", STATUS_SUBMITTED);
            int run = (row.getStreamRunNo() == null ? 0 : row.getStreamRunNo()) + 1;
            if (run > MAX_STREAM_RUN) {
                throw exception(FULL_SYNC_WIZARD_STEP_INVALID, "该任务的启动次数已达上限，请新建任务");
            }
            // 启动序号不复用，保证每次启动对应唯一的 Zeta 作业编号；重新同步从本次序号另起一条断点链。
            row.setStreamRunNo(run);
            if (reset || row.getStreamBaseRunNo() == null || row.getStreamBaseRunNo() == 0) {
                row.setStreamBaseRunNo(run);
            }
            mapper.updateById(row);
            return row;
        });
        try {
            prepared.setDsInstanceId(runtime.trigger(prepared, config, plan.environmentCode(), Map.of(
                    FullSyncDsRuntime.STREAM_RUN_PARAM, prepared.getStreamRunNo(),
                    FullSyncDsRuntime.STREAM_BASE_PARAM, prepared.getStreamBaseRunNo())));
            persistRemoteReferences(prepared);
            config.setScheduleEnabled(true);
            complete(prepared, config, STATUS_SUBMITTING);
        } catch (RuntimeException failure) {
            throw uncertain(prepared, failure);
        }
        return get(id);
    }

    private FullSyncWizardRespVO stopStream(Long id, FullSyncWizardConfigVO config,
                                            FullSyncWizardCommandReqVO request) {
        var prepared = prepareControl(id, request, "STREAM_OFF");
        try {
            for (var instance : runtime.activeInstances(prepared)) {
                if (!instance.stopping()) {
                    runtime.stop(prepared, instance.id());
                }
            }
            config.setScheduleEnabled(false);
            complete(prepared, config, STATUS_SUBMITTING);
        } catch (RuntimeException failure) {
            throw uncertain(prepared, failure);
        }
        return get(id);
    }

    public FullSyncWizardRespVO offline(Long id, FullSyncWizardCommandReqVO request) {
        var current = require(id);
        var config = controlConfig(current, request);
        boolean realtime = realtime(config);
        if (Boolean.TRUE.equals(config.getScheduleEnabled())) {
            throw exception(FULL_SYNC_WIZARD_STEP_INVALID,
                    realtime ? "请先停止实时同步，再下线工作流" : "请先停用周期调度，再下线工作流");
        }
        if (realtime && !activeInstances(current).isEmpty()) {
            throw exception(FULL_SYNC_WIZARD_STEP_INVALID, "实时同步仍在运行或正在停止，请稍后再下线");
        }
        if (scheduleOf(current).online()) {
            throw exception(FULL_SYNC_WIZARD_STEP_INVALID, "DolphinScheduler 上的周期调度仍在运行，请先停用周期调度");
        }
        var prepared = prepareControl(id, request, "OFFLINE");
        try {
            runtime.release(prepared, false);
            if (runtime.online(prepared)) {
                throw new FullSyncDsRuntime.Unconfirmed("DS 尚未确认工作流下线");
            }
            config.setTaskStatus(0);
            complete(prepared, config, STATUS_SUBMITTING);
        } catch (RuntimeException failure) {
            throw uncertain(prepared, failure);
        }
        return get(id);
    }

    public FullSyncWizardRespVO unpublish(Long id, FullSyncWizardCommandReqVO request) {
        var current = require(id);
        checkCommandRevision(current, request.getExpectedRevision());
        if (!STATUS_SUBMITTED.equals(current.getStatus()) || current.getDsWorkflowCode() == null) {
            throw exception(FULL_SYNC_WIZARD_STATE_INVALID);
        }
        var config = parseConfig(current);
        if (Boolean.TRUE.equals(config.getScheduleEnabled())) {
            throw exception(FULL_SYNC_WIZARD_STEP_INVALID, realtime(config)
                    ? "请先停止实时同步，再取消发布" : "请先关闭周期调度，再取消发布");
        }
        requireInactive(current);
        var prepared = prepareControl(id, request, "UNPUBLISH");
        try {
            if (runtime.online(prepared)) {
                runtime.release(prepared, false);
            }
            if (runtime.online(prepared)) {
                throw new FullSyncDsRuntime.Unconfirmed("DS 尚未确认取消发布");
            }
            requireInactive(prepared);
            completeAsDraft(prepared, config, STATUS_SUBMITTING);
        } catch (RuntimeException failure) {
            throw uncertain(prepared, failure);
        }
        return get(id);
    }

    private void requireInactive(FullSyncWizardDO row) {
        if (scheduleOf(row).online()) {
            throw exception(FULL_SYNC_WIZARD_STEP_INVALID, "请先关闭该工作流的周期调度");
        }
        if (!activeInstances(row).isEmpty()) {
            throw exception(FULL_SYNC_WIZARD_STEP_INVALID, "还有未结束的同步实例，请在实例结束后重试");
        }
    }

    /** 以远端真实工作流、调度记录及唯一启动参数处理未知回执，不重新执行写操作。 */
    public FullSyncWizardRespVO reconcile(Long id, FullSyncWizardCommandReqVO request) {
        var row = require(id);
        checkCommandRevision(row, request.getExpectedRevision());
        if (!reconcilable(row)) {
            throw exception(FULL_SYNC_WIZARD_STATE_INVALID);
        }
        try {
            settle(row, parseConfig(row), elapsed(row, OUTCOME_GRACE));
        } catch (ServiceException explained) {
            throw explained;
        } catch (RuntimeException failure) {
            log.warn("[fullsync] 核对结果失败 wizard={} request={} reason={}",
                    id, row.getSubmitRequestId(), reason(failure));
            throw exception(FULL_SYNC_WIZARD_DS_CONTROL_FAILED, "结果仍待核对，系统未再次提交执行");
        }
        return get(id);
    }

    /** 结果待核对，或停在「提交中」太久、处理它的请求已经中断。 */
    private static boolean reconcilable(FullSyncWizardDO row) {
        return STATUS_UNKNOWN.equals(row.getStatus())
                || STATUS_SUBMITTING.equals(row.getStatus()) && elapsed(row, STALE_SUBMISSION);
    }

    private static boolean elapsed(FullSyncWizardDO row, Duration duration) {
        return row.getUpdateTime() != null && row.getUpdateTime().isBefore(LocalDateTime.now().minus(duration));
    }

    /**
     * 按 DS 上的真实状态落定一次结果未知的操作，不重新执行写操作。
     *
     * @param conclusive DS 上的状态是否已是这次操作的最终结果：DS 明确拒绝了请求，或等待期已过。
     *                   为 false 时请求可能还在路上，只接受「已经生效」，其余情况继续等待
     */
    private void settle(FullSyncWizardDO row, FullSyncWizardConfigVO config, boolean conclusive) {
        String action = StrUtil.subBefore(row.getSubmitRequestId(), ':', false);
        if (row.getDsWorkflowCode() == null && "PUBLISH".equals(action)) {
            row.setDsWorkflowCode(runtime.findCreatedWorkflow(row, config));
            if (row.getDsWorkflowCode() == null && conclusive) {
                // 工作流没有建出来，回到发布前的草稿。
                completeAsDraft(row, config, row.getStatus());
                return;
            }
        }
        if (row.getDsWorkflowCode() == null) {
            throw pending();
        }
        if ("RUN".equals(action) || "STREAM_ON".equals(action)) {
            Integer instanceId = runtime.findTriggeredInstance(row);
            if (instanceId != null) {
                row.setDsInstanceId(instanceId);
            } else if (!conclusive) {
                // 刚触发时实例可能还查不到。
                throw pending();
            }
            // 确定查不到实例，说明这次触发没有生效：批任务保留上一次的实例；
            // 实时同步下次启动换新的序号，断点链不受影响。
        }
        boolean online = runtime.online(row);
        if (!online && ("UNPUBLISH".equals(action) || "REVISE".equals(action)
                || "PUBLISH".equals(action) && conclusive)) {
            requireInactive(row);
            completeAsDraft(row, config, row.getStatus());
            return;
        }
        if ("REVISE".equals(action) && !runtime.matchesWorkflowPlan(row, config)) {
            throw exception(FULL_SYNC_WIZARD_DS_CONTROL_FAILED,
                    "DolphinScheduler 上线的不是当前配置，请先在调度器将该工作流下线，再核对结果");
        }
        boolean active;
        if (realtime(config)) {
            // 实时任务没有 DS 定时调度，是否在运行只看有没有未进入停止流程的活动实例。
            active = runtime.activeInstances(row).stream().anyMatch(instance -> !instance.stopping());
        } else {
            var schedule = runtime.findSchedule(row);
            row.setDsScheduleId(schedule.id());
            active = schedule.online();
        }
        if (!knownOutcome(action, online, active) && !(conclusive && ADOPTS_REMOTE_STATE.contains(action))) {
            throw pending();
        }
        config.setTaskStatus(online ? 1 : 0);
        config.setScheduleEnabled(active);
        complete(row, config, row.getStatus());
    }

    private static ServiceException pending() {
        return exception(FULL_SYNC_WIZARD_DS_CONTROL_FAILED, "调度器尚未确认这次操作的结果，请稍后再核对；超过 "
                + OUTCOME_GRACE.toMinutes() + " 分钟仍未生效时，任务会按调度器的当前状态恢复");
    }

    private boolean knownOutcome(String action, boolean online, boolean scheduleOnline) {
        return switch (action) {
            case "PUBLISH", "REVISE", "UNPUBLISH" -> online;
            case "OFFLINE" -> !online && !scheduleOnline;
            case "SCHEDULE_ON" -> online && scheduleOnline;
            case "SCHEDULE_OFF" -> !scheduleOnline;
            // 实时同步的启停以远端实例的真实状态为准，核对只负责把它记下来。
            case "RUN", "STREAM_ON", "STREAM_OFF" -> true;
            default -> false;
        };
    }

    private FullSyncWizardConfigVO controlConfig(FullSyncWizardDO row, FullSyncWizardCommandReqVO request) {
        checkCommandRevision(row, request.getExpectedRevision());
        var config = parseConfig(row);
        if (!STATUS_SUBMITTED.equals(row.getStatus()) || row.getDsWorkflowCode() == null
                || row.getDsProjectCode() == null || config.getTaskStatus() != 1) {
            throw exception(FULL_SYNC_WIZARD_STATE_INVALID);
        }
        return config;
    }

    private FullSyncWizardDO prepareControl(Long id, FullSyncWizardCommandReqVO request, String action) {
        return transactionTemplate.execute(status -> {
            var row = begin(id, request.getExpectedRevision(), action, STATUS_SUBMITTED);
            mapper.updateById(row);
            return row;
        });
    }

    private FullSyncWizardDO begin(Long id, Long expected, String action, String... statuses) {
        var row = requireForUpdate(id);
        checkCommandRevision(row, expected);
        if (!List.of(statuses).contains(row.getStatus())) {
            throw exception(FULL_SYNC_WIZARD_STATE_INVALID);
        }
        row.setStatus(STATUS_SUBMITTING);
        row.setRevision(row.getRevision() + 1);
        row.setSubmitRequestId(action + ":" + UUID.randomUUID());
        row.setLastError(null);
        // 读出的行带着旧的更新时间，自动填充不会覆盖它；等待期和「提交中」超时都以这里记下的时间为准。
        row.setUpdateTime(LocalDateTime.now());
        return row;
    }

    private FullSyncPlanCompiler.Plan compile(Long id, FullSyncWizardConfigVO config) {
        try {
            return planCompiler.compile(id, config);
        } catch (IllegalArgumentException invalid) {
            throw exception(FULL_SYNC_WIZARD_STEP_INVALID, "同步参数或受管数据源绑定无法通过校验");
        }
    }

    private void verifyOnline(FullSyncWizardDO row) {
        boolean online;
        try {
            online = runtime.online(row);
        } catch (RuntimeException failure) {
            log.warn("[fullsync] 无法核对工作流发布状态 wizard={} reason={}", row.getId(), reason(failure));
            throw exception(FULL_SYNC_WIZARD_DS_CONTROL_FAILED, "无法核对 DolphinScheduler 工作流发布状态");
        }
        if (!online) {
            throw exception(FULL_SYNC_WIZARD_DS_CONTROL_FAILED, "DolphinScheduler 工作流当前未上线");
        }
    }

    /** 实时同步发布和启动前拦截来源库缺失的 CDC 前置条件；访问来源库在行锁事务之外进行。 */
    private void requireCdcReady(FullSyncPlanCompiler.Plan plan, FullSyncWizardConfigVO config) {
        if (!plan.realtime()) {
            return;
        }
        FullSyncCdcPrecheck.Result result;
        try {
            result = cdcPrecheck.check(config);
        } catch (ServiceException known) {
            throw known;
        } catch (RuntimeException failure) {
            log.warn("[fullsync] 无法核对来源库的 CDC 前置条件 source={} causes={}",
                    config.getSourceDatabaseId(), kinds(failure));
            throw exception(FULL_SYNC_WIZARD_STEP_INVALID, "无法核对来源库的 CDC 前置条件");
        }
        if (!result.problems().isEmpty()) {
            throw exception(FULL_SYNC_WIZARD_STEP_INVALID, String.join("；", result.problems()));
        }
    }

    private FullSyncDsRuntime.Schedule scheduleOf(FullSyncWizardDO row) {
        try {
            return runtime.findSchedule(row);
        } catch (RuntimeException failure) {
            log.warn("[fullsync] 无法核对调度状态 wizard={} reason={}", row.getId(), reason(failure));
            throw exception(FULL_SYNC_WIZARD_DS_CONTROL_FAILED, "无法核对 DolphinScheduler 调度状态");
        }
    }

    private List<FullSyncDsRuntime.ActiveInstance> activeInstances(FullSyncWizardDO row) {
        try {
            return runtime.activeInstances(row);
        } catch (RuntimeException failure) {
            log.warn("[fullsync] 无法核对实例状态 wizard={} reason={}", row.getId(), reason(failure));
            throw exception(FULL_SYNC_WIZARD_DS_CONTROL_FAILED, "无法核对 DolphinScheduler 实例状态");
        }
    }

    private static boolean realtime(FullSyncWizardConfigVO config) {
        return FullSyncPlanCompiler.METHOD_REALTIME.equals(config.getExecutionMethod());
    }

    private void requireFrozenPlan(FullSyncWizardDO row, FullSyncWizardConfigVO config, FullSyncPlanCompiler.Plan plan) {
        if (!plan.frozenAs(config.getNativePlanFingerprint())
                || !Objects.equals(row.getDsProjectCode(), plan.projectCode())
                || !Objects.equals(row.getDsWorkerGroup(), plan.workerGroup())
                || !Objects.equals(row.getDsTenantCode(), plan.executionUser())) {
            // 不需要新建任务：取消发布会回到草稿，重新发布时按当前的表结构和运行环境冻结新的计划。
            throw exception(FULL_SYNC_WIZARD_STEP_INVALID, realtime(config)
                    ? "表结构或运行环境与发布时不一致，请停止实时同步并取消发布，重新发布后在更多菜单选择「重新同步」"
                    : "表结构或运行环境与发布时不一致，请取消发布后重新发布");
        }
    }

    private FullSyncWizardConfigVO requestConfig(FullSyncWizardConfigVO config) {
        if (config.getExecutionMode() != null && !EXECUTION_MODE_DOLPHIN_SEATUNNEL.equals(config.getExecutionMode())) {
            throw exception(FULL_SYNC_WIZARD_EXECUTION_MODE_INVALID, config.getExecutionMode());
        }
        if (!FullSyncProductCatalog.ENGINE.equals(config.getEngine())) {
            throw exception(FULL_SYNC_WIZARD_STEP_INVALID, "整库同步统一由 DolphinScheduler 调度 SeaTunnel Zeta 执行，请选择 SeaTunnel 引擎");
        }
        clearExternalInputs(config);
        config.setTaskStatus(0);
        config.setScheduleEnabled(false);
        return normalize(config);
    }

    private static void clearExternalInputs(FullSyncWizardConfigVO config) {
        config.setNativeCreateTargets(null);
        config.setNativePlanFingerprint(null);
        config.setNativePlanRepeatable(null);
        config.setSeatunnelConfig(null);
        config.setApiMappings(null);
    }

    private FullSyncWizardConfigVO normalize(FullSyncWizardConfigVO config) {
        config.setExecutionMode(EXECUTION_MODE_DOLPHIN_SEATUNNEL);
        config.setEngineType(1);
        config.setSourceType(config.getSourceType() == null ? 1 : config.getSourceType());
        config.setTaskType(config.getTaskType() == null ? 2 : config.getTaskType());
        config.setIncludeOrExclude(config.getIncludeOrExclude() == null ? 1 : config.getIncludeOrExclude());
        config.setTargetDistributedKeys(config.getTargetDistributedKeys() == null ? List.of()
                : config.getTargetDistributedKeys());
        if (realtime(config)) {
            // 实时任务只有一个常驻实例：重复触发直接抛弃，延迟执行没有意义。
            config.setExecutionStrategy("SERIAL_DISCARD");
            config.setDelayTime(0);
            config.setCdcStartupMode(config.getCdcStartupMode() == null ? "INITIAL" : config.getCdcStartupMode());
            config.setCdcSyncDelete(config.getCdcSyncDelete() == null || config.getCdcSyncDelete());
        } else {
            config.setCdcStartupMode(null);
            config.setCdcSyncDelete(null);
        }
        if (realtime(config) || !Boolean.TRUE.equals(config.getErrorContinue())) {
            // 实时任务只有一个作业，按表顺序执行的任务同一时刻只同步一张表，都谈不上并发上限。
            config.setMaxParallelTables(null);
        }
        return config;
    }

    private void validateStep(FullSyncWizardConfigVO config, int step) {
        if (StrUtil.isBlank(config.getTaskName())) {
            throw exception(FULL_SYNC_WIZARD_STEP_INVALID, "第 1 步必须填写任务名称");
        }
        if (config.getSourceDatabaseId() == null || config.getTargetDatabaseId() == null
                || config.getSourceDatabaseId() <= 0 || config.getTargetDatabaseId() <= 0) {
            throw exception(FULL_SYNC_WIZARD_STEP_INVALID, "第 1 步必须选择来源库和目标库");
        }
        if (Objects.equals(config.getSourceDatabaseId(), config.getTargetDatabaseId())) {
            throw exception(FULL_SYNC_WIZARD_STEP_INVALID, "来源库和目标库不能相同");
        }
        if (step >= 2) {
            if (config.getSourceSelectedTables() == null || config.getSourceSelectedTables().isEmpty()) {
                throw exception(FULL_SYNC_WIZARD_STEP_INVALID, "第 2 步至少选择一张来源表");
            }
            if (config.getSourceSelectedTables().stream().anyMatch(StrUtil::isBlank)
                    || new HashSet<>(config.getSourceSelectedTables()).size()
                    != config.getSourceSelectedTables().size()) {
                throw exception(FULL_SYNC_WIZARD_STEP_INVALID, "第 2 步来源表不能包含空表名或重复表名");
            }
            // 发布时才发现超限，前面逐表配好的映射就白做了。
            if (config.getSourceSelectedTables().size() > FullSyncPlanCompiler.MAX_TABLES) {
                throw exception(FULL_SYNC_WIZARD_STEP_INVALID, "第 2 步最多选择 " + FullSyncPlanCompiler.MAX_TABLES
                        + " 张来源表，当前已选 " + config.getSourceSelectedTables().size() + " 张，请拆成多个任务");
            }
        }
        if (step >= 3) {
            List<String> messages = new ArrayList<>();
            validateMappings(config, messages);
            if (!messages.isEmpty()) {
                throw exception(FULL_SYNC_WIZARD_STEP_INVALID, String.join("；", messages));
            }
        }
        if (step >= 4) {
            if (!List.of(1, 2, 3).contains(config.getTaskType())) {
                throw exception(FULL_SYNC_WIZARD_STEP_INVALID, "第 4 步任务类型仅支持实时同步、一次性全量或周期全量");
            }
            if (config.getTaskType() == 3
                    && !DolphinCronSchedule.isValidExpression(config.getCron())) {
                // 实际执行的是 DolphinScheduler 的 Quartz：六或七段，日和星期必须有一个写成 ?。
                throw exception(FULL_SYNC_WIZARD_STEP_INVALID, "第 4 步周期任务必须填写调度器可执行的 Cron");
            }
            String method = switch (config.getTaskType()) {
                case 1 -> FullSyncPlanCompiler.METHOD_REALTIME;
                case 3 -> "CRON";
                default -> "MANUAL";
            };
            if (!method.equals(config.getExecutionMethod())) {
                throw exception(FULL_SYNC_WIZARD_STEP_INVALID, "执行方式与任务类型不一致");
            }
            if (config.getTaskType() == 1 && StrUtil.isNotBlank(config.getCron())) {
                throw exception(FULL_SYNC_WIZARD_STEP_INVALID, "实时同步不使用 Cron，请清空后保存");
            }
        }
    }

    private void validateMappings(FullSyncWizardConfigVO config, List<String> messages) {
        if (config.getMapperType() != null && !List.of("ALL", "SINGLE").contains(config.getMapperType())) {
            messages.add("映射类型只能为 ALL 或 SINGLE");
        }
        if (config.getTableNameMapper() != null) {
            Set<String> from = new HashSet<>();
            for (AccessNameMapping item : config.getTableNameMapper()) {
                if (item == null || StrUtil.isBlank(item.getFromPattern()) || StrUtil.isBlank(item.getToValue())) {
                    messages.add("统一表名映射的来源和目标不能为空");
                }
                if (item != null && !from.add(item.getFromPattern())) {
                    messages.add("统一表名映射来源不能重复");
                }
            }
        }
        if (config.getConfigMap() != null) {
            for (String table : config.getConfigMap().keySet()) {
                if (StrUtil.isBlank(table) || config.getSourceSelectedTables() == null
                        || !config.getSourceSelectedTables().contains(table)) {
                    messages.add("单表映射必须引用已选择的来源表");
                }
            }
        }
    }

    private FullSyncWizardDO require(Long id) {
        FullSyncWizardDO wizard = mapper.selectById(id);
        if (wizard == null) {
            throw exception(FULL_SYNC_WIZARD_NOT_EXISTS);
        }
        return wizard;
    }

    private FullSyncWizardDO requireForUpdate(Long id) {
        FullSyncWizardDO wizard = mapper.lock(id);
        if (wizard == null) {
            throw exception(FULL_SYNC_WIZARD_NOT_EXISTS);
        }
        return wizard;
    }

    private void checkCommandRevision(FullSyncWizardDO wizard, Long expectedRevision) {
        if (expectedRevision == null || !Objects.equals(expectedRevision, wizard.getRevision())) {
            throw exception(FULL_SYNC_WIZARD_REVISION_CONFLICT);
        }
    }

    private FullSyncWizardConfigVO parseConfig(FullSyncWizardDO wizard) {
        try {
            var config = JsonUtils.parseObject(wizard.getConfigJson(), FullSyncWizardConfigVO.class);
            config.setExecutionMode(wizard.getExecutionMode());
            return normalize(config);
        } catch (RuntimeException ex) {
            throw exception(FULL_SYNC_WIZARD_STEP_INVALID, "草稿配置损坏");
        }
    }

    private FullSyncWizardRespVO toResp(FullSyncWizardDO wizard, List<String> messages) {
        FullSyncWizardRespVO result = BeanUtils.toBean(wizard, FullSyncWizardRespVO.class);
        var config = parseConfig(wizard);
        result.setRepeatable(config.getNativePlanRepeatable());
        result.setReconcilable(reconcilable(wizard));
        if (realtime(config)) {
            int run = wizard.getStreamRunNo() == null ? 0 : wizard.getStreamRunNo();
            result.setStreamSlotName(STREAM_NAME_PREFIX + wizard.getId());
            result.setStreamJobId(run > 0 ? String.valueOf(wizard.getId() * STREAM_JOB_ID_SPAN + run) : null);
        }
        clearExternalInputs(config);
        if (STATUS_DRAFT.equals(wizard.getStatus()) || STATUS_UNKNOWN.equals(wizard.getStatus())
                || STATUS_SUBMITTING.equals(wizard.getStatus())) {
            config.setTaskStatus(0);
            config.setScheduleEnabled(false);
        }
        result.setConfig(config);
        result.setValidationMessages(messages);
        return result;
    }

    private void persistRemoteReferences(FullSyncWizardDO row) {
        transactionTemplate.executeWithoutResult(status -> {
            var current = requireForUpdate(row.getId());
            requireOperation(current, row, STATUS_SUBMITTING);
            current.setDsWorkflowCode(row.getDsWorkflowCode());
            current.setDsScheduleId(row.getDsScheduleId());
            current.setDsInstanceId(row.getDsInstanceId());
            mapper.updateById(current);
        });
    }

    private void complete(FullSyncWizardDO row, FullSyncWizardConfigVO config, String previousStatus) {
        complete(row, config, previousStatus, STATUS_SUBMITTED);
    }

    private void completeAsDraft(FullSyncWizardDO row, FullSyncWizardConfigVO config, String previousStatus) {
        config.setTaskStatus(0);
        config.setScheduleEnabled(false);
        config.setNativePlanFingerprint(null);
        config.setNativePlanRepeatable(null);
        complete(row, config, previousStatus, STATUS_DRAFT);
    }

    private void complete(FullSyncWizardDO row, FullSyncWizardConfigVO config, String previousStatus, String newStatus) {
        transactionTemplate.executeWithoutResult(status -> {
            var current = requireForUpdate(row.getId());
            requireOperation(current, row, previousStatus);
            current.setStatus(newStatus);
            current.setRevision(row.getRevision() + 1);
            current.setConfigJson(JsonUtils.toJsonString(config));
            current.setDsWorkflowCode(row.getDsWorkflowCode());
            current.setDsScheduleId(row.getDsScheduleId());
            current.setDsInstanceId(row.getDsInstanceId());
            current.setUpdateTime(LocalDateTime.now());
            mapper.updateById(current);
            mapper.update(null, com.baomidou.mybatisplus.core.toolkit.Wrappers.lambdaUpdate(FullSyncWizardDO.class)
                    .eq(FullSyncWizardDO::getId, row.getId()).set(FullSyncWizardDO::getLastError, null));
        });
        log.info("[fullsync] 操作完成 wizard={} request={} status={} workflow={} schedule={} instance={}", row.getId(),
                row.getSubmitRequestId(), newStatus, row.getDsWorkflowCode(), row.getDsScheduleId(), row.getDsInstanceId());
    }

    private RuntimeException uncertain(FullSyncWizardDO row, RuntimeException failure) {
        Integer rejection = FullSyncDsRuntime.rejectionCode(failure);
        if (rejection != null) {
            // DS 明确拒绝了请求，不存在迟到生效的可能：按远端现状落定，任务不必停在待核对。
            try {
                settle(row, parseConfig(row), true);
                return exception(FULL_SYNC_WIZARD_DS_CONTROL_FAILED,
                        "DolphinScheduler 拒绝了本次操作（错误码 " + rejection + "），任务已按调度器的当前状态恢复");
            } catch (RuntimeException unreadable) {
                // 读不到远端状态时仍按结果未知处理。
                log.warn("[fullsync] 被拒绝的操作无法按远端状态恢复 wizard={} request={} reason={}",
                        row.getId(), row.getSubmitRequestId(), reason(unreadable));
            }
        }
        // 禁止自动重试结果未知的操作。
        String message = StrUtil.sub("运行控制结果待核对：" + reason(failure), 0, 500);
        log.warn("[fullsync] 运行控制结果待核对 wizard={} request={} reason={}",
                row.getId(), row.getSubmitRequestId(), reason(failure));
        transactionTemplate.executeWithoutResult(status -> {
            var current = requireForUpdate(row.getId());
            requireOperation(current, row, STATUS_SUBMITTING);
            current.setStatus(STATUS_UNKNOWN);
            current.setRevision(row.getRevision() + 1);
            current.setLastError(message);
            // 等待期从失败这一刻算起。
            current.setUpdateTime(LocalDateTime.now());
            mapper.updateById(current);
        });
        return exception(FULL_SYNC_WIZARD_DS_CONTROL_FAILED, message);
    }

    /**
     * 失败原因的可展示形式，用于任务上的错误说明和服务日志。
     *
     * <p>只有本模块自己写的说明可以原样使用；外部系统的错误可能回显连接地址或任务参数，
     * 只保留异常类别和 DS 的错误码。</p>
     */
    private static String reason(RuntimeException failure) {
        if (failure instanceof ServiceException || failure instanceof FullSyncDsRuntime.Unconfirmed) {
            return failure.getMessage();
        }
        Integer code = FullSyncDsRuntime.rejectionCode(failure);
        return kinds(failure) + (code == null ? "" : "（DS 错误码 " + code + "）");
    }

    /** 异常及其原因的类别，足以区分超时、连接失败和被拒绝，不含任何消息原文。 */
    private static String kinds(Throwable failure) {
        var names = new ArrayList<String>();
        for (Throwable cause = failure; cause != null && names.size() < 5; cause = cause.getCause()) {
            names.add(cause.getClass().getSimpleName());
        }
        return String.join(" <- ", names);
    }

    private void requireOperation(FullSyncWizardDO current, FullSyncWizardDO row, String expectedStatus) {
        if (!Objects.equals(current.getRevision(), row.getRevision()) || !expectedStatus.equals(current.getStatus())
                || !Objects.equals(current.getSubmitRequestId(), row.getSubmitRequestId())) {
            throw exception(FULL_SYNC_WIZARD_REVISION_CONFLICT);
        }
    }
}
