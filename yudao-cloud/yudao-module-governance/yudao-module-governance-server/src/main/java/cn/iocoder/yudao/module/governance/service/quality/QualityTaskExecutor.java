package cn.iocoder.yudao.module.governance.service.quality;

import cn.iocoder.yudao.framework.common.enums.UserTypeEnum;
import cn.iocoder.yudao.framework.common.util.concurrent.ThreadPoolUtils;
import cn.iocoder.yudao.framework.security.core.LoginUser;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.concurrent.DelegatingSecurityContextExecutor;
import org.springframework.security.core.context.SecurityContextHolder;
import java.util.function.Supplier;
import cn.iocoder.yudao.framework.dbswitch.data.runtime.DbSwitchRuntime;
import cn.hutool.core.collection.CollUtil;
import cn.hutool.core.date.DatePattern;
import cn.hutool.core.util.StrUtil;
import cn.iocoder.yudao.framework.common.util.json.JsonUtils;
import cn.iocoder.yudao.framework.dbswitch.core.model.ReadSnapshot;
import cn.iocoder.yudao.framework.quality.core.audit.AuditRuleContext;
import cn.iocoder.yudao.framework.quality.core.audit.AuditKeySnapshot;
import cn.iocoder.yudao.framework.quality.core.audit.AuditSqlGenerator;
import cn.iocoder.yudao.framework.quality.core.audit.AuditWhereVariables;
import cn.iocoder.yudao.framework.quality.core.audit.generator.RowCountFluctuationGenerator;
import cn.iocoder.yudao.framework.quality.core.audit.metric.RowCountFluctuation;
import cn.iocoder.yudao.framework.quality.core.audit.AuditSqlRegistry;
import cn.iocoder.yudao.module.governance.dal.dataobject.quality.*;
import cn.iocoder.yudao.module.governance.dal.mysql.quality.*;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.InetAddress;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ExecutorService;
import java.util.function.BooleanSupplier;

import static cn.iocoder.yudao.framework.common.exception.util.ServiceExceptionUtil.exception;
import static cn.iocoder.yudao.module.governance.enums.ErrorCodeConstants.QUALITY_CHECK_OBJECT_NOT_EXISTS;
import static cn.iocoder.yudao.module.governance.enums.ErrorCodeConstants.QUALITY_ISSUE_ACCESS_FORBIDDEN;
import static cn.iocoder.yudao.module.governance.enums.ErrorCodeConstants.QUALITY_RUN_FORBIDDEN;

import cn.iocoder.yudao.module.governance.service.master.MasterDatabaseResolver;
import cn.iocoder.yudao.module.system.api.notify.NotifyMessageSendApi;
import cn.iocoder.yudao.module.system.api.notify.dto.NotifySendSingleToUserReqDTO;

/**
 * 质量任务执行器：把任务下的「检查对象 × 规则」真实回源执行
 *
 * <p>执行链路：解析数据源连接（RPC 现取现用）→ 引擎生成统计 SQL → 回源执行
 * → 写检测结果明细（audit_log）→ 失败规则按需留存问题数据（定位SQL，不复制源数据）
 * → 汇总任务实例 → 严重规则未通过时产生告警
 *
 * @author Li
 */
@Slf4j
@Component
public class QualityTaskExecutor {

    @Resource
    private DbSwitchRuntime dbSwitchRuntime;

    private static final DateTimeFormatter INSTANCE_TIME =
            DateTimeFormatter.ofPattern(DatePattern.PURE_DATETIME_PATTERN);

    /** 问题明细定位 SQL 的行数上限 */
    private static final int ISSUE_DETAIL_LIMIT = 1000;

    /** 单条规则 SQL 执行超时（秒） */
    private static final int QUERY_TIMEOUT_SECONDS = 300;

    private static final Duration RUN_LEASE_DURATION = Duration.ofMinutes(3);

    @Resource
    private QualityTaskInstanceMapper instanceMapper;

    @Resource
    private TransactionTemplate transactionTemplate;

    @Resource
    private QualitySyncEvidenceCollector syncEvidenceCollector;

    @Resource
    private QualityTaskObjectMapper taskObjectMapper;

    @Resource
    private QualityTaskRuleMapper taskRuleMapper;

    @Resource
    private QualityCheckObjectMapper checkObjectMapper;

    @Resource
    private QualityRuleMapper ruleMapper;

    @Resource
    private QualityRuleSetItemMapper ruleSetItemMapper;

    @Resource
    private StandardQualityRuleBindingService standardRuleBindings;

    @Resource
    private CurrentStandardQualityRules currentStandardRules;

    @Resource
    private QualityTaskEvaluationService evaluationService;

    @Resource
    private QualityAuditLogMapper auditLogMapper;

    @Resource
    private QualityIssueDataMapper issueDataMapper;

    @Resource
    private QualityAlertMapper alertMapper;

    @Resource
    private MasterDatabaseResolver databaseResolver;

    @Resource
    private AuditSqlRegistry auditSqlRegistry;

    @Resource
    private NotifyMessageSendApi notifyMessageSendApi;

    private ExecutorService executor;

    /** 每个分组独立限流，等待中的实例只在数据库排队。 */
    private final Map<String, ThreadPoolExecutor> workers = new LinkedHashMap<>();

    @org.springframework.beans.factory.annotation.Value("${dataforge.quality.worker-groups:default,quality}")
    private String workerGroups = "default,quality";

    private ScheduledExecutorService gateHeartbeat;
    private ScheduledExecutorService dispatchPoller;

    @org.springframework.beans.factory.annotation.Value("${dataforge.quality.max-concurrent:2}")
    private int gateConcurrency = 2;

    @Resource
    private QualityRunAuthorizationService gateAuthorization;

    @lombok.Data
    public static class GateDefinition {

        private QualityTaskDO task;

        private List<QualityCheckObjectDO> objects;

        private List<QualityRuleDO> rules;

        /** 提交时冻结的规则集权重。未配置规则集及旧快照沿用行通过率评分。 */
        private Map<Long, BigDecimal> ruleWeights;

        /** 由服务端构造的单个已提交 ETL 输出批次的不可变范围。 */
        private EtlBatchScope etlBatchScope;
    }

    @lombok.Data
    public static class EtlBatchScope {

        private String batchColumn;

        private String batchValue;

        private String statusColumn;

        private List<String> admittedStatuses;

        private Long admittedRowCount;
    }

    /**
     * 校验质量任务的门禁定义，不满足约束时拒绝当前操作。
     */
    public void validateGateDefinition(QualityTaskDO task) {
        List<QualityCheckObjectDO> objects = loadCheckObjects(task.getId());
        List<QualityRuleDO> rules = loadDefinition(task, objects).getRules();
        if (objects.isEmpty() || rules.isEmpty() || objects.size() > 20 || rules.size() > 100) {
            throw exception(cn.iocoder.yudao.module.governance.enums.ErrorCodeConstants.QUALITY_RUN_NOT_READY);
        }
    }

    /** 复用实际 SQL 生成路径预检 ETL 新任务；不读取目标数据，也不启动任何检测。 */
    public void validateEtlDraftRules(MasterDatabaseResolver.ConnectionInfo connection,
            QualityCheckObjectDO object, List<QualityRuleDO> rules, List<String> physicalColumns) {
        for (var rule : rules) {
            var generator = auditSqlRegistry.getGenerator(rule.getStrategyKey());
            if (generator == null) {
                throw exception(cn.iocoder.yudao.module.governance.enums.ErrorCodeConstants.QUALITY_RUN_NOT_READY);
            }
            if (generator.getExecutionMode() == AuditSqlGenerator.ExecutionMode.METADATA) {
                throw new IllegalArgumentException("结构与元信息稽查以字段计数，不能用于 ETL 行准入");
            }
            if (generator.getExecutionMode() == AuditSqlGenerator.ExecutionMode.METRIC) {
                throw new IllegalArgumentException("表级指标检测不按行判定，不能用于 ETL 行准入");
            }
            if ("RECORD_COMPLETENESS_VALIDATION".equals(generator.getStrategyKey())) {
                generator.validateConfig(buildContext(connection, object, rule));
                continue;
            }
            var context = buildContext(connection, object, rule);
            if (QualityRuleDO.CHECK_LEVEL_FIELD.equals(rule.getCheckLevel()) && context.resolveColumns().isEmpty()) {
                throw exception(cn.iocoder.yudao.module.governance.enums.ErrorCodeConstants.QUALITY_RUN_NOT_READY);
            }
            if (!context.resolveColumns().isEmpty()) {
                String reference = cn.iocoder.yudao.framework.dbswitch.core.service.RestrictedSelectGuard.qualifiedTableName(
                        connection.getProductType(), connection.getSchema(), object.getTableName());
                cn.iocoder.yudao.framework.dbswitch.core.service.RestrictedSelectGuard.restrictProjection(
                        connection.getProductType(),
                        "SELECT " + String.join(",", context.resolveColumns()) + " FROM " + reference,
                        connection.getSchema(), object.getTableName(), physicalColumns, new HashSet<>(physicalColumns));
            }
            generator.buildCountSql(context);
            generator.buildErrorDataSql(context, 1);
        }
    }

    /**
     * 生成质量门禁执行时使用的冻结定义。
     */
    public String snapshotGateDefinition(QualityTaskDO task) {
        return snapshotDefinition(task, true);
    }

    /**
     * 生成 ETL 批次质量执行所需的冻结定义。
     */
    public String snapshotEtlBatchDefinition(QualityTaskDO task, QualityCheckObjectDO boundObject,
            String batchColumn, String batchValue, String statusColumn,
            List<String> admittedStatuses, Long admittedRowCount) {
        GateDefinition definition = loadDefinition(task, boundObject == null ? List.of() : List.of(boundObject));
        List<QualityRuleDO> rules = definition.getRules();
        if (rules.isEmpty() || rules.size() > 100 || boundObject == null || admittedStatuses == null
                || admittedStatuses.isEmpty() || admittedRowCount == null || admittedRowCount <= 0) {
            throw exception(cn.iocoder.yudao.module.governance.enums.ErrorCodeConstants.QUALITY_RUN_NOT_READY);
        }
        for (QualityRuleDO rule : rules) {
            var generator = auditSqlRegistry.getGenerator(rule.getStrategyKey());
            if (generator == null || generator.getExecutionMode() != AuditSqlGenerator.ExecutionMode.ROW) {
                throw exception(cn.iocoder.yudao.module.governance.enums.ErrorCodeConstants.QUALITY_RUN_NOT_READY);
            }
        }
        QualityTaskDO frozen = cn.iocoder.yudao.framework.common.util.object.BeanUtils.toBean(task,
                QualityTaskDO.class);
        frozen.setExecuteStrategy(QualityTaskDO.STRATEGY_SERIAL);
        EtlBatchScope scope = new EtlBatchScope();
        scope.setBatchColumn(batchColumn);
        scope.setBatchValue(batchValue);
        scope.setStatusColumn(statusColumn);
        scope.setAdmittedStatuses(List.copyOf(admittedStatuses));
        scope.setAdmittedRowCount(admittedRowCount);
        definition.setTask(frozen);
        definition.setEtlBatchScope(scope);
        return JsonUtils.toJsonString(definition);
    }

    /**
     * 生成指定质量任务的冻结执行定义。
     */
    public String snapshotTaskDefinition(QualityTaskDO task) {
        return snapshotDefinition(task, false);
    }

    /**
     * 汇总质量对象、规则与参数形成冻结执行快照。
     */
    private String snapshotDefinition(QualityTaskDO task, boolean gateLimits) {
        GateDefinition definition = loadDefinition(task, loadCheckObjects(task.getId()));
        QualityTaskDO frozen = cn.iocoder.yudao.framework.common.util.object.BeanUtils.toBean(task,
                QualityTaskDO.class);
        if (gateLimits) {
            frozen.setExecuteStrategy(QualityTaskDO.STRATEGY_SERIAL);
        }
        definition.setTask(frozen);
        if (evaluationService != null) {
            evaluationService.freezeObjects(definition);
        }
        if (definition.getObjects().isEmpty() || definition.getRules().isEmpty()) {
            throw exception(cn.iocoder.yudao.module.governance.enums.ErrorCodeConstants.QUALITY_RUN_NOT_READY);
        }
        if (gateLimits && (definition.getObjects().size() > 20 || definition.getRules().size() > 100)) {
            throw exception(cn.iocoder.yudao.module.governance.enums.ErrorCodeConstants.QUALITY_RUN_NOT_READY);
        }
        return JsonUtils.toJsonString(definition);
    }

    /** 所有入口在同一条实例记录中冻结调度设置；之后修改任务不影响已排队实例。 */
    static void prepareDispatch(QualityTaskInstanceDO instance, QualityTaskDO task, LocalDateTime submittedAt) {
        instance.setCreateTime(submittedAt);
        instance.setWorkerGroup(StrUtil.blankToDefault(StrUtil.trim(task.getWorkerGroup()), "default"));
        instance.setPriority(StrUtil.blankToDefault(task.getPriority(), "MID"));
        instance.setDueAt(submittedAt.plusMinutes(Objects.requireNonNullElse(task.getDelayExecTime(), 0)));
        instance.setAttemptCount(0);
    }

    /** 提交完成后唤醒本节点。Worker 始终从持久队列选取本组当前最高优先级实例。 */
    public void dispatchGate(Long instanceId) {
        dispatchReady();
    }

    void dispatchReady() {
        workers.forEach((group, pool) -> {
            for (int slot = 0; slot < pool.getMaximumPoolSize(); slot++) {
                try {
                    pool.execute(() -> drainGroup(group));
                } catch (RejectedExecutionException busy) {
                    // 此分组已满，运行中的 Worker 完成后会再次检查队列。
                    break;
                }
            }
        });
    }

    private void drainGroup(String group) {
        try {
            while (!Thread.currentThread().isInterrupted()) {
                var instance = transactionTemplate.execute(status -> claim(group));
                if (instance == null) {
                    return;
                }
                runClaimed(instance);
            }
        } catch (RuntimeException ex) {
            log.warn("[qualityDispatch][Worker 分组({})领取或执行实例失败]", group, ex);
        }
    }

    private QualityTaskInstanceDO claim(String group) {
        LocalDateTime now = LocalDateTime.now().truncatedTo(ChronoUnit.MICROS);
        QualityTaskInstanceDO instance = instanceMapper.lockNextReady(group, now);
        if (instance == null) {
            return null;
        }
        instance.setStartTime(now);
        if (instance.getFirstStartTime() == null) {
            instance.setFirstStartTime(now);
        }
        instance.setAttemptCount(Objects.requireNonNullElse(instance.getAttemptCount(), 0) + 1);
        instanceMapper.update(null, Wrappers.lambdaUpdate(QualityTaskInstanceDO.class)
                .eq(QualityTaskInstanceDO::getId, instance.getId())
                .set(QualityTaskInstanceDO::getInstanceStatus, QualityTaskInstanceDO.STATUS_RUNNING)
                .set(QualityTaskInstanceDO::getAttemptCount, instance.getAttemptCount())
                .set(QualityTaskInstanceDO::getFirstStartTime, instance.getFirstStartTime())
                .set(QualityTaskInstanceDO::getStartTime, now)
                .set(QualityTaskInstanceDO::getLeaseUntil, now.plus(RUN_LEASE_DURATION))
                .set(QualityTaskInstanceDO::getHost, resolveHost())
                .set(QualityTaskInstanceDO::getErrorFlag, null));
        return instance;
    }

    private void runClaimed(QualityTaskInstanceDO instance) {
        Long id = instance.getId();
        var lease = new RunLease(id, instance.getStartTime(), instance.getFirstStartTime(), instance.getAttemptCount());
        var heartbeat = gateHeartbeat.scheduleAtFixedRate(() -> {
            try {
                renewLease(lease);
            } catch (Exception ex) {
                log.warn("[qualityGate][质检实例({})心跳失败]", id);
            }
        }, 30, 30, TimeUnit.SECONDS);
        try {
            try {
                gateAuthorization.require(instance.getTaskId(), instance.getExecutionUserId());
            } catch (cn.iocoder.yudao.framework.common.exception.ServiceException denied) {
                finishInstance(lease, QualityTaskInstanceDO.STATUS_FAILED, "执行前授权或任务可用性校验未通过", List.of(), null);
                return;
            } catch (Exception unavailable) {
                // 暂未开始执行规则，不消耗任务的技术错误重试次数。
                requeue(lease, LocalDateTime.now().plusSeconds(30), "等待执行身份校验恢复", lease.attempt() - 1);
                return;
            }
            GateDefinition definition = JsonUtils.parseObject(instance.getDefinitionSnapshot(), GateDefinition.class);
            if (definition == null || definition.getTask() == null) {
                finishInstance(lease, QualityTaskInstanceDO.STATUS_FAILED, "缺少冻结检测计划", List.of(), null);
            } else {
                asAuthorizedExecutionUser(instance.getExecutionUserId(), () -> {
                    execute(lease, definition);
                    return null;
                });
            }
        } catch (Exception ex) {
            log.warn("[qualityGate][质检实例({})执行失败]", id, ex);
            finishInstance(lease, QualityTaskInstanceDO.STATUS_FAILED, "质量检查执行失败", List.of(), null);
        } finally {
            heartbeat.cancel(false);
        }
    }

    /** 校验通过后仅在本次操作内绑定实例身份，让同步与并行 RPC 执行原有的数据权限检查。 */
    private static <T> T asAuthorizedExecutionUser(Long userId, Supplier<T> action) {
        var previous = SecurityContextHolder.getContext();
        var current = SecurityContextHolder.createEmptyContext();
        var principal = new LoginUser().setId(userId).setUserType(UserTypeEnum.ADMIN.getValue());
        current.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(principal, null, List.of()));
        SecurityContextHolder.setContext(current);
        try {
            return action.get();
        } finally {
            SecurityContextHolder.setContext(previous);
        }
    }

    private void requeue(RunLease lease, LocalDateTime dueAt, String reason, int completedAttempts) {
        writeWithLease(lease, () -> instanceMapper.update(null, ownedInstance(lease)
                .set(QualityTaskInstanceDO::getInstanceStatus, QualityTaskInstanceDO.STATUS_QUEUED)
                .set(QualityTaskInstanceDO::getAttemptCount, completedAttempts)
                .set(QualityTaskInstanceDO::getDueAt, dueAt)
                .set(QualityTaskInstanceDO::getErrorFlag, reason)
                .set(QualityTaskInstanceDO::getLeaseUntil, null)) == 1);
    }

    /**
     * 初始化质量任务使用的运行资源。
     */
    @PostConstruct
    public void init() {
        if (gateConcurrency < 1 || gateConcurrency > 16) {
            throw new IllegalArgumentException("质量门禁并发必须在1到16之间");
        }
        for (String group : workerGroups.split(",")) {
            String name = group.trim();
            if (name.isEmpty() || name.length() > 64 || workers.containsKey(name)) {
                throw new IllegalArgumentException("质量 Worker 分组名称为空、重复或过长");
            }
            workers.put(name, new ThreadPoolExecutor(gateConcurrency, gateConcurrency, 0, TimeUnit.SECONDS,
                    new SynchronousQueue<>(), Thread.ofPlatform().daemon(true).inheritInheritableThreadLocals(false)
                            .name("quality-worker-" + name + "-", 1).factory()));
        }
        gateHeartbeat = ThreadPoolUtils.newDaemonScheduler(1, "quality-gate-heartbeat");
        dispatchPoller = ThreadPoolUtils.newDaemonScheduler(1, "quality-worker-poll");
        executor = new java.util.concurrent.ThreadPoolExecutor(2, 8, 60,
                java.util.concurrent.TimeUnit.SECONDS, new java.util.concurrent.ArrayBlockingQueue<>(64),
                Thread.ofPlatform().daemon(true).inheritInheritableThreadLocals(false)
                        .name("quality-task-", 1).factory(), new java.util.concurrent.ThreadPoolExecutor.CallerRunsPolicy());
    }

    /** 各节点只监听本机订阅的持久队列；业务 cron 仍由 XXL-Job 触发。 */
    @org.springframework.context.event.EventListener(org.springframework.boot.context.event.ApplicationReadyEvent.class)
    public void startWorkers() {
        dispatchPoller.scheduleWithFixedDelay(this::dispatchReady, 0, 2, TimeUnit.SECONDS);
    }

    /**
     * 释放质量任务持有的运行资源。
     */
    @PreDestroy
    public void destroy() {
        executor.shutdownNow();
        if (dispatchPoller != null) {
            dispatchPoller.shutdownNow();
        }
        workers.values().forEach(ThreadPoolExecutor::shutdownNow);
        if (gateHeartbeat != null) {
            gateHeartbeat.shutdownNow();
        }
    }

    /**
     * 判断质量任务是否处于运行状态。
     */
    public boolean isRunning(Long taskId) {
        return instanceMapper.selectCount(
                new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<QualityTaskInstanceDO>()
                        .eq(QualityTaskInstanceDO::getTaskId, taskId)
                        .in(QualityTaskInstanceDO::getInstanceStatus,
                                QualityTaskInstanceDO.STATUS_QUEUED, QualityTaskInstanceDO.STATUS_RUNNING)) > 0;
    }

    /**
     * 提交任务执行：创建实例并异步执行
     *
     * @return 实例编号；任务已在运行时返回 null
     */
    public Long submit(QualityTaskDO task, String runType, String execUser) {
        Long executionUserId = QualityTaskInstanceDO.RUN_TYPE_SCHEDULE.equals(runType) ? task.getOwnerUserId()
                : cn.iocoder.yudao.framework.security.core.util.SecurityFrameworkUtils.getLoginUserId();
        gateAuthorization.require(task.getId(), executionUserId);
        LocalDateTime now = LocalDateTime.now();
        int runNo = Math.toIntExact(instanceMapper.selectCountByTaskId(task.getId())) + 1;
        String snapshot = QualityTaskInstanceDO.RUN_TYPE_SCHEDULE.equals(runType)
                ? asAuthorizedExecutionUser(executionUserId, () -> snapshotTaskDefinition(task))
                : snapshotTaskDefinition(task);
        QualityTaskInstanceDO instance = QualityTaskInstanceDO.builder()
                .taskId(task.getId())
                .instanceName(task.getTaskName() + "-" + runNo + "-" + now.format(INSTANCE_TIME))
                .runType(runType)
                .instanceStatus(QualityTaskInstanceDO.STATUS_QUEUED)
                .definitionSnapshot(snapshot)
                .scheduleTime(QualityTaskInstanceDO.RUN_TYPE_SCHEDULE.equals(runType) ? now : null)
                .runCount(runNo)
                .execUser(execUser)
                .executionUserId(executionUserId)
                .totalCount(0L).passCount(0L).failCount(0L)
                .build();
        prepareDispatch(instance, task, LocalDateTime.now());
        instanceMapper.insert(instance);
        dispatchGate(instance.getId());
        return instance.getId();
    }

    // ==================== 任务执行 ====================

    /**
     * 执行质量任务处理流程，并维护相应运行结果。
     */
    private void execute(RunLease lease, GateDefinition definition) {
        QualityTaskDO task = definition.getTask();
        try {
            List<QualityCheckObjectDO> objects = definition.getObjects();
            List<QualityRuleDO> rules = definition.getRules();
            if (objects.isEmpty() || rules.isEmpty()) {
                finishInstance(lease, QualityTaskInstanceDO.STATUS_FAILED,
                        "任务未配置检查对象或检查规则", List.of(), null);
                return;
            }
            // 数据源连接信息按连接编号解析一次
            Map<Long, MasterDatabaseResolver.ConnectionInfo> connMap = new LinkedHashMap<>();
            for (QualityCheckObjectDO object : objects) {
                connMap.computeIfAbsent(object.getDatasourceConnId(),
                        connId -> databaseResolver.resolve(connId, QUALITY_CHECK_OBJECT_NOT_EXISTS));
            }
            // 只复用本实例已提交的规则结果及问题明细，避免重试重复统计或写入。
            List<QualityAuditLogDO> previous = lease.attempt() > 1
                    ? auditLogMapper.selectListByInstanceId(lease.instanceId()) : List.of();
            List<QualityAuditLogDO> auditLogs = Collections.synchronizedList(new ArrayList<>(previous));
            if (QualityTaskDO.STRATEGY_PARALLEL.equals(task.getExecuteStrategy()) && objects.size() > 1) {
                // 并行策略：按检查对象并行执行，各自独立建连

                var scopedExecutor = new DelegatingSecurityContextExecutor(executor);
                List<CompletableFuture<Void>> futures = objects.stream()
                        .map(object -> CompletableFuture.runAsync(() ->
                                executeObject(lease, task, connMap.get(object.getDatasourceConnId()),
                                        object, rules, auditLogs, definition.getEtlBatchScope()), scopedExecutor))
                        .toList();
                CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).join();
            } else {
                // 串行策略（默认）
                for (QualityCheckObjectDO object : objects) {
                    executeObject(lease, task, connMap.get(object.getDatasourceConnId()),
                            object, rules, auditLogs, definition.getEtlBatchScope());
                }
            }
            List<QualityAuditLogDO> results = new ArrayList<>(auditLogs);
            if (results.stream().anyMatch(row -> QualityAuditLogDO.RESULT_ERROR.equals(row.getResultType()))
                    && retry(lease, task)) {
                return;
            }
            QualityAlertDO alert = buildAlert(task, results, rules);
            if (finishInstance(lease, QualityTaskInstanceDO.STATUS_SUCCESS, null, results, alert,
                    definition.getRuleWeights()) && alert != null) {
                notifyQualityAlert(task, alert.getAlertTitle(), alert.getIssueCount());
            }
        } catch (Exception ex) {
            Throwable failure = ex instanceof java.util.concurrent.CompletionException ? ex.getCause() : ex;
            if (failure instanceof LeaseLostException) {
                return;
            }
            log.warn("[execute][质量任务({}) 实例({}) 执行失败]", task.getId(), lease.instanceId(), ex);
            if (retry(lease, task)) {
                return;
            }
            finishInstance(lease, QualityTaskInstanceDO.STATUS_FAILED,
                    StrUtil.maxLength(ex.getMessage(), 480), List.of(), null);
        }
    }

    private boolean canRetry(RunLease lease, QualityTaskDO task) {
        return lease.attempt() <= Objects.requireNonNullElse(task.getRetryCount(), 0);
    }

    private boolean retry(RunLease lease, QualityTaskDO task) {
        if (!canRetry(lease, task)) {
            return false;
        }
        LocalDateTime dueAt = LocalDateTime.now().plusMinutes(Objects.requireNonNullElse(task.getRetryInterval(), 0));
        requeue(lease, dueAt, "第 " + lease.attempt() + " 次执行出错，等待重试", lease.attempt());
        return true;
    }

    private record RuleKey(Long ruleId, Long evaluationId) { }

    /**
     * 执行单个检查对象下的全部规则（独立建连，串/并行策略共用）
     */
    private void executeObject(RunLease lease, QualityTaskDO task,
            MasterDatabaseResolver.ConnectionInfo conn,
            QualityCheckObjectDO object, List<QualityRuleDO> rules,
            List<QualityAuditLogDO> auditLogs, EtlBatchScope etlBatchScope) {
        Set<RuleKey> completed = new HashSet<>();
        synchronized (auditLogs) {
            for (var result : auditLogs) {
                if (Objects.equals(result.getCheckObjectId(), object.getId())) {
                    completed.add(new RuleKey(result.getRuleId(), result.getEvaluationId()));
                }
            }
        }
        rules = rules.stream().filter(rule -> rule.getExecutionObjectId() == null
                        || Objects.equals(rule.getExecutionObjectId(), object.getId()))
                .filter(rule -> !completed.contains(new RuleKey(rule.getId(), rule.getExecutionEvaluationId())))
                .toList();
        if (rules.isEmpty()) {
            return;
        }
        // 使用元数据及复检凭据采用的同一个已解析并固定的驱动，不回退到类路径驱动。
        try (var dataSource = databaseResolver.createDataSource(conn)) {
            for (QualityRuleDO rule : rules) {
                validateStandardRelation(conn, object, rule);
            }
            try (Connection connection = dataSource.getConnection()) {
                for (QualityRuleDO rule : rules) {
                    auditLogs.add(executeRule(lease, task, connection, conn, object, rule, etlBatchScope));
                    completed.add(new RuleKey(rule.getId(), rule.getExecutionEvaluationId()));
                }
            }
        } catch (LeaseLostException | ResultWriteException ex) {
            throw ex;
        } catch (Exception ex) {
            // 单对象建连失败：为其全部规则补记出错结果，不中断其他对象
            if (conn.getSourceGenerationPin() == null) {
                log.warn("[executeObject][任务({}) 对象({}) 连接失败]", task.getId(), object.getId(), ex);
            } else {
                log.warn("[executeObject][任务({}) 对象({}) 连接失败] {}", task.getId(), object.getId(),
                        managedReadFailure(ex));
            }
            for (QualityRuleDO rule : rules) {
                if (completed.contains(new RuleKey(rule.getId(), rule.getExecutionEvaluationId()))) {
                    continue;
                }
                QualityAuditLogDO auditLog = QualityAuditLogDO.builder()
                        .instanceId(lease.instanceId()).taskId(task.getId())
                        .ruleId(rule.getId()).evaluationId(rule.getExecutionEvaluationId()).ruleName(rule.getRuleName())
                        .ruleType(rule.getRuleType())
                        .checkObjectId(object.getId()).tableName(object.getTableName())
                        .checkTime(LocalDateTime.now())
                        .totalCount(0L).failCount(0L).passRate(BigDecimal.ZERO)
                        .resultType(QualityAuditLogDO.RESULT_ERROR)
                        .errorDetail("数据源连接失败：" + (conn.getSourceGenerationPin() == null
                                ? StrUtil.maxLength(ex.getMessage(), 1500) : managedReadFailure(ex)))
                        .build();
                writeRuleResult(lease, task, auditLog, List.of());
                auditLogs.add(auditLog);
            }
        }
    }

    /** 受管源端的数据库厂商诊断不得暴露账号、端点、SQL 或嵌套异常原因。 */
    private static String managedReadFailure(Throwable failure) {
        Throwable current = failure;
        for (int depth = 0; current != null && depth < 8; depth++, current = current.getCause()) {
            if (current instanceof java.sql.SQLException sql) {
                String state = sql.getSQLState();
                if (state == null || !state.matches("[A-Z0-9]{5}")) {
                    state = "UNKNOWN";
                }
                return "受管源读取失败 [SQLState=" + state + ", vendorCode=" + sql.getErrorCode() + "]";
            }
        }
        return "受管源读取失败，请按任务/实例编号检查源库状态与部署配置";
    }

    /**
     * 加载检查对象。
     */
    private List<QualityCheckObjectDO> loadCheckObjects(Long taskId) {
        List<Long> objectIds = taskObjectMapper.selectListByTaskId(taskId).stream()
                .map(QualityTaskObjectDO::getObjectId).toList();
        return objectIds.isEmpty() ? List.of() : checkObjectMapper.selectBatchIds(objectIds);
    }

    private GateDefinition loadDefinition(QualityTaskDO task, List<QualityCheckObjectDO> objects) {
        var definition = new GateDefinition();
        definition.setObjects(objects);
        Map<Long, BigDecimal> weights = task.getRuleSetId() == null ? null
                : QualityRuleSetScore.weights(ruleSetItemMapper.selectListByRuleSetId(task.getRuleSetId()));
        definition.setRuleWeights(weights);
        definition.setRules(loadRules(task, objects, weights));
        return definition;
    }

    /**
     * 显式规则按原配置执行；标准模板按检查对象的当前数据元展开，随后整体冻结。
     */
    private List<QualityRuleDO> loadRules(QualityTaskDO task, List<QualityCheckObjectDO> objects,
            Map<Long, BigDecimal> ruleWeights) {
        if (evaluationService != null && evaluationService.count(task.getId()) > 0) {
            return evaluationService.executionRules(task.getId());
        }
        List<Long> ruleIds = taskRuleMapper.selectListByTaskId(task.getId()).stream()
                .map(QualityTaskRuleDO::getRuleId).toList();
        if (ruleIds.isEmpty() && ruleWeights != null) {
            ruleIds = List.copyOf(ruleWeights.keySet());
        }
        List<QualityRuleDO> configured = ruleIds.isEmpty() ? List.of() : ruleMapper.selectBatchIds(ruleIds).stream()
                .filter(rule -> Objects.equals(rule.getStatus(), QualityRuleDO.STATUS_ENABLE))
                .toList();
        if (StandardQualityRuleMaterializer.ASSET_TASK_CATEGORY.equals(task.getTaskCategory())) {
            return currentStandardRules.assetExecution(task, objects, configured);
        }
        return standardRuleBindings.resolveForExecution(task, objects, configured);
    }

    /**
     * 执行单条规则并写检测结果；失败且未关闭「采集问题明细」时留存定位记录
     */
    private QualityAuditLogDO executeRule(RunLease lease, QualityTaskDO task, Connection connection,
            MasterDatabaseResolver.ConnectionInfo conn,
            QualityCheckObjectDO object, QualityRuleDO rule,
            EtlBatchScope etlBatchScope) {
        Long instanceId = lease.instanceId();
        LocalDateTime checkTime = LocalDateTime.now();
        long startMs = System.currentTimeMillis();
        QualityAuditLogDO auditLog = QualityAuditLogDO.builder()
                .instanceId(instanceId).taskId(task.getId())
                .ruleId(rule.getId()).evaluationId(rule.getExecutionEvaluationId()).ruleName(rule.getRuleName())
                .ruleType(rule.getRuleType())
                .checkObjectId(object.getId()).tableName(object.getTableName())
                .groupName(StrUtil.blankToDefault(task.getGroupField(), null))
                .checkTime(checkTime)
                .totalCount(0L).failCount(0L).passRate(BigDecimal.ZERO)
                .resultType(QualityAuditLogDO.RESULT_PASS)
                .build();
        AuditSqlGenerator generator = auditSqlRegistry.getGenerator(rule.getStrategyKey());
        boolean customSql = generator == null && StrUtil.isNotBlank(rule.getRuleContent())
                && StrUtil.startWithIgnoreCase(rule.getRuleContent().trim(), "SELECT");
        if (generator == null && (!customSql || etlBatchScope != null)) {
            auditLog.setResultType(QualityAuditLogDO.RESULT_ERROR);
            auditLog.setErrorDetail("规则未配置引擎策略（strategyKey）或自定义查询 SQL，无法执行");
            auditLog.setCostMs(System.currentTimeMillis() - startMs);
            writeRuleResult(lease, task, auditLog, List.of());
            return auditLog;
        }
        // 单次尝试使用独立读取快照，技术错误由实例队列按配置间隔重试。
        LocalDate bizDate = businessDate(instanceId, checkTime);
        auditLog.setBizDate(bizDate);
        String whereTemplate = null;
        long[] counts = null;
        String locationSql = null;
        AuditRuleContext context = null;
        QualityKeyDefinition keyDefinition = QualityKeyDefinition.from(Map.of());
        Exception lastError = null;
        QualitySyncEvidenceCollector.Observation syncBefore = null;
        OrgRead orgRead = null;
        String pkValue = null;
        try {
            Map<String, Object> ruleParameters = parseParams(rule);
            keyDefinition = QualityKeyDefinition.from(ruleParameters);
            LocalDateTime readStartedAt = LocalDateTime.now();
            QualityReadEvidence.KeyScope keyScope = null;
            syncBefore = syncEvidenceCollector == null ? null
                    : syncEvidenceCollector.observe(instanceId, task.getId(), conn, object);
            // RPC 观察在目标快照外；组件拥有读取事务，业务模块只编排领域查询。
            try (var readSnapshot = openReadSnapshot(connection, conn)) {
                String relationBefore = null;
                boolean relationUnproven = false;
                if (generator != null) {
                    try {
                        relationBefore = dbSwitchRuntime.products().metadata(conn.getProductType())
                                .queryRelationFingerprint(connection, physicalRuleTableName(conn, object, rule),
                                        conn.getSourceGenerationPin());
                    } catch (java.sql.SQLFeatureNotSupportedException unsupported) {
                        // 未验证的产品/关系或身份读取权限不足仍可做普通质检，但不能自动验收。
                        relationUnproven = true;
                    }
                }
                if (generator != null) {
                    cn.iocoder.yudao.framework.quality.core.audit.AuditSqlDialect.validateConnection(connection,
                            conn.getProductType());
                    context = buildContext(conn, object, rule);
                    // Where 条件中的 ${bizdate} 等变量按本次实例的业务日期替换；指标口径仍按模板计算
                    whereTemplate = context.getWhereClause();
                    context.setWhereClause(AuditWhereVariables.render(whereTemplate, bizDate));
                    boolean metadata = generator.getExecutionMode() == AuditSqlGenerator.ExecutionMode.METADATA;
                    boolean metric = generator.getExecutionMode() == AuditSqlGenerator.ExecutionMode.METRIC;
                    if (metadata && etlBatchScope != null) {
                        throw new IllegalArgumentException("结构与元信息稽查不能用于 ETL 行准入");
                    }
                    if (metric && etlBatchScope != null) {
                        throw new IllegalArgumentException("表级指标检测不能用于 ETL 行准入");
                    }
                    if (metadata || "RECORD_COMPLETENESS_VALIDATION".equals(generator.getStrategyKey())) {
                        evaluationService.populateMetadata(connection, context, generator);
                    }
                    if (etlBatchScope != null) {
                        if ("RECORD_COMPLETENESS_VALIDATION".equals(generator.getStrategyKey())) {
                            var excluded = java.util.Set.of(
                                    cn.iocoder.yudao.framework.dbswitch.core.service.RestrictedSelectGuard.quotePhysicalIdentifier(
                                            conn.getProductType(), etlBatchScope.getBatchColumn()),
                                    cn.iocoder.yudao.framework.dbswitch.core.service.RestrictedSelectGuard.quotePhysicalIdentifier(
                                            conn.getProductType(), etlBatchScope.getStatusColumn()));
                            var business = context.resolveColumns().stream()
                                    .filter(field -> !excluded.contains(field)).toList();
                            if (business.isEmpty()) {
                                throw new IllegalArgumentException("整记录检查没有非主键业务字段");
                            }
                            context.setColumns(business);
                            context.setColumn(business.getFirst());
                        }
                        context.addTextEqualsScope(etlBatchScope.getBatchColumn(), etlBatchScope.getBatchValue());
                        context.addTextInScope(etlBatchScope.getStatusColumn(),
                                etlBatchScope.getAdmittedStatuses());
                    }
                    List<?> checkFields = rule.getExecutionEvaluationId() != null
                            && ruleParameters.get(
                            "columns") instanceof List<?> fields ? fields : context.resolveColumns();
                    auditLog.setCheckField(StrUtil.blankToDefault(CollUtil.join(checkFields, ","), "整表"));
                    if (metadata) {
                        auditLog.setCheckField("表结构（计数单位：字段）");
                    }
                    if (metric) {
                        auditLog.setCheckField("表行数");
                    }
                    String countSql = generator.buildCountSql(context);
                    AuditKeySnapshot snapshot = null;
                    if (!metadata && !metric && keyDefinition.configured() && keyDefinition.valid()) {
                        try {
                            snapshot = keyDefinition.composite()
                                    ? AuditKeySnapshot.readComposite(connection, generator, context,
                                    keyDefinition.columns(),
                                    AuditKeySnapshot.MAX_KEYS, QUERY_TIMEOUT_SECONDS)
                                    : AuditKeySnapshot.read(connection, generator, context, keyDefinition.column(),
                                    AuditKeySnapshot.MAX_KEYS, QUERY_TIMEOUT_SECONDS);
                            keyScope = QualityReadEvidence.keyScope(keyDefinition, snapshot);
                        } catch (UnsupportedOperationException ignored) {
                            // 未验证产品/复杂键/非行级策略仍执行原统计，但不声称有逐行覆盖证明。
                        }
                    }
                    if (snapshot != null && snapshot.total() >= 0) {
                        countSql = snapshot.sql();
                        counts = new long[]{snapshot.total(), snapshot.fail()};
                    } else {
                        // 超限不使用部分计数。普通统计可继续，但不完整凭证不会被用于验收通过。
                        counts = queryCounts(connection, countSql);
                    }
                    if (etlBatchScope != null && counts[0] != etlBatchScope.getAdmittedRowCount()) {
                        throw new IllegalStateException("ETL批次准入行数与实际受检范围不一致");
                    }
                    auditLog.setResultSql(countSql);
                    locationSql = metric ? null : generator.buildErrorDataSql(context, ISSUE_DETAIL_LIMIT);
                } else {
                    // 自定义 SQL 规则：规则内容即「问题行查询」，命中行计为失败
                    String errorSql = "SELECT COUNT(*) FROM (" + StrUtil.removeSuffix(
                            rule.getRuleContent().trim(), ";") + ") t__";
                    String totalSql = "SELECT COUNT(*) FROM " + object.getTableName();
                    auditLog.setResultSql(errorSql);
                    long errorCount = querySingleCount(connection, errorSql);
                    long totalCount = querySingleCount(connection, totalSql);
                    counts = new long[]{totalCount, errorCount};
                    locationSql = rule.getRuleContent().trim();
                }
                // finishedAt 继续表示基础统计结束，保留旧机构凭证时序契约；快照包含后续读取。
                LocalDateTime countFinishedAt = LocalDateTime.now();
                // 基础计数、机构计数与展示用主键在同一规则快照内完成。
                boolean metadata = generator != null && generator.getExecutionMode() == AuditSqlGenerator.ExecutionMode.METADATA;
                boolean metric = generator != null && generator.getExecutionMode() == AuditSqlGenerator.ExecutionMode.METRIC;
                orgRead = metadata || metric ? null
                        : readOrgCounts(connection, task, rule, generator, context, readSnapshot);
                if (counts[1] > 0 && shouldCollectIssueDetail(rule.getCollectIssueDetail())
                        && !metadata && keyDefinition.valid() && !keyDefinition.composite()) {
                    try (var checkpoint = readSnapshot == null ? null : readSnapshot.checkpoint()) {
                        pkValue = collectPkValues(connection, locationSql, keyDefinition.column(), task.getId(),
                                instanceId);
                    }
                }
                String relationAfter = relationBefore == null ? null
                        : dbSwitchRuntime.products().metadata(conn.getProductType())
                        .queryRelationFingerprint(connection, physicalRuleTableName(conn, object, rule),
                                conn.getSourceGenerationPin());
                if (relationBefore != null && !relationBefore.equals(relationAfter)) {
                    throw new IllegalStateException("Relation changed during quality read");
                }
                QualityReadEvidence read = QualityReadEvidence.capture(conn, object,
                        auditLog.getResultSql(), generator != null, readStartedAt, countFinishedAt);
                if (relationAfter != null) {
                    read.setSchemaVersion(QualityReadEvidence.RELATION_SCHEMA_VERSION);
                    read.setRelationFingerprint(relationAfter);
                } else if (relationUnproven) {
                    read.setCoverage("RELATION_UNPROVEN");
                }
                if (metadata) {
                    read.setCoverage("METADATA_COLUMNS");
                }
                if (ruleParameters.containsKey("pkColumns")) {
                    read.setSchemaVersion(relationAfter == null ? 2 : QualityReadEvidence.COMPOSITE_SCHEMA_VERSION);
                }
                read.setKeyScope(keyScope);
                if (orgRead != null) {
                    read.setOrgScope(orgRead.evidence());
                }
                if (readSnapshot != null) {
                    read.setSnapshotScope(readSnapshot.evidence());
                }
                read.setCommitScope(QualitySyncEvidenceCollector.inspectCommits(syncBefore, readSnapshot));
                read.setCommitRangeScope(QualitySyncEvidenceCollector.inspectCommitRanges(syncBefore, readSnapshot,
                        object.getTableName()));
                auditLog.setReadEvidence(JsonUtils.toJsonString(read));
            } // 快照复验、只读回滚和连接恢复失败也进入本轮失败分支，不留下成功凭证。
        } catch (Exception ex) {
            auditLog.setReadEvidence(null);
            lastError = ex;
            if (conn.getSourceGenerationPin() == null) {
                log.warn("[executeRule][任务({}) 规则({}) 表({}) 第 {} 次执行出错]",
                        task.getId(), rule.getId(), object.getTableName(), lease.attempt(), ex);
            } else {
                log.warn("[executeRule][任务({}) 规则({}) 实例({}) 第 {} 次执行出错] {}",
                        task.getId(), rule.getId(), instanceId, lease.attempt(), managedReadFailure(ex));
            }
        }
        if (lastError != null || counts == null) {
            auditLog.setResultType(QualityAuditLogDO.RESULT_ERROR);
            auditLog.setErrorDetail(StrUtil.maxLength(
                    lastError == null ? "执行被中断" : conn.getSourceGenerationPin() == null
                            ? lastError.getMessage() : managedReadFailure(lastError), 2000));
            auditLog.setCostMs(System.currentTimeMillis() - startMs);
            writeRuleResult(lease, task, auditLog, List.of());
            return auditLog;
        }
        long total = counts[0];
        long fail = counts[1];
        boolean metricRule = generator != null && generator.getExecutionMode() == AuditSqlGenerator.ExecutionMode.METRIC;
        if (metricRule) {
            try {
                applyRowCountVerdict(task, object, rule, context, whereTemplate, auditLog, total, checkTime);
                fail = auditLog.getFailCount();
            } catch (RuntimeException invalid) {
                auditLog.setResultType(QualityAuditLogDO.RESULT_ERROR);
                auditLog.setErrorDetail(StrUtil.maxLength("表行数波动判定失败：" + invalid.getMessage(), 2000));
                auditLog.setCostMs(System.currentTimeMillis() - startMs);
                writeRuleResult(lease, task, auditLog, List.of());
                return auditLog;
            }
        } else {
            auditLog.setTotalCount(total);
            auditLog.setFailCount(fail);
            auditLog.setPassRate(rate(total - fail, total));
            if (total <= 0) {
                auditLog.setResultType(QualityAuditLogDO.RESULT_SKIPPED);
                auditLog.setErrorDetail("无样本，不产生合格结论");
            } else {
                auditLog.setResultType(judgeFail(rule, total, fail)
                        ? QualityAuditLogDO.RESULT_FAIL : QualityAuditLogDO.RESULT_PASS);
            }
            auditLog.setIndexValue(String.valueOf(fail));
        }
        QualityReadEvidence finalRead = JsonUtils.parseObject(auditLog.getReadEvidence(), QualityReadEvidence.class);
        // 最后一个批次观察覆盖基础计数和机构分组读取，不能在机构读取之前结束观察区间。
        if (finalRead != null) {
            var syncAfter = syncEvidenceCollector == null ? null
                    : syncEvidenceCollector.observe(instanceId, task.getId(), conn, object);
            finalRead.setSyncScope(QualitySyncEvidenceCollector.combine(syncBefore, syncAfter));
            if (finalRead.getCommitScope() != null && !Objects.equals(syncBefore, syncAfter)) {
                finalRead.setCommitScope(
                        QualitySyncEvidenceCollector.ReadCommits.unavailable("BATCH_CHANGED_DURING_READ"));
            }
            if (finalRead.getCommitRangeScope() != null && !Objects.equals(syncBefore, syncAfter)) {
                finalRead.setCommitRangeScope(
                        QualitySyncEvidenceCollector.ReadRanges.unavailable("BATCH_CHANGED_DURING_READ"));
            }
            auditLog.setReadEvidence(JsonUtils.toJsonString(finalRead));
        }
        auditLog.setCostMs(System.currentTimeMillis() - startMs);
        List<QualityIssueDataDO> issues = new ArrayList<>();
        if (!metricRule && fail > 0 && shouldCollectIssueDetail(rule.getCollectIssueDetail())) {
            // 主键留存：规则参数配置了 pkColumn 时留存问题行主键值（表外留存，不复制业务数据）
            // 复合键不塞进旧单列 CSV 展示字段；覆盖证明使用有序元组摘要。
            // 全部合计口径留存
            issues.add(QualityIssueDataDO.builder()
                    .instanceId(instanceId)
                    .taskId(task.getId()).ruleId(rule.getId()).objectId(object.getId())
                    .tableName(object.getTableName()).checkField(auditLog.getCheckField())
                    .statScope(QualityIssueDataDO.SCOPE_ALL)
                    .issueCount(fail).pkValue(pkValue).locationSql(locationSql)
                    .issueStatus(QualityIssueDataDO.STATUS_UNPROCESSED)
                    .checkTime(checkTime)
                    .build());
            // 机构口径留存（任务配置了机构标识字段时）
        }
        // 使用刚才同一次机构统计，不二次查询而把变化后的结果关联到旧读取凭证。
        if (shouldCollectIssueDetail(rule.getCollectIssueDetail()) && orgRead != null) {
            collectOrgIssues(instanceId, task, object, rule, generator, context, auditLog, checkTime, orgRead, issues);
        }
        writeRuleResult(lease, task, auditLog, issues);
        return auditLog;
    }

    /**
     * 表行数波动判定：按同一任务、检查对象与口径取历史基准（保存任务会重建评测，不按评测编号区分），计入一个检查项。
     *
     * <p>通过计 1/0，不通过计 1/1；没有历史基准且未违反固定区间时记为“跳过”（0/0），只保存本次行数供下次比较。
     * 行数写入 metric_value 与 indexValue，判定说明写入 errorDetail。表级指标不产生问题行。</p>
     */
    private void applyRowCountVerdict(QualityTaskDO task, QualityCheckObjectDO object, QualityRuleDO rule,
            AuditRuleContext context, String whereTemplate, QualityAuditLogDO auditLog, long rowCount,
            LocalDateTime checkTime) {
        RowCountFluctuation.Config config = RowCountFluctuation.parse(RowCountFluctuation.pick(context.getConfig()));
        // 口径按 Where 模板计算：含 ${bizdate} 的条件每天取值不同，但仍是同一口径，可逐日比较
        String scope = cn.hutool.crypto.digest.DigestUtil.sha256Hex(context.getTableName() + "\n"
                + StrUtil.nullToEmpty(whereTemplate));
        RowCountFluctuation.Verdict verdict;
        if (config.dynamic()) {
            List<BigDecimal> history = auditLogMapper.selectMetricHistory(task.getId(), object.getId(),
                    RowCountFluctuationGenerator.METRIC_KEY, scope,
                    checkTime, config.sameWeekday() ? checkTime.getDayOfWeek().getValue() : null,
                    config.historySize());
            verdict = RowCountFluctuation.evaluateDynamic(config, rowCount, history);
        } else {
            RowCountFluctuation.Window window = config.baselineWindow(checkTime);
            QualityAuditLogDO baseline = auditLogMapper.selectMetricBaseline(task.getId(), object.getId(),
                    RowCountFluctuationGenerator.METRIC_KEY, scope,
                    window.before(), window.target(), window.from(), window.to());
            verdict = RowCountFluctuation.evaluate(config, rowCount,
                    baseline == null ? null : baseline.getMetricValue().longValueExact(),
                    baseline == null ? null : baseline.getCheckTime());
        }
        auditLog.setMetricKey(RowCountFluctuationGenerator.METRIC_KEY);
        auditLog.setMetricValue(BigDecimal.valueOf(rowCount));
        auditLog.setMetricScope(scope);
        auditLog.setMetricLower(verdict.lowerBound());
        auditLog.setMetricUpper(verdict.upperBound());
        auditLog.setIndexValue(String.valueOf(rowCount));
        auditLog.setErrorDetail(StrUtil.maxLength(verdict.message(), 2000));
        switch (verdict.status()) {
            case PASS -> {
                auditLog.setTotalCount(1L);
                auditLog.setFailCount(0L);
                auditLog.setPassRate(rate(1, 1));
                auditLog.setResultType(QualityAuditLogDO.RESULT_PASS);
            }
            case FAIL -> {
                auditLog.setTotalCount(1L);
                auditLog.setFailCount(1L);
                auditLog.setPassRate(rate(0, 1));
                auditLog.setResultType(QualityAuditLogDO.RESULT_FAIL);
            }
            case NO_BASELINE -> {
                auditLog.setTotalCount(0L);
                auditLog.setFailCount(0L);
                auditLog.setPassRate(BigDecimal.ZERO);
                auditLog.setResultType(QualityAuditLogDO.RESULT_SKIPPED);
            }
        }
    }

    /**
     * 业务日期：实例调度时间（无则开始时间、本次检测时间）的前一天，用于替换 Where 条件中的 ${bizdate} 等变量。
     */
    private LocalDate businessDate(Long instanceId, LocalDateTime checkTime) {
        QualityTaskInstanceDO instance = instanceMapper == null || instanceId == null ? null
                : instanceMapper.selectById(instanceId);
        LocalDateTime base = instance == null ? null
                : instance.getScheduleTime() != null ? instance.getScheduleTime()
                : instance.getFirstStartTime() != null ? instance.getFirstStartTime() : instance.getStartTime();
        return (base == null ? checkTime : base).toLocalDate().minusDays(1);
    }

    /**
     * 为质量检查打开具有明确读取边界的数据快照。
     */
    private ReadSnapshot openReadSnapshot(
            Connection connection, MasterDatabaseResolver.ConnectionInfo conn) throws java.sql.SQLException {
        try {
            return dbSwitchRuntime.products().metadata(conn.getProductType())
                    .openReadSnapshot(connection, QUERY_TIMEOUT_SECONDS);
        } catch (java.sql.SQLFeatureNotSupportedException unsupported) {
            // 未验证产品保留既有普通质检，不生成快照凭证；PG 初始化/权限/网络失败不走降级。
            return null;
        }
    }

    /**
     * 未显式关闭时留存问题定位记录。历史规则库默认 0，由迁移纠正后再执行才会写入问题数据。
     */
    static boolean shouldCollectIssueDetail(Integer collectIssueDetail) {
        return !Objects.equals(collectIssueDetail, 0);
    }

    /**
     * 容差阈值判定（融合 DataQ）：规则 param_schema 支持
     * toleranceType=NONE（默认，失败数>0 即未通过）/ PASS_RATE（通过率低于 passRateLimit 才未通过）
     * / FAIL_COUNT（失败数超过 failCountLimit 才未通过）
     */
    private boolean judgeFail(QualityRuleDO rule, long total, long fail) {
        if (fail <= 0) {
            return false;
        }
        Map<String, Object> params = parseParams(rule);
        String type = String.valueOf(params.getOrDefault("toleranceType", "NONE"));
        if ("PASS_RATE".equalsIgnoreCase(type)) {
            double limit = toDouble(params.get("passRateLimit"), 100D);
            double passRate = total <= 0 ? 0 : (total - fail) * 100.0 / total;
            return passRate < limit;
        }
        if ("FAIL_COUNT".equalsIgnoreCase(type)) {
            long limit = (long) toDouble(params.get("failCountLimit"), 0D);
            return fail > limit;
        }
        return true;
    }

    private record OrgRow(String key, long total, long fail) {

    }

    private record OrgRead(QualityReadEvidence.OrgScope evidence, List<OrgRow> rows) {

    }

    /** 复用现有分组统计，只在完整读取后声明机构证据有效。原值仅供本次问题记录映射。 */
    private OrgRead readOrgCounts(Connection connection, QualityTaskDO task, QualityRuleDO rule,
            AuditSqlGenerator generator, AuditRuleContext context, ReadSnapshot readSnapshot) {
        if (StrUtil.isBlank(task.getOrgField()) || generator == null || context == null) {
            return null;
        }
        var evidence = new QualityReadEvidence.OrgScope();
        evidence.setSchemaVersion(1);
        evidence.setField(task.getOrgField().trim());
        evidence.setComplete(false);
        evidence.setStartedAt(LocalDateTime.now().toString());
        List<OrgRow> rows = new ArrayList<>();
        List<QualityReadEvidence.OrgCount> groups = new ArrayList<>();
        evidence.setGroups(groups);
        // 现有组件接收列标识符；这里限制为单一普通列，不允许表达式或任意 SQL 片段。
        if (!evidence.getField().matches("[A-Za-z_][A-Za-z0-9_]*")) {
            evidence.setReasonCode("ORG_FIELD_UNSUPPORTED");
            evidence.setFinishedAt(LocalDateTime.now().toString());
            return new OrgRead(evidence, rows);
        }
        QualityKeyDefinition keyDefinition = QualityKeyDefinition.from(parseParams(rule));
        if (keyDefinition.configured()) {
            try (var checkpoint = readSnapshot == null ? null : readSnapshot.checkpoint()) {
                if (!keyDefinition.valid()) {
                    throw new UnsupportedOperationException("Invalid key configuration");
                }
                var snapshot = keyDefinition.composite()
                        ? AuditKeySnapshot.readGroupedComposite(connection, generator, context, keyDefinition.columns(),
                        evidence.getField(), AuditKeySnapshot.MAX_KEYS, QualityReadEvidence.MAX_ORG_GROUPS,
                        QUERY_TIMEOUT_SECONDS)
                        : AuditKeySnapshot.readGrouped(connection, generator, context, keyDefinition.column(),
                        evidence.getField(), AuditKeySnapshot.MAX_KEYS, QualityReadEvidence.MAX_ORG_GROUPS,
                        QUERY_TIMEOUT_SECONDS);
                if (snapshot.complete()) {
                    if (snapshot.groupEncoding() != null) {
                        evidence.setSchemaVersion(2);
                        evidence.setGroupEncoding(snapshot.groupEncoding());
                        evidence.setGroupJdbcType(snapshot.groupJdbcType());
                    }
                    evidence.setSqlHash(cn.hutool.crypto.digest.DigestUtil.sha256Hex(snapshot.sql()));
                    for (var group : snapshot.groups()) {
                        var counts = group.snapshot();
                        String groupHash = cn.hutool.crypto.digest.DigestUtil.sha256Hex(group.key());
                        var keys = QualityReadEvidence.keyScope(keyDefinition, counts);
                        keys.setGroupKeyHash(groupHash);
                        rows.add(new OrgRow(group.key(), counts.total(), counts.fail()));
                        groups.add(new QualityReadEvidence.OrgCount(groupHash, counts.total(), counts.fail(),
                                judgeFail(rule, counts.total(), counts.fail())
                                        ? QualityAuditLogDO.RESULT_FAIL : QualityAuditLogDO.RESULT_PASS, keys));
                    }
                    evidence.setComplete(true);
                    evidence.setFinishedAt(LocalDateTime.now().toString());
                    return new OrgRead(evidence, rows);
                }
                evidence.setKeyCaptureReason(snapshot.reasonCode());
            } catch (UnsupportedOperationException ex) {
                evidence.setKeyCaptureReason("KEY_SCOPE_UNSUPPORTED");
            } catch (Exception ex) {
                evidence.setKeyCaptureReason("KEY_READ_FAILED");
                log.warn("[readOrgCounts][任务({}) 规则({}) 机构主键统计失败，异常类型({})]",
                        task.getId(), rule.getId(), ex.getClass().getSimpleName());
            }
            // 不拼接部分键结果。回退只维持既有机构统计/问题留存，主键资格必须另行证明。
            rows.clear();
            groups.clear();
        }
        try (var checkpoint = readSnapshot == null ? null : readSnapshot.checkpoint();
             Statement statement = connection.createStatement()) {
            String sql = generator.buildGroupCountSql(context, evidence.getField());
            evidence.setSqlHash(cn.hutool.crypto.digest.DigestUtil.sha256Hex(sql));
            statement.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
            statement.setMaxRows(QualityReadEvidence.MAX_ORG_GROUPS + 1);
            boolean valid = true;
            int scanned = 0;
            Set<String> keys = new HashSet<>();
            try (ResultSet rs = statement.executeQuery(sql)) {
                while (rs.next()) {
                    if (++scanned > QualityReadEvidence.MAX_ORG_GROUPS) {
                        evidence.setReasonCode("ORG_LIMIT_EXCEEDED");
                        valid = false;
                        break;
                    }
                    String key = rs.getString(1);
                    long total = rs.getLong(2);
                    boolean nullTotal = rs.wasNull();
                    long failed = rs.getLong(3);
                    boolean nullFail = rs.wasNull();
                    // 未归属/过长/类型文本碰撞不能声称已完整覆盖；不截断键后再提供凭证。
                    if (StrUtil.isBlank(key) || key.length() > 64 || !keys.add(key)
                            || nullTotal || nullFail || total <= 0 || failed < 0 || failed > total) {
                        valid = false;
                        evidence.setReasonCode("ORG_COUNTS_INVALID");
                        continue;
                    }
                    rows.add(new OrgRow(key, total, failed));
                    groups.add(new QualityReadEvidence.OrgCount(cn.hutool.crypto.digest.DigestUtil.sha256Hex(key),
                            total, failed, judgeFail(rule, total, failed)
                            ? QualityAuditLogDO.RESULT_FAIL : QualityAuditLogDO.RESULT_PASS));
                }
            }
            evidence.setComplete(valid);
        } catch (Exception ex) {
            // 机构证据失败不抹掉全表检测，但不得留下可被采信的半份机构结果。
            evidence.setComplete(false);
            evidence.setReasonCode("ORG_READ_FAILED");
            groups.clear();
            rows.clear();
            log.warn("[readOrgCounts][任务({}) 规则({}) 机构统计失败，异常类型({})]",
                    task.getId(), rule.getId(), ex.getClass().getSimpleName());
        }
        evidence.setFinishedAt(LocalDateTime.now().toString());
        return new OrgRead(evidence, rows);
    }

    /**
     * 收集组织问题。
     */
    private void collectOrgIssues(Long instanceId, QualityTaskDO task,
            QualityCheckObjectDO object, QualityRuleDO rule,
            AuditSqlGenerator generator, AuditRuleContext context,
            QualityAuditLogDO auditLog, LocalDateTime checkTime, OrgRead read, List<QualityIssueDataDO> issues) {
        String orgField = task.getOrgField().trim();
        try {
            for (OrgRow row : read.rows()) {
                String groupKey = row.key();
                long groupFail = row.fail();
                if (groupFail <= 0) {
                    continue;
                }
                issues.add(QualityIssueDataDO.builder()
                        .instanceId(instanceId)
                        .taskId(task.getId()).ruleId(rule.getId()).objectId(object.getId())
                        .tableName(object.getTableName()).checkField(auditLog.getCheckField())
                        .statScope(QualityIssueDataDO.SCOPE_ORG)
                        .orgId(orgId(groupKey))
                        .regionCode(groupKey)
                        .issueCount(groupFail)
                        .locationSql(orgIssueLocationSql(generator, context, orgField, groupKey,
                                read.evidence().getGroupEncoding(), ISSUE_DETAIL_LIMIT))
                        .issueStatus(QualityIssueDataDO.STATUS_UNPROCESSED)
                        .checkTime(checkTime)
                        .build());
            }
        } catch (Exception ex) {
            // 机构定位失败时仍保留全表结果和可用的读取证据。
            log.warn("[collectOrgIssues][任务({}) 规则({}) 机构问题留存失败，异常类型({})]",
                    task.getId(), rule.getId(), ex.getClass().getSimpleName());
        }
    }

    /**
     * 从读取数据或对象上下文中解析组织编号。
     */
    private Long orgId(String key) {
        if (!key.matches("[0-9]+")) {
            return null;
        }
        try {
            return Long.valueOf(key);
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    /** 规则集回源仅允许按同一数据源版本与冻结生成器重新构造的只读问题查询。 */
    String ruleSetIssueSql(GateDefinition definition, QualityAuditLogDO audit,
            QualityCheckObjectDO object, QualityIssueDataDO issue) {
        if (audit.getRuleId() == null || !Objects.equals(audit.getRuleId(), issue.getRuleId())
                || definition.getRules() == null || definition.getEtlBatchScope() != null) {
            throw exception(QUALITY_ISSUE_ACCESS_FORBIDDEN);
        }
        var rules = definition.getRules().stream()
                .filter(rule -> Objects.equals(rule.getId(), audit.getRuleId())).toList();
        var evidence = JsonUtils.parseObject(audit.getReadEvidence(), QualityReadEvidence.class);
        if (rules.size() != 1 || evidence == null || !"FULL_PREDICATE".equals(evidence.getCoverage())
                || !Objects.equals(object.getDatasourceConnId(), evidence.getDatabaseId())) {
            throw exception(QUALITY_ISSUE_ACCESS_FORBIDDEN);
        }
        var rule = rules.getFirst();
        var generator = auditSqlRegistry.getGenerator(rule.getStrategyKey());
        if (generator == null || generator.getExecutionMode() != AuditSqlGenerator.ExecutionMode.ROW) {
            throw exception(QUALITY_ISSUE_ACCESS_FORBIDDEN);
        }
        var conn = databaseResolver.resolve(object.getDatasourceConnId(), QUALITY_CHECK_OBJECT_NOT_EXISTS);
        if (StrUtil.isBlank(evidence.getConfigurationRevision())
                || !Objects.equals(evidence.getConfigurationRevision(), conn.getConfigurationRevision())
                || !Objects.equals(evidence.getProductType(), conn.getProductType().name())
                || !Objects.equals(evidence.getDatabaseSchema(), conn.getSchema())) {
            throw exception(QUALITY_ISSUE_ACCESS_FORBIDDEN);
        }
        var context = buildContext(conn, object, rule);
        context.setWhereClause(AuditWhereVariables.render(context.getWhereClause(), audit.getBizDate()));
        String sql;
        if (QualityIssueDataDO.SCOPE_ORG.equals(issue.getStatScope())) {
            var scope = evidence.getOrgScope();
            if (scope == null || definition.getTask() == null || StrUtil.isBlank(definition.getTask().getOrgField())
                    || !Objects.equals(scope.getField(), definition.getTask().getOrgField().trim())
                    || StrUtil.isBlank(issue.getRegionCode())) {
                throw exception(QUALITY_ISSUE_ACCESS_FORBIDDEN);
            }
            sql = orgIssueLocationSql(generator, context, scope.getField(), issue.getRegionCode(),
                    scope.getGroupEncoding(), ISSUE_DETAIL_LIMIT);
        } else if (QualityIssueDataDO.SCOPE_ALL.equals(issue.getStatScope())) {
            sql = generator.buildErrorDataSql(context, ISSUE_DETAIL_LIMIT);
        } else {
            throw exception(QUALITY_ISSUE_ACCESS_FORBIDDEN);
        }
        if (!Objects.equals(sql, issue.getLocationSql())) {
            throw exception(QUALITY_ISSUE_ACCESS_FORBIDDEN);
        }
        return sql;
    }

    /** 集合边界先在原受检范围判定，再从问题集合筛选机构，避免重新估计机构内的四分位距。 */
    static String orgIssueLocationSql(AuditSqlGenerator generator, AuditRuleContext context,
            String field, String value, String encoding, int limit) {
        if ("NUMERIC_OUTLIER_VALIDATION".equals(generator.getStrategyKey())
                && "IQR".equals(context.getConfig().get("method"))) {
            String predicate = orgFilter(context, field, value, encoding);
            String errors = generator.buildErrorDataSql(context, Integer.MAX_VALUE);
            return context.database().limitGeneratedSelect("SELECT * FROM (" + errors
                    + ") qdata_org_errors WHERE " + predicate, limit);
        }
        return generator.buildErrorDataSql(cloneWithOrgFilter(context, field, value, encoding), limit);
    }

    /**
     * 构造质量检查使用的组织范围筛选条件。
     */
    private static String orgFilter(AuditRuleContext context, String field, String value, String encoding) {
        return AuditKeySnapshot.supportsTextGroupEncoding(context.getProductType().name(), encoding)
                ? context.products().metadata(context.getProductType())
                .textKeyProjection(null, field, AuditKeySnapshot.MAX_KEY_BYTES).equalitySql(value)
                : cn.iocoder.yudao.framework.dbswitch.core.service.RestrictedSelectGuard.quotePhysicalIdentifier(
                context.getProductType(), field)
                + " = '" + value.replace("'", "''") + "'";
    }

    /** 复制上下文；已验证产品的文本机构使用与凭证一致的精确 UTF-8 过滤。 */
    private static AuditRuleContext cloneWithOrgFilter(AuditRuleContext source, String orgField, String orgValue,
            String groupEncoding) {
        AuditRuleContext copy = new AuditRuleContext(source.products());
        copy.setProductType(source.getProductType());
        copy.setTableName(source.getTableName());
        copy.setColumn(source.getColumn());
        copy.setColumns(source.getColumns());
        copy.setConfig(source.getConfig());
        copy.setScopePredicates(source.getScopePredicates());
        String orgFilter = orgFilter(source, orgField, orgValue, groupEncoding);
        copy.setWhereClause(StrUtil.isBlank(source.getWhereClause())
                ? orgFilter : "(" + source.getWhereClause() + ") AND " + orgFilter);
        return copy;
    }

    /**
     * 留存问题行主键值：从错误明细 SQL 包一层只取主键列，最多 50 个，超长截断
     */
    private String collectPkValues(Connection connection, String errorRowsSql, String pkColumn, Long taskId,
            Long instanceId) {
        if (StrUtil.isBlank(pkColumn) || "null".equalsIgnoreCase(pkColumn)
                || StrUtil.isBlank(errorRowsSql)) {
            return null;
        }
        String sql = "SELECT " + pkColumn.trim() + " FROM ("
                + StrUtil.removeSuffix(errorRowsSql.trim(), ";") + ") t__pk";
        List<String> values = new ArrayList<>();
        try (Statement statement = connection.createStatement()) {
            statement.setMaxRows(50);
            statement.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
            try (ResultSet rs = statement.executeQuery(sql)) {
                while (rs.next() && values.size() < 50) {
                    Object value = rs.getObject(1);
                    if (value != null) {
                        values.add(String.valueOf(value));
                    }
                }
            }
        } catch (Exception ex) {
            log.warn("[collectPkValues][任务({}) 实例({}) 主键留存失败] {}", taskId, instanceId,
                    managedReadFailure(ex));
            return null;
        }
        return values.isEmpty() ? null : StrUtil.maxLength(String.join(",", values), 250);
    }

    /**
     * 解析质量任务的参数。
     */
    private Map<String, Object> parseParams(QualityRuleDO rule) {
        if (StrUtil.isBlank(rule.getParamSchema())) {
            return Map.of();
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> parsed = JsonUtils.parseObject(rule.getParamSchema(), Map.class);
        return parsed == null ? Map.of() : parsed;
    }

    /**
     * 转换浮点数。
     */
    private double toDouble(Object value, double defaultValue) {
        if (value == null) {
            return defaultValue;
        }
        try {
            return Double.parseDouble(String.valueOf(value));
        } catch (NumberFormatException ex) {
            return defaultValue;
        }
    }

    /**
     * 由规则参数（param_schema JSON）构建引擎执行上下文：
     * column/columns/where 为保留键，其余键作为策略配置
     */
    @SuppressWarnings("unchecked")
    private AuditRuleContext buildContext(MasterDatabaseResolver.ConnectionInfo conn,
            QualityCheckObjectDO object, QualityRuleDO rule) {
        if (rule.getExecutionEvaluationId() != null) {
            Map<String, Object> parameters = new java.util.LinkedHashMap<>(JsonUtils.parseMap(rule.getParamSchema()));
            var input = new cn.iocoder.yudao.module.governance.controller.admin.quality.vo.task.QualityTaskEvaluationSaveReqVO();
            input.setStrategyKey(rule.getStrategyKey());
            Object columns = parameters.remove("columns");
            input.setColumnNames(
                    columns instanceof List<?> values ? values.stream().map(String::valueOf).toList() : List.of());
            parameters.remove("column");
            Object where = parameters.remove("where");
            input.setWhereClause(where == null ? null : String.valueOf(where));
            // 参数已在保存时标准化，字符规则直接使用冻结的正则。
            if ("CHARACTER_VALIDATION".equals(rule.getStrategyKey())) {
                parameters.put("useRegex", true);
            }
            input.setConfig(parameters);
            return evaluationService.context(conn.getProductType(), object.getTableName(), input);
        }
        validateStandardRelation(conn, object, rule);
        Map<String, Object> params = new HashMap<>();
        if (StrUtil.isNotBlank(rule.getParamSchema())) {
            Map<String, Object> parsed = JsonUtils.parseObject(rule.getParamSchema(), Map.class);
            if (parsed != null) {
                params.putAll(parsed);
            }
        }
        AuditRuleContext context = new AuditRuleContext(dbSwitchRuntime.products());
        context.setProductType(conn.getProductType());
        context.setTableName(physicalRuleTableName(conn, object, rule));
        Object column = params.remove("column");
        if (column != null) {
            context.setColumn(String.valueOf(column));
        }
        Object columns = params.remove("columns");
        if (columns instanceof Collection<?> collection) {
            context.setColumns(collection.stream().map(String::valueOf).toList());
        }
        Object where = params.remove("where");
        if (where != null && StrUtil.isNotBlank(String.valueOf(where))) {
            context.setWhereClause(String.valueOf(where));
        }
        context.setConfig(params);
        return context;
    }

    /** 冻结后连接默认 schema 也可能变化，执行前复用组件解析器精确复核关系。 */
    private static void validateStandardRelation(MasterDatabaseResolver.ConnectionInfo conn,
            QualityCheckObjectDO object, QualityRuleDO rule) {
        if (rule.getStandardMappingId() == null) {
            return;
        }
        var relation = cn.iocoder.yudao.framework.dbswitch.core.service.RestrictedSelectGuard
                .parseTableReference(conn.getProductType(), object.getTableName(), conn.getSchema());
        if (!Objects.equals(rule.getExecutionObjectId(), object.getId())
                || !Objects.equals(rule.getExecutionTableName(), relation.getTableName())
                || !Objects.equals(rule.getExecutionSchemaName(), relation.getSchemaName())) {
            throw new IllegalStateException("标准落标的冻结关系与本次执行连接不一致");
        }
    }

    /** 标准字段执行使用冻结的限定名，不能依赖 JDBC 连接未设置的默认 search_path。 */
    private static String physicalRuleTableName(MasterDatabaseResolver.ConnectionInfo conn,
            QualityCheckObjectDO object, QualityRuleDO rule) {
        return rule.getStandardMappingId() == null ? object.getTableName()
                : cn.iocoder.yudao.framework.dbswitch.core.service.RestrictedSelectGuard.qualifiedTableName(
                conn.getProductType(), rule.getExecutionSchemaName(), rule.getExecutionTableName());
    }

    /** 执行统计 SQL：返回 [totalCount, errorCount] */
    private long[] queryCounts(Connection connection, String sql) throws Exception {
        try (Statement statement = connection.createStatement()) {
            statement.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
            try (ResultSet rs = statement.executeQuery(sql)) {
                if (rs.next()) {
                    return new long[]{rs.getLong(1), rs.getLong(2)};
                }
                return new long[]{0L, 0L};
            }
        }
    }

    /**
     * 执行质量统计查询并读取单一计数结果。
     */
    private long querySingleCount(Connection connection, String sql) throws Exception {
        try (Statement statement = connection.createStatement()) {
            statement.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
            try (ResultSet rs = statement.executeQuery(sql)) {
                return rs.next() ? rs.getLong(1) : 0L;
            }
        }
    }

    /** 将心跳、结果和结束写入与恢复作业串行化；锁内只操作平台数据库。 */
    private boolean writeWithLease(RunLease lease, BooleanSupplier write) {
        return Boolean.TRUE.equals(transactionTemplate.execute(transaction -> {
            QualityTaskInstanceDO instance = instanceMapper.selectLeaseForUpdate(lease.instanceId());
            if (instance == null || !QualityTaskInstanceDO.STATUS_RUNNING.equals(instance.getInstanceStatus())
                    || !Objects.equals(lease.startedAt(), instance.getStartTime())
                    || instance.getLeaseUntil() == null || !instance.getLeaseUntil().isAfter(LocalDateTime.now())) {
                return false;
            }
            return write.getAsBoolean();
        }));
    }

    private boolean renewLease(RunLease lease) {
        return writeWithLease(lease, () -> instanceMapper.update(null, ownedInstance(lease)
                .set(QualityTaskInstanceDO::getLeaseUntil, LocalDateTime.now().plus(RUN_LEASE_DURATION))) == 1);
    }

    private void writeRuleResult(RunLease lease, QualityTaskDO task, QualityAuditLogDO auditLog,
            List<QualityIssueDataDO> issues) {
        if (QualityAuditLogDO.RESULT_ERROR.equals(auditLog.getResultType()) && canRetry(lease, task)) {
            // 未耗尽重试的技术错误不会冒充最终规则结果；规则下次重新读取。
            return;
        }
        boolean written;
        try {
            written = writeWithLease(lease, () -> {
                auditLogMapper.insert(auditLog);
                for (QualityIssueDataDO issue : issues) {
                    issue.setAuditLogId(auditLog.getId());
                    issueDataMapper.insert(issue);
                }
                return true;
            });
        } catch (RuntimeException ex) {
            throw new ResultWriteException(ex);
        }
        if (!written) {
            throw new LeaseLostException();
        }
    }

    private com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<QualityTaskInstanceDO> ownedInstance(
            RunLease lease) {
        return Wrappers.lambdaUpdate(QualityTaskInstanceDO.class)
                .eq(QualityTaskInstanceDO::getId, lease.instanceId())
                .eq(QualityTaskInstanceDO::getStartTime, lease.startedAt())
                .eq(QualityTaskInstanceDO::getInstanceStatus, QualityTaskInstanceDO.STATUS_RUNNING);
    }

    /** 实例终态和告警记录在同一事务提交；只在提交成功后发送外部通知。 */
    private boolean finishInstance(RunLease lease, String status, String errorFlag, List<QualityAuditLogDO> auditLogs,
            QualityAlertDO alert) {
        return finishInstance(lease, status, errorFlag, auditLogs, alert, null);
    }

    private boolean finishInstance(RunLease lease, String status, String errorFlag, List<QualityAuditLogDO> auditLogs,
            QualityAlertDO alert, Map<Long, BigDecimal> ruleWeights) {
        long total = auditLogs.stream().mapToLong(l -> l.getTotalCount() == null ? 0 : l.getTotalCount()).sum();
        long fail = auditLogs.stream().mapToLong(l -> l.getFailCount() == null ? 0 : l.getFailCount()).sum();
        boolean executionError = auditLogs.stream()
                .anyMatch(value -> QualityAuditLogDO.RESULT_ERROR.equals(value.getResultType()));
        String finalStatus = executionError ? QualityTaskInstanceDO.STATUS_FAILED : status;
        String finalError = executionError ? "部分评测执行失败，请查看规则执行结果" : errorFlag;
        BigDecimal passRate = !QualityTaskInstanceDO.STATUS_SUCCESS.equals(finalStatus) ? null : rate(
                total - fail, total);
        BigDecimal score;
        if (ruleWeights != null && QualityTaskInstanceDO.STATUS_SUCCESS.equals(finalStatus)) {
            QualityRuleSetScore measured = QualityRuleSetScore.measure(ruleWeights, auditLogs);
            score = measured.score(measured.failed());
        } else {
            score = passRate;
        }
        return writeWithLease(lease, () -> {
            LocalDateTime end = LocalDateTime.now();
            int changed = instanceMapper.update(null, ownedInstance(lease)
                    .set(QualityTaskInstanceDO::getInstanceStatus, finalStatus)
                    .set(QualityTaskInstanceDO::getEndTime, end)
                    .set(QualityTaskInstanceDO::getDurationMs, Duration.between(lease.firstStartedAt(), end).toMillis())
                    .set(QualityTaskInstanceDO::getErrorFlag, finalError)
                    .set(QualityTaskInstanceDO::getTotalCount, total)
                    .set(QualityTaskInstanceDO::getPassCount, total - fail)
                    .set(QualityTaskInstanceDO::getFailCount, fail)
                    .set(QualityTaskInstanceDO::getPassRate, passRate)
                    .set(QualityTaskInstanceDO::getScore, score)
                    .set(QualityTaskInstanceDO::getLeaseUntil, null));
            if (changed != 1) {
                return false;
            }
            if (alert != null) {
                alertMapper.insert(alert);
            }
            return true;
        });
    }

    /**
     * 严重/高危规则未通过时产生告警（等级映射：CRITICAL→危险，HIGH→严重，其他→一般）
     */
    private QualityAlertDO buildAlert(QualityTaskDO task, List<QualityAuditLogDO> auditLogs,
            List<QualityRuleDO> frozenRules) {
        List<QualityAuditLogDO> failed = auditLogs.stream()
                .filter(l -> QualityAuditLogDO.RESULT_FAIL.equals(l.getResultType()))
                .toList();
        if (failed.isEmpty()) {
            return null;
        }
        String maxSeverity = failed.stream()
                .map(log -> frozenRules.stream().filter(rule -> log.getEvaluationId() != null
                        ? Objects.equals(log.getEvaluationId(), rule.getExecutionEvaluationId())
                        : Objects.equals(log.getRuleId(), rule.getId())).findFirst().orElse(null))
                .filter(Objects::nonNull)
                .map(QualityRuleDO::getSeverity)
                .reduce("LOW", (a, b) -> severityRank(b) > severityRank(a) ? b : a);
        if (severityRank(maxSeverity) < severityRank("HIGH")) {
            return null;
        }
        long issueCount = failed.stream().mapToLong(QualityAuditLogDO::getFailCount).sum();
        String alertTitle = task.getTaskName() + " 质量检测未通过";
        return QualityAlertDO.builder()
                .alertTitle(alertTitle)
                .taskType("质量任务")
                .taskId(task.getId()).taskName(task.getTaskName())
                .alertLevel("CRITICAL".equals(maxSeverity)
                        ? QualityAlertDO.LEVEL_DANGER : QualityAlertDO.LEVEL_SERIOUS)
                .issueCount(issueCount)
                .ruleName(failed.stream().map(QualityAuditLogDO::getRuleName)
                        .filter(StrUtil::isNotBlank).distinct().limit(3)
                        .reduce((a, b) -> a + "、" + b).orElse(null))
                .alertStatus(QualityAlertDO.STATUS_UNPROCESSED)
                .alertTime(LocalDateTime.now())
                .build();
    }

    /** 抢占时写入的开始时间为本次执行身份，UNKNOWN 实例保留现场，不重新排队。 */
    record RunLease(Long instanceId, LocalDateTime startedAt, LocalDateTime firstStartedAt, int attempt) {
        RunLease(Long instanceId, LocalDateTime startedAt) {
            this(instanceId, startedAt, startedAt, 1);
        }
    }

    private static final class LeaseLostException extends RuntimeException { }

    private static final class ResultWriteException extends RuntimeException {

        private ResultWriteException(RuntimeException cause) {
            super("质量规则结果保存失败", cause);
        }
    }

    /**
     * 通知质量告警。
     */
    private void notifyQualityAlert(QualityTaskDO task, String alertTitle, long issueCount) {
        if (task.getOwnerUserId() == null) {
            return;
        }
        try {
            NotifySendSingleToUserReqDTO reqDTO = new NotifySendSingleToUserReqDTO();
            reqDTO.setUserId(task.getOwnerUserId());
            reqDTO.setTemplateCode("quality_alert");
            reqDTO.setTemplateParams(Map.of(
                    "taskName", StrUtil.blankToDefault(task.getTaskName(), ""),
                    "issueCount", String.valueOf(issueCount),
                    "alertTitle", alertTitle));
            notifyMessageSendApi.sendSingleMessageToAdmin(reqDTO);
        } catch (Exception ex) {
            log.warn("[notifyQualityAlert][质量告警通知失败 taskId={}：{}]", task.getId(), ex.getMessage());
        }
    }

    /**
     * 将问题严重级别转换为可比较的排序值。
     */
    private int severityRank(String severity) {
        return switch (StrUtil.nullToEmpty(severity)) {
            case "CRITICAL" -> 3;
            case "HIGH" -> 2;
            case "MID" -> 1;
            default -> 0;
        };
    }

    /**
     * 根据分子与分母计算质量统计比率。
     */
    private BigDecimal rate(long pass, long total) {
        if (total <= 0) {
            return null;
        }
        return BigDecimal.valueOf(pass).multiply(BigDecimal.valueOf(100))
                .divide(BigDecimal.valueOf(total), 2, RoundingMode.HALF_UP);
    }

    /**
     * 解析质量任务的主机。
     */
    private String resolveHost() {
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (Exception ex) {
            return "unknown";
        }
    }

}
