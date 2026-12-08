package cn.iocoder.yudao.module.dataforge.service.fullsync;

import cn.hutool.core.util.StrUtil;
import cn.iocoder.yudao.framework.common.exception.ServiceException;
import cn.iocoder.yudao.framework.common.util.json.JsonUtils;
import cn.iocoder.yudao.framework.common.util.object.BeanUtils;
import cn.iocoder.yudao.framework.common.pojo.PageResult;
import cn.iocoder.yudao.framework.mybatis.core.query.LambdaQueryWrapperX;
import cn.iocoder.yudao.module.dataforge.controller.admin.fullsync.vo.*;
import cn.iocoder.yudao.module.dataforge.dal.dataobject.fullsync.FullSyncWizardDO;
import cn.iocoder.yudao.module.dataforge.dal.mysql.fullsync.FullSyncWizardMapper;
import cn.iocoder.yudao.module.dataforge.service.database.DatabaseService;
import cn.iocoder.yudao.module.dataforge.service.access.config.AccessNameMapping;
import jakarta.annotation.Resource;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.validation.annotation.Validated;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import static cn.iocoder.yudao.framework.common.exception.util.ServiceExceptionUtil.exception;
import static cn.iocoder.yudao.module.dataforge.enums.ErrorCodeConstants.*;

/**
 * 整库同步四步向导服务。
 *
 * <p>草稿与 DolphinScheduler 的发布、周期调度和人工执行分别维护，异步提交结果未知时保留记录供对账。</p>
 *
 * <p>运行统一由 DolphinScheduler 调度 SeaTunnel Zeta；DataX、DB Switch 引擎已停用，
 * 已发布的原任务只保留停用调度、下线、对账和查看，避免远端工作流失去管控。</p>
 */
@Service
@Validated
public class FullSyncWizardService {

    /** 历史本地执行模式，仅供查看。 */
    public static final String EXECUTION_MODE_DB_SWITCH = "DBSWITCH";
    /** 已停用的受管模式，原任务只能收尾。 */
    public static final String EXECUTION_MODE_DOLPHIN_DATAX = "DOLPHIN_DATAX";
    /** 已停用的受管模式，原任务只能收尾。 */
    public static final String EXECUTION_MODE_DOLPHIN_DBSWITCH = "DOLPHIN_DBSWITCH";
    /** 唯一可新建、发布、运行和启用调度的模式。 */
    public static final String EXECUTION_MODE_DOLPHIN_SEATUNNEL = "DOLPHIN_SEATUNNEL";

    public static final String STATUS_DRAFT = "DRAFT";
    public static final String STATUS_SUBMITTING = "SUBMITTING";
    public static final String STATUS_SUBMITTED = "SUBMITTED";
    public static final String STATUS_FAILED = "FAILED";
    public static final String STATUS_UNKNOWN = "UNKNOWN";

    @Resource
    private FullSyncWizardMapper mapper;

    @Resource
    private DatabaseService databaseService;

    @Resource
    private FullSyncDsRuntime runtime;

    @Resource
    private FullSyncPlanCompiler planCompiler;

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

    /** 删除仅限未提交执行的草稿，使用与步骤保存相同的行锁避免并发提交。 */
    @Transactional(rollbackFor = Exception.class)
    public void delete(Long id, Long expectedRevision) {
        FullSyncWizardDO wizard = requireForUpdate(id);
        if (expectedRevision == null || !Objects.equals(expectedRevision, wizard.getRevision())) {
            throw exception(FULL_SYNC_WIZARD_REVISION_CONFLICT);
        }
        if (!STATUS_DRAFT.equals(wizard.getStatus()) && !STATUS_FAILED.equals(wizard.getStatus())) {
            throw exception(FULL_SYNC_WIZARD_STATE_INVALID);
        }
        mapper.deleteById(id);
    }

    /** 创建第 1 步草稿，不触发数据源访问或调度器提交。 */
    public FullSyncWizardRespVO create(FullSyncWizardSaveReqVO req) {
        FullSyncWizardConfigVO config = requestConfig(req.getConfig(), EXECUTION_MODE_DOLPHIN_SEATUNNEL);
        validateStep(config, 1);
        FullSyncWizardDO wizard = new FullSyncWizardDO();
        wizard.setCurrentStep(1);
        wizard.setRevision(1L);
        wizard.setStatus(STATUS_DRAFT);
        wizard.setExecutionMode(config.getExecutionMode());
        wizard.setDsProjectCode(config.getDsProjectCode());
        wizard.setDsWorkerGroup(config.getDsWorkerGroup());
        wizard.setDsTenantCode(config.getDsTenantCode());
        wizard.setDsSourceDatasourceCode(config.getDsSourceDatasourceCode());
        wizard.setDsTargetDatasourceCode(config.getDsTargetDatasourceCode());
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
        String expectedMode = old.getExecutionMode();
        boolean convertible = old.getDataAccessId() == null && old.getDsWorkflowCode() == null
                && old.getDsScheduleId() == null && old.getDsInstanceId() == null;
        if (convertible) {
            // 尚未在 DS 留下任何对象的草稿可以直接改由 SeaTunnel 执行。
            expectedMode = EXECUTION_MODE_DOLPHIN_SEATUNNEL;
        } else if (isRetiredExecutionMode(expectedMode)) {
            throw retired();
        }
        FullSyncWizardConfigVO config = requestConfig(req.getConfig(), expectedMode);
        validateStep(config, req.getStep());
        FullSyncWizardDO update = new FullSyncWizardDO();
        update.setId(id);
        update.setCurrentStep(Math.max(old.getCurrentStep() == null ? 1 : old.getCurrentStep(), req.getStep()));
        update.setRevision(old.getRevision() + 1);
        update.setStatus(STATUS_DRAFT);
        update.setExecutionMode(config.getExecutionMode());
        update.setDsProjectCode(config.getDsProjectCode());
        update.setDsWorkerGroup(config.getDsWorkerGroup());
        update.setDsTenantCode(config.getDsTenantCode());
        update.setDsSourceDatasourceCode(config.getDsSourceDatasourceCode());
        update.setDsTargetDatasourceCode(config.getDsTargetDatasourceCode());
        update.setConfigJson(JsonUtils.toJsonString(config));
        update.setLastError(null);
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
        int sourceCount = 0;
        try {
            requireActive(wizard, config);
            validateStep(config, 4);
            planCompiler.compile(id, config);
            var sourceTables = databaseService.getTableList(config.getSourceDatabaseId());
            sourceCount = sourceTables == null ? 0 : sourceTables.size();
        } catch (ServiceException ex) {
            messages.add(ex.getMessage());
        } catch (IllegalArgumentException ex) {
            messages.add("同步参数或受管数据源绑定无法通过校验");
        } catch (RuntimeException ex) {
            messages.add("无法核对表结构或同步运行配置");
        }
        FullSyncWizardValidateRespVO result = new FullSyncWizardValidateRespVO();
        result.setValid(messages.isEmpty());
        result.setCurrentStep(wizard.getCurrentStep());
        result.setMessages(messages);
        result.setSourceTableCount(sourceCount);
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
        requireActive(current, config);
        validateStep(config, 4);
        var plan = compile(id, config);
        if (current.getDsWorkflowCode() != null) {
            requireFrozenPlan(current, config, plan);
            if (STATUS_SUBMITTED.equals(current.getStatus()) && config.getTaskStatus() == 1) {
                return toResp(current, List.of());
            }
        }
        var prepared = transactionTemplate.execute(status -> {
            var row = begin(id, expected, "PUBLISH", STATUS_DRAFT, STATUS_SUBMITTED);
            config.setNativePlanFingerprint(plan.fingerprint());
            config.setNativePlanRepeatable(plan.repeatable());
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
            }
            runtime.release(prepared, true);
            if (!runtime.online(prepared)) {
                throw new IllegalStateException("DS 尚未确认工作流上线");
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
        // 停用调度属于收尾操作，已停用引擎的原任务也必须能执行。
        var config = controlConfig(current, request, !enable);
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
        var prepared = prepareControl(id, request, enable ? "SCHEDULE_ON" : "SCHEDULE_OFF");
        try {
            var existing = runtime.findSchedule(prepared);
            Integer scheduleId = existing.id();
            if (enable && scheduleId == null) {
                scheduleId = runtime.createSchedule(prepared, config, environment);
            }
            if (scheduleId != null) {
                prepared.setDsScheduleId(scheduleId);
                persistRemoteReferences(prepared);
                if (existing.online() != enable) {
                    runtime.setSchedule(prepared, scheduleId, enable);
                }
            }
            if (runtime.findSchedule(prepared).online() != enable) {
                throw new IllegalStateException("DS 尚未确认调度状态");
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
        var config = controlConfig(current, request, false);
        var plan = compile(id, config);
        requireFrozenPlan(current, config, plan);
        if (!plan.repeatable() && current.getDsInstanceId() != null) {
            throw exception(FULL_SYNC_WIZARD_STEP_INVALID, "手动任务只做一次全量追加；再次执行前请核对原实例和目标数据");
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

    public FullSyncWizardRespVO offline(Long id, FullSyncWizardCommandReqVO request) {
        var config = controlConfig(require(id), request, true);
        if (Boolean.TRUE.equals(config.getScheduleEnabled())) {
            throw exception(FULL_SYNC_WIZARD_STEP_INVALID, "请先停用周期调度，再下线工作流");
        }
        var prepared = prepareControl(id, request, "OFFLINE");
        try {
            if (runtime.findSchedule(prepared).online()) {
                throw new IllegalStateException("DS 周期调度仍在运行");
            }
            runtime.release(prepared, false);
            if (runtime.online(prepared)) {
                throw new IllegalStateException("DS 尚未确认工作流下线");
            }
            config.setTaskStatus(0);
            complete(prepared, config, STATUS_SUBMITTING);
        } catch (RuntimeException failure) {
            throw uncertain(prepared, failure);
        }
        return get(id);
    }

    /** 以远端真实工作流、调度记录及唯一启动参数处理未知回执，不重新执行写操作。 */
    public FullSyncWizardRespVO reconcile(Long id, FullSyncWizardCommandReqVO request) {
        var row = require(id);
        checkCommandRevision(row, request.getExpectedRevision());
        boolean staleSubmission = STATUS_SUBMITTING.equals(row.getStatus()) && row.getUpdateTime() != null
                && row.getUpdateTime().isBefore(java.time.LocalDateTime.now().minusMinutes(10));
        if (!STATUS_UNKNOWN.equals(row.getStatus()) && !staleSubmission) {
            throw exception(FULL_SYNC_WIZARD_STATE_INVALID);
        }
        var config = parseConfig(row);
        requireManaged(row, config);
        try {
            String action = StrUtil.subBefore(row.getSubmitRequestId(), ':', false);
            if (row.getDsWorkflowCode() == null && "PUBLISH".equals(action)) {
                row.setDsWorkflowCode(runtime.findCreatedWorkflow(row, config));
            }
            if (row.getDsWorkflowCode() == null) {
                throw new IllegalStateException("尚未确认工作流身份");
            }
            if ("RUN".equals(action)) {
                Integer instanceId = runtime.findTriggeredInstance(row);
                if (instanceId == null) {
                    throw new IllegalStateException("尚未确认运行实例身份");
                }
                row.setDsInstanceId(instanceId);
            }
            boolean online = runtime.online(row);
            var schedule = runtime.findSchedule(row);
            if (!knownOutcome(action, online, schedule.online())) {
                throw new IllegalStateException("DS 尚未确认请求所对应的状态");
            }
            config.setTaskStatus(online ? 1 : 0);
            row.setDsScheduleId(schedule.id());
            config.setScheduleEnabled(schedule.online());
            complete(row, config, row.getStatus());
        } catch (RuntimeException failure) {
            throw exception(FULL_SYNC_WIZARD_DS_CONTROL_FAILED, "结果仍待核对，系统未再次提交执行");
        }
        return get(id);
    }

    private boolean knownOutcome(String action, boolean online, boolean scheduleOnline) {
        return switch (action) {
            case "PUBLISH" -> online;
            case "OFFLINE" -> !online && !scheduleOnline;
            case "SCHEDULE_ON" -> online && scheduleOnline;
            case "SCHEDULE_OFF" -> !scheduleOnline;
            case "RUN" -> true;
            default -> false;
        };
    }

    /** windDown 为 true 时放行已停用引擎的原任务，仅用于停用调度和下线。 */
    private FullSyncWizardConfigVO controlConfig(FullSyncWizardDO row, FullSyncWizardCommandReqVO request,
                                                 boolean windDown) {
        checkCommandRevision(row, request.getExpectedRevision());
        var config = parseConfig(row);
        if (windDown) {
            requireManaged(row, config);
        } else {
            requireActive(row, config);
        }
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
            throw exception(FULL_SYNC_WIZARD_DS_CONTROL_FAILED, "无法核对 DolphinScheduler 工作流发布状态");
        }
        if (!online) {
            throw exception(FULL_SYNC_WIZARD_DS_CONTROL_FAILED, "DolphinScheduler 工作流当前未上线");
        }
    }

    private void requireFrozenPlan(FullSyncWizardDO row, FullSyncWizardConfigVO config, FullSyncPlanCompiler.Plan plan) {
        if (!Objects.equals(config.getNativePlanFingerprint(), plan.fingerprint())
                || !Objects.equals(row.getDsProjectCode(), plan.projectCode())
                || !Objects.equals(row.getDsWorkerGroup(), plan.workerGroup())
                || !Objects.equals(row.getDsTenantCode(), plan.executionUser())) {
            throw exception(FULL_SYNC_WIZARD_STEP_INVALID, "运行配置已变更，请停用调度后新建并发布任务");
        }
    }

    private void requireManaged(FullSyncWizardDO row, FullSyncWizardConfigVO config) {
        if (!isNative(row, config)) {
            throw exception(FULL_SYNC_WIZARD_EXECUTION_MODE_INVALID,
                    "历史运行配置仅供查看，请使用 DolphinScheduler 受管任务");
        }
    }

    /** 校验、发布、运行和启用调度只对 SeaTunnel 任务开放。 */
    private void requireActive(FullSyncWizardDO row, FullSyncWizardConfigVO config) {
        requireManaged(row, config);
        if (isRetiredExecutionMode(config.getExecutionMode())) {
            throw retired();
        }
    }

    private static ServiceException retired() {
        return exception(FULL_SYNC_WIZARD_EXECUTION_MODE_INVALID,
                "DataX 和 DB Switch 引擎已停用，原任务只能停用调度、下线和查看；请新建 SeaTunnel 任务");
    }

    private boolean isNative(FullSyncWizardDO row, FullSyncWizardConfigVO config) {
        return isManagedExecutionMode(config.getExecutionMode())
                && (config.getNativePlanFingerprint() != null
                    || (row.getDsWorkflowCode() == null && row.getDsProjectCode() == null
                        && row.getDataAccessId() == null && config.getDataxJobJson() == null));
    }

    public static boolean isManagedExecutionMode(String mode) {
        return EXECUTION_MODE_DOLPHIN_DATAX.equals(mode) || EXECUTION_MODE_DOLPHIN_DBSWITCH.equals(mode)
                || EXECUTION_MODE_DOLPHIN_SEATUNNEL.equals(mode);
    }

    /** DataX、DB Switch 受管模式已停用；历史本地模式不在此列，它本来就只读。 */
    public static boolean isRetiredExecutionMode(String mode) {
        return EXECUTION_MODE_DOLPHIN_DATAX.equals(mode) || EXECUTION_MODE_DOLPHIN_DBSWITCH.equals(mode);
    }

    private FullSyncWizardConfigVO requestConfig(FullSyncWizardConfigVO config, String mode) {
        if (config.getExecutionMode() != null && !mode.equals(config.getExecutionMode())) {
            throw exception(FULL_SYNC_WIZARD_EXECUTION_MODE_INVALID, config.getExecutionMode());
        }
        config.setExecutionMode(mode);
        if (EXECUTION_MODE_DOLPHIN_SEATUNNEL.equals(mode) && !FullSyncProductCatalog.ENGINE.equals(config.getEngine())) {
            throw exception(FULL_SYNC_WIZARD_STEP_INVALID, "整库同步统一由 DolphinScheduler 调度 SeaTunnel Zeta 执行，请选择 SeaTunnel 引擎");
        }
        clearExternalInputs(config);
        config.setTaskStatus(0);
        config.setScheduleEnabled(false);
        return normalize(config);
    }

    private static void clearExternalInputs(FullSyncWizardConfigVO config) {
        config.setNativePlanFingerprint(null);
        config.setNativePlanRepeatable(null);
        config.setDataxJobJson(null);
        config.setDsProjectCode(null);
        config.setDsWorkerGroup(null);
        config.setDsTenantCode(null);
        config.setDsSourceDatasourceCode(null);
        config.setDsTargetDatasourceCode(null);
        config.setDsExecutionType(null);
        config.setDsTaskPriority(null);
        config.setSeatunnelConfig(null);
        config.setApiMappings(null);
    }

    private FullSyncWizardConfigVO normalize(FullSyncWizardConfigVO config) {
        config.setExecutionMode(StrUtil.blankToDefault(config.getExecutionMode(), EXECUTION_MODE_DB_SWITCH)
                .trim().toUpperCase(Locale.ROOT));
        config.setEngineType(1);
        config.setSourceType(config.getSourceType() == null ? 1 : config.getSourceType());
        config.setTaskType(config.getTaskType() == null ? 2 : config.getTaskType());
        config.setIncludeOrExclude(config.getIncludeOrExclude() == null ? 1 : config.getIncludeOrExclude());
        config.setTargetDistributedKeys(config.getTargetDistributedKeys() == null ? List.of()
                : config.getTargetDistributedKeys());
        return config;
    }

    private void validateStep(FullSyncWizardConfigVO config, int step) {
        if (!EXECUTION_MODE_DB_SWITCH.equals(config.getExecutionMode()) && !isManagedExecutionMode(config.getExecutionMode())) {
            throw exception(FULL_SYNC_WIZARD_EXECUTION_MODE_INVALID, config.getExecutionMode());
        }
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
        }
        if (step >= 3) {
            List<String> messages = new ArrayList<>();
            validateMappings(config, messages);
            if (!messages.isEmpty()) {
                throw exception(FULL_SYNC_WIZARD_STEP_INVALID, String.join("；", messages));
            }
        }
        if (step >= 4) {
            if (!List.of(2, 3).contains(config.getTaskType())) {
                throw exception(FULL_SYNC_WIZARD_STEP_INVALID, "第 4 步任务类型仅支持一次性全量或周期全量");
            }
            if (config.getTaskType() == 3
                    && (StrUtil.isBlank(config.getCron()) || !CronExpression.isValidExpression(config.getCron()))) {
                throw exception(FULL_SYNC_WIZARD_STEP_INVALID, "第 4 步周期任务必须填写有效 Cron");
            }
            if (isManagedExecutionMode(config.getExecutionMode())
                    && (!Set.of("MANUAL", "CRON").contains(config.getExecutionMethod())
                        || "CRON".equals(config.getExecutionMethod()) != (config.getTaskType() == 3))) {
                throw exception(FULL_SYNC_WIZARD_STEP_INVALID, "执行方式与任务类型不一致");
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
        boolean managed = isNative(wizard, config);
        result.setManaged(managed);
        result.setNativeDatax(managed && EXECUTION_MODE_DOLPHIN_DATAX.equals(config.getExecutionMode()));
        result.setRepeatable(config.getNativePlanRepeatable());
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
            current.setDataAccessId(row.getDataAccessId());
            mapper.updateById(current);
        });
    }

    private void complete(FullSyncWizardDO row, FullSyncWizardConfigVO config, String previousStatus) {
        transactionTemplate.executeWithoutResult(status -> {
            var current = requireForUpdate(row.getId());
            requireOperation(current, row, previousStatus);
            current.setStatus(STATUS_SUBMITTED);
            current.setRevision(row.getRevision() + 1);
            current.setConfigJson(JsonUtils.toJsonString(config));
            current.setDsWorkflowCode(row.getDsWorkflowCode());
            current.setDsScheduleId(row.getDsScheduleId());
            current.setDsInstanceId(row.getDsInstanceId());
            current.setDataAccessId(row.getDataAccessId());
            mapper.updateById(current);
            mapper.update(null, com.baomidou.mybatisplus.core.toolkit.Wrappers.lambdaUpdate(FullSyncWizardDO.class)
                    .eq(FullSyncWizardDO::getId, row.getId()).set(FullSyncWizardDO::getLastError, null));
        });
    }

    private RuntimeException uncertain(FullSyncWizardDO row, RuntimeException failure) {
        // 外部错误可能回显任务参数，仅保留异常类别，禁止自动重试未知操作。
        String message = "运行控制结果待核对：" + failure.getClass().getSimpleName();
        transactionTemplate.executeWithoutResult(status -> {
            var current = requireForUpdate(row.getId());
            requireOperation(current, row, STATUS_SUBMITTING);
            current.setStatus(STATUS_UNKNOWN);
            current.setRevision(row.getRevision() + 1);
            current.setLastError(message);
            mapper.updateById(current);
        });
        return exception(FULL_SYNC_WIZARD_DS_CONTROL_FAILED, message);
    }

    private void requireOperation(FullSyncWizardDO current, FullSyncWizardDO row, String expectedStatus) {
        if (!Objects.equals(current.getRevision(), row.getRevision()) || !expectedStatus.equals(current.getStatus())
                || !Objects.equals(current.getSubmitRequestId(), row.getSubmitRequestId())) {
            throw exception(FULL_SYNC_WIZARD_REVISION_CONFLICT);
        }
    }
}
