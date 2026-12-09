package cn.iocoder.yudao.module.dataforge.service.fullsync;

import cn.iocoder.yudao.framework.common.exception.ServiceException;
import cn.iocoder.yudao.framework.common.util.json.JsonUtils;
import cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum;
import cn.iocoder.yudao.framework.dbswitch.product.doris.DorisNativeSchema;
import cn.iocoder.yudao.framework.dbswitch.product.starrocks.StarrocksJdbcSupport;
import cn.iocoder.yudao.framework.dbswitch.data.runtime.DbSwitchRuntime;
import com.fasterxml.jackson.annotation.JsonInclude;
import cn.iocoder.yudao.framework.dolphinscheduler.model.WorkflowDefinitionParameters;
import cn.iocoder.yudao.framework.etl.core.connection.EtlConnectionInfo;
import cn.iocoder.yudao.framework.etl.core.connection.EtlTableReference;
import cn.iocoder.yudao.module.dataforge.controller.admin.database.vo.DatabaseTableColumnRespVO;
import cn.iocoder.yudao.module.dataforge.controller.admin.database.vo.DatabaseTableMetaRespVO;
import cn.iocoder.yudao.module.dataforge.controller.admin.fullsync.vo.FullSyncWizardConfigVO;
import cn.iocoder.yudao.module.dataforge.service.database.DatabaseService;
import cn.iocoder.yudao.module.dataforge.service.etl.EtlConnectionResolverAdapter;
import cn.iocoder.yudao.module.dataforge.service.integration.IntegrationRuntimeProperties;
import cn.iocoder.yudao.module.dataforge.service.security.ExecutionAccessService;
import jakarta.annotation.Resource;
import org.apache.commons.codec.digest.DigestUtils;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static cn.iocoder.yudao.framework.common.exception.util.ServiceExceptionUtil.exception;
import static cn.iocoder.yudao.module.dataforge.enums.ErrorCodeConstants.FULL_SYNC_WIZARD_STEP_INVALID;

/**
 * 使用平台元数据与受管连接，把整库同步编译成由 DolphinScheduler 调度的 SeaTunnel Zeta 工作流。
 *
 * <p>批任务每张来源表对应一个原生 SEATUNNEL 节点，节点只携带不含凭据的同步计划，连接由 Worker 上的受管启动器解析。
 * 目标为 Doris 时由启动器改用 Stream Load 导入，写入语义取决于目标表模型。</p>
 *
 * <p>实时同步把全部来源表编译成一个节点：启动器向常驻 Zeta 服务提交一个多表 CDC 作业并守护它，
 * 来源和目标必须有相同的非空主键，按主键写入使断点重放保持幂等。</p>
 */
@Component
class FullSyncPlanCompiler {

    private static final Set<String> PHYSICAL_TABLE = Set.of("TABLE", "BASE TABLE", "MANAGED_TABLE", "EXTERNAL_TABLE");
    static final int MAX_TABLES = 100;
    /** 多张表未通过核对时，汇总说明里直接写出的表数；其余的在逐表明细里。 */
    private static final int SUMMARIZED_PROBLEMS = 5;
    private static final int MAX_WORKER_PAYLOAD_LENGTH = 96 * 1024;
    private static final Pattern WORKER_IDENTIFIER = Pattern.compile("[A-Za-z_][A-Za-z0-9_]{0,62}");
    static final String METHOD_REALTIME = "REALTIME";
    /** 节点参数的固定键序；摘要按此序列化，不随 JVM 的集合遍历顺序变化。 */
    private static final List<String> PARAMETER_KEYS =
            List.of("localParams", "rawScript", "resourceList", "startupScript", "useCustom");

    @Resource
    private ExecutionAccessService access;

    @Resource
    private EtlConnectionResolverAdapter connections;

    @Resource
    private DatabaseService databases;

    @Resource
    private IntegrationRuntimeProperties properties;

    @Resource
    private FullSyncDsRuntime runtime;

    @Resource
    private FullSyncProductCatalog catalogs;

    @Resource
    private DbSwitchRuntime dbSwitch;

    record Plan(Long projectCode, String workerGroup, String executionUser, Long environmentCode,
                List<WorkflowDefinitionParameters.Node> nodes, String fingerprint, boolean repeatable,
                boolean realtime, FingerprintEvidence evidence, List<String> createTargets) {

        Plan(Long projectCode, String workerGroup, String executionUser, Long environmentCode,
             List<WorkflowDefinitionParameters.Node> nodes, String fingerprint, boolean repeatable, boolean realtime,
             FingerprintEvidence evidence) {
            this(projectCode, workerGroup, executionUser, environmentCode, nodes, fingerprint, repeatable, realtime, evidence, List.of());
        }

        Plan(Long projectCode, String workerGroup, String executionUser, Long environmentCode,
             List<WorkflowDefinitionParameters.Node> nodes, String fingerprint, boolean repeatable) {
            this(projectCode, workerGroup, executionUser, environmentCode, nodes, fingerprint, repeatable, false, null);
        }

        /**
         * 已冻结的摘要是否对应本计划。
         *
         * <p>摘要的算法调整过两次：早期节点参数的键序随 JVM 启动而变；后来表的部分直接取整份元数据，
         * 建表语句里的自增起点等随数据变化的内容会让摘要失效。已发布任务冻结的可能是任何一种历史摘要，
         * 这里按历史算法重算比对，让它们不重新发布也能通过运行前核对。</p>
         */
        boolean frozenAs(String frozen) {
            return frozen != null && (frozen.equals(fingerprint)
                    || evidence != null && evidence.legacyFingerprints().contains(frozen));
        }
    }

    /**
     * 历史算法下摘要的组成部分：节点之前的部分带整份表元数据，用于重算旧版本冻结的摘要。
     *
     * <p>当前摘要改取 {@link TableShape}，不在这里。</p>
     */
    record FingerprintEvidence(List<Object> before, List<WorkflowDefinitionParameters.Node> nodes, List<Object> after) {

        Set<String> legacyFingerprints() {
            // 无缩进的 JSON 数组等于各元素序列化结果以逗号相连，节点之前的部分只需计算一次。
            String head = before.stream().map(JsonUtils::toJsonString).collect(Collectors.joining(",", "[", ","));
            String tail = after.stream().map(JsonUtils::toJsonString).collect(Collectors.joining(",", ",", "]"));
            MessageDigest base = sha256();
            base.update(head.getBytes(StandardCharsets.UTF_8));
            var result = new HashSet<String>();
            for (List<String> order : permutations(PARAMETER_KEYS)) {
                var reordered = nodes.stream().map(node -> {
                    var parameters = new LinkedHashMap<String, Object>();
                    order.forEach(key -> parameters.put(key, node.parameters().get(key)));
                    return new WorkflowDefinitionParameters.Node(node.id(), node.name(), node.taskType(), parameters,
                            node.upstream(), node.priority());
                }).toList();
                try {
                    MessageDigest digest = (MessageDigest) base.clone();
                    digest.update(JsonUtils.toJsonString(reordered).getBytes(StandardCharsets.UTF_8));
                    digest.update(tail.getBytes(StandardCharsets.UTF_8));
                    result.add(HexFormat.of().formatHex(digest.digest()));
                } catch (CloneNotSupportedException unsupported) {
                    throw new IllegalStateException("无法重算运行计划摘要", unsupported);
                }
            }
            return result;
        }

        private static MessageDigest sha256() {
            try {
                return MessageDigest.getInstance("SHA-256");
            } catch (NoSuchAlgorithmException missing) {
                throw new IllegalStateException("运行环境缺少 SHA-256", missing);
            }
        }

        private static List<List<String>> permutations(List<String> keys) {
            if (keys.size() <= 1) {
                return List.of(keys);
            }
            var result = new ArrayList<List<String>>();
            for (String first : keys) {
                var rest = new ArrayList<>(keys);
                rest.remove(first);
                for (List<String> tail : permutations(rest)) {
                    var order = new ArrayList<String>(keys.size());
                    order.add(first);
                    order.addAll(tail);
                    result.add(order);
                }
            }
            return result;
        }
    }

    Plan compile(Long wizardId, FullSyncWizardConfigVO config) {
        String workerGroup = config.getWorkerGroup();
        var project = properties.getDsProjectCode();
        String executionUser = properties.getTenantCode();
        Long environment = runtime.environmentCode(FullSyncProductCatalog.ENGINE);
        if (project == null || project <= 0 || workerGroup == null || !properties.getWorkerGroups().contains(workerGroup)
                || executionUser == null || executionUser.isBlank() || "root".equalsIgnoreCase(executionUser)
                || environment == null) {
            throw invalid("请配置受管 DolphinScheduler 项目、执行环境、执行用户和 Worker 分组");
        }
        requireSupportedOptions(config);
        Long sourceId = config.getSourceDatabaseId();
        Long targetId = config.getTargetDatabaseId();
        if (!catalogs.seaTunnelWorkerGroups().contains(workerGroup)
                || !properties.getSeaTunnelDatabaseIds().containsAll(List.of(sourceId, targetId))) {
            throw invalid("请为 SeaTunnel 配置专用 DS 环境、已部署执行脚本的 Worker 分组及受管数据连接");
        }
        boolean realtime = METHOD_REALTIME.equals(config.getExecutionMethod());
        if (realtime && !catalogs.seaTunnelCdcWorkerGroups().contains(workerGroup)) {
            throw invalid("请为实时同步选择已部署 CDC 启动器并能访问 SeaTunnel Zeta 服务的 Worker 分组");
        }
        if (realtime && (!Set.of("INITIAL", "LATEST").contains(Objects.toString(config.getCdcStartupMode(), ""))
                || config.getCdcSyncDelete() == null)) {
            throw invalid("请选择实时同步的启动方式和删除处理方式");
        }
        access.requireDatabase(sourceId);
        access.requireDatabase(targetId);
        EtlConnectionInfo source = connections.resolve(sourceId);
        EtlConnectionInfo target = connections.resolve(targetId);
        ProductTypeEnum sourceProduct = source.getProductType();
        ProductTypeEnum targetProduct = target.getProductType();
        boolean ignoreRejectedRows = "IGNORE".equals(config.getDirtyDataStrategy());
        if (ignoreRejectedRows && (realtime || targetProduct != ProductTypeEnum.DORIS)) {
            throw invalid("脏数据「忽略」仅支持 Doris 批量写入时拒绝的记录；请选择「停止任务」或切换为 Doris 批任务");
        }
        // 实时同步与周期任务一样按主键写入，可以重复执行。
        boolean repeatable = realtime || "CRON".equals(config.getExecutionMethod());
        var products = catalogs.products();
        if (realtime ? !products.supportsRealtime(sourceProduct, targetProduct)
                : !products.supports(sourceProduct, targetProduct, repeatable)) {
            throw invalid(realtime ? "实时同步暂只支持 MySQL、PostgreSQL 来源写入 MySQL、PostgreSQL 目标"
                    : products.supports(sourceProduct, targetProduct, false)
                    ? "所选目标库只支持追加写入，周期任务请选择可按主键写入的目标库，或改为手动执行"
                    : "SeaTunnel 暂不支持所选来源或目标连接的数据库产品");
        }
        int batchSize = config.getBatchSize() == null ? 1000 : config.getBatchSize();
        if (batchSize < 1 || batchSize > 10_000) {
            throw invalid("批次大小须为 1 至 10000");
        }
        if (!repeatable && config.getRetryTimes() != 0) {
            throw invalid("一次性追加不能自动重试，避免部分成功后重复写入");
        }
        List<String> selected = config.getSourceSelectedTables();
        if (selected == null || selected.isEmpty() || selected.size() > MAX_TABLES) {
            throw invalid("每个任务需选择 1 至 " + MAX_TABLES + " 张来源表");
        }
        var nodes = new ArrayList<WorkflowDefinitionParameters.Node>();
        var tableEvidence = new ArrayList<Object>();
        var legacyTableEvidence = new ArrayList<Object>();
        var targets = new HashSet<String>();
        var routes = new ArrayList<TableRoute>();
        String sourceSchema = null;
        String targetSchema = null;
        if (config.isAutoCreateTargetTables() && (repeatable || !FullSyncProductCatalog.CREATE_TARGETS.contains(targetProduct))) {
            throw invalid("自动建表仅支持手动同步到 ClickHouse、Doris 或 StarRocks");
        }
        var createTargets = new ArrayList<String>();
        Set<String> targetNames = config.isAutoCreateTargetTables()
                ? databases.getTableList(targetId).stream().map(t -> t.getTableName()).collect(Collectors.toSet()) : Set.of();
        var problemTables = new ArrayList<String>();
        var problems = new ArrayList<ServiceException>();
        // 只有各表并行的任务才有并发可言；没有设置上限时计划里不带这一项，已发布任务的摘要保持不变。
        Concurrency concurrency = Boolean.TRUE.equals(config.getErrorContinue()) && config.getMaxParallelTables() != null
                ? new Concurrency(wizardId.toString(), config.getMaxParallelTables()) : null;
        for (String sourceName : selected) {
            try {
                var mapping = config.getConfigMap() == null ? null : config.getConfigMap().get(sourceName);
                String targetName = mapping == null ? null : mapping.getTargetTableName();
                if (targetName == null || targetName.isBlank() || !targets.add(config.isAutoCreateTargetTables()
                        ? targetName.toLowerCase(Locale.ROOT) : targetName)
                        || nonEmpty(mapping.getRegexColumnMapper()) || nonEmpty(mapping.getRegexTableMapper())
                        || mapping.getDorisOptions() != null
                        || nonEmpty(mapping.getSourcePrimaryKeys())
                        || mapping.getIncreaseColumnName() != null || mapping.getTimestampColumn() != null) {
                    throw invalid(config.isAutoCreateTargetTables()
                            ? "请为每张来源表指定不同的目标表名，整库同步只接受同名字段映射"
                            : "请为每张来源表指定不同的现有目标表，整库同步只接受同名字段映射");
                }
                var sourceMeta = exactTable(source, sourceName);
                Map<?, ?> settings = config.getTableProperties().get(sourceName) instanceof Map<?, ?> row ? row : Map.of();
                boolean missing = config.isAutoCreateTargetTables() && !targetNames.contains(targetName);
                if (missing && targetNames.stream().anyMatch(targetName::equalsIgnoreCase)) {
                    throw invalid("目标表名称大小写与现有表不一致：" + targetName);
                }
                boolean create = config.isAutoCreateTargetTables() && ((config.getNativePlanFingerprint() == null && missing)
                        || (config.getNativeCreateTargets() != null && config.getNativeCreateTargets().contains(targetName)));
                if (config.isAutoCreateTargetTables() && !create && FullSyncCreateTable.hasRules(settings)) {
                    throw invalid("分区、分桶和副本设置只适用于将要创建的目标表：" + targetName);
                }
                FullSyncCreateTable createTable = create ? FullSyncCreateTable.plan(sourceMeta, sourceProduct, targetProduct, settings, config.getAppendColumns()) : null;
                var targetMeta = missing && create ? null : exactTable(target, targetName);
                List<String> pairedColumns = targetMeta == null ? null
                        : verifyFields(sourceMeta, targetMeta, sourceProduct, targetProduct, realtime, createTable);
                var input = EtlTableReference.resolve(source, sourceName, null);
                var output = EtlTableReference.resolve(target, targetName, null);
                boolean sameConnection = source.getJdbcUrl() != null && source.getJdbcUrl().equals(target.getJdbcUrl());
                if (sameConnection && Objects.equals(input.schema(), output.schema()) && input.table().equals(output.table())) {
                    throw invalid("源表和目标表不能是同一个物理表");
                }
                List<String> upsertKeys = List.of();
                if (targetMeta != null && targetProduct == ProductTypeEnum.STARROCKS) {
                    requireStarrocksAppend(target, targetName);
                } else if (targetMeta != null && create && targetProduct == ProductTypeEnum.DORIS) {
                    var comments = targetMeta.getColumns().stream().collect(Collectors.toMap(
                            DatabaseTableColumnRespVO::getFieldName, column -> Objects.toString(column.getRemarks(), "")));
                    try {
                        if (!"DUPLICATE".equals(DorisNativeSchema.catalogKeyModel(targetMeta.getCreateSql(), comments))) {
                            throw new IllegalArgumentException();
                        }
                    } catch (IllegalArgumentException invalidModel) {
                        throw invalid("自动创建的 Doris 目标必须是 DUPLICATE KEY 表：" + targetName);
                    }
                } else if (targetMeta != null && targetProduct == ProductTypeEnum.DORIS) {
                    upsertKeys = dorisWriteKeys(sourceMeta, targetMeta, repeatable);
                } else if (repeatable) {
                    verifyMatchingKeys(sourceMeta, targetMeta, realtime ? "实时同步" : "周期全量");
                    upsertKeys = targetMeta.getPrimaryKeys();
                }
                var sourceColumns = sourceMeta.getColumns().stream().map(DatabaseTableColumnRespVO::getFieldName).toList();
                var columns = create ? sourceColumns : pairedColumns;
                requireWorkerIdentifiers(input, output, columns, sourceColumns);
                if (create) {
                    createTargets.add(targetName);
                    tableEvidence.add(List.of(TableShape.of(sourceMeta), createTable));
                    legacyTableEvidence.add(List.of(sourceMeta, createTable));
                } else {
                    tableEvidence.add(List.of(TableShape.of(sourceMeta), TableShape.of(targetMeta)));
                    legacyTableEvidence.add(List.of(sourceMeta, targetMeta));
                }
                if (realtime) {
                    // 一个连接只对应一个物理库或模式，全部表共用同一对来源、目标模式。
                    sourceSchema = input.schema();
                    targetSchema = output.schema();
                    routes.add(new TableRoute(input.table(), output.table()));
                    continue;
                }
                var job = new TableSyncJob(sourceId.toString(), targetId.toString(), sourceProduct.name(), targetProduct.name(),
                        input.schema(), input.table(), output.schema(), output.table(), columns, sourceColumns, batchSize,
                        upsertKeys, createTable, ignoreRejectedRows ? "IGNORE" : null, concurrency);
                String id = "table_" + (nodes.size() + 1);
                // DS 的 CONTINUE 只调度独立分支，失败步骤的后继仍会被跳过。
                List<String> upstream = nodes.isEmpty() || Boolean.TRUE.equals(config.getErrorContinue())
                        ? List.of() : List.of(nodes.getLast().id());
                nodes.add(new WorkflowDefinitionParameters.Node(id, sourceName + " → " + targetName,
                        "SEATUNNEL", seaTunnelParameters(JsonUtils.toJsonString(job)), upstream));
            } catch (ServiceException problem) {
                // 只收集本类对这张表的核对结论；读不到元数据等其他失败对后面的表同样成立，立即中止。
                if (!FULL_SYNC_WIZARD_STEP_INVALID.getCode().equals(problem.getCode())) {
                    throw problem;
                }
                problems.add(problem);
                problemTables.add(sourceName);
            }
        }
        if (problems.size() == 1) {
            throw problems.getFirst();
        }
        if (!problems.isEmpty()) {
            throw tableProblems(problemTables, problems);
        }
        if (realtime) {
            var job = new CdcSyncJob("CDC", wizardId.toString(), sourceId.toString(), targetId.toString(),
                    sourceProduct.name(), targetProduct.name(), sourceSchema, targetSchema, List.copyOf(routes), batchSize,
                    config.getCdcStartupMode(), config.getCdcSyncDelete(), config.getRetryTimes(),
                    Math.multiplyExact(config.getRetryInterval(), 60));
            nodes.add(new WorkflowDefinitionParameters.Node("stream", "实时同步（" + routes.size() + " 张表）",
                    "SEATUNNEL", seaTunnelParameters(JsonUtils.toJsonString(job)), List.of()));
        }
        // 摘要的组成和顺序是已发布工作流的冻结契约，调整会让已发布任务无法通过运行前核对；
        // 确需调整时把旧算法留在 FingerprintEvidence 里继续比对。
        List<Object> identity = List.of(wizardId, project, workerGroup, executionUser, environment,
                Objects.toString(source.getConfigurationRevision(), ""),
                Objects.toString(target.getConfigurationRevision(), ""));
        var before = new ArrayList<>(identity);
        before.add(tableEvidence);
        var legacyBefore = new ArrayList<>(identity);
        legacyBefore.add(legacyTableEvidence);
        List<Object> after = new ArrayList<>(List.of(config.getTaskPriority(), config.getExecutionStrategy(), config.getRetryTimes(),
                config.getRetryInterval(), config.getDelayTime(), Objects.toString(config.getCron(), "")));
        if (Boolean.TRUE.equals(config.getErrorContinue())) after.add("CONTINUE");
        var parts = new ArrayList<>(before);
        parts.add(nodes);
        parts.addAll(after);
        String fingerprint = DigestUtils.sha256Hex(JsonUtils.toJsonString(parts));
        var frozenNodes = List.copyOf(nodes);
        return new Plan(project, workerGroup, executionUser, environment, frozenNodes, fingerprint, repeatable, realtime,
                new FingerprintEvidence(List.copyOf(legacyBefore), frozenNodes, after), List.copyOf(createTargets));
    }

    /**
     * 进入摘要的表结构，只取决定数据怎样读写的属性。
     *
     * <p>建表语句、注释和默认值不参与：MySQL 的建表语句带自增起点，表里每写入一行就变；
     * Doris 的建表语句随动态分区增减。它们变化时同步计划并没有变。Doris 的表模型已经体现在节点的写入键里。</p>
     */
    private record TableShape(String schema, String table, String type, List<String> primaryKeys,
                              List<ColumnShape> columns) {

        static TableShape of(DatabaseTableMetaRespVO meta) {
            return new TableShape(meta.getSchemaName(), meta.getTableName(), meta.getTableType(), meta.getPrimaryKeys(),
                    meta.getColumns().stream().map(column -> new ColumnShape(column.getFieldName(),
                            column.getFieldTypeName(), column.getNullable(), column.getPk(), column.getAutoIncrement(),
                            column.getPartitionKey(), column.getLength(), column.getPrecision(), column.getScale()))
                            .toList());
        }
    }

    private record ColumnShape(String name, String type, Boolean nullable, Boolean pk, Boolean autoIncrement,
                               Boolean partitionKey, Integer length, Integer precision, Integer scale) {
    }

    private static Map<String, Object> seaTunnelParameters(String plan) {
        if (plan.getBytes(StandardCharsets.UTF_8).length > MAX_WORKER_PAYLOAD_LENGTH) {
            throw invalid("SeaTunnel 同步计划超出 Worker 参数上限");
        }
        var values = Map.<String, Object>of("startupScript", "seatunnel.sh", "useCustom", true, "rawScript", plan,
                "localParams", List.of(), "resourceList", List.of());
        // Map.of 的遍历顺序每次启动都不同，摘要必须按固定键序序列化。
        var parameters = new LinkedHashMap<String, Object>();
        PARAMETER_KEYS.forEach(key -> parameters.put(key, values.get(key)));
        return parameters;
    }

    /**
     * Worker 启动器按固定字段读取的单表计划。columns 是目标表的字段名，sourceColumns 是同一位置上来源表的字段名，
     * 两者只允许大小写不同；upsertKeys 为空表示追加，否则按这些目标主键插入或更新。
     */
    private record TableSyncJob(String sourceDatabaseId, String targetDatabaseId, String sourceProduct,
                                String targetProduct, String sourceSchema, String sourceTable, String targetSchema,
                                String targetTable, List<String> columns, List<String> sourceColumns, int batchSize,
                                List<String> upsertKeys,
                                @JsonInclude(JsonInclude.Include.NON_NULL) FullSyncCreateTable createTable,
                                @JsonInclude(JsonInclude.Include.NON_NULL) String dirtyDataStrategy,
                                @JsonInclude(JsonInclude.Include.NON_NULL) Concurrency concurrency) {
    }

    /**
     * “错误继续”的任务各表并行执行。DS 的任务组在停止实例时不会取消排队中的节点，实例会一直停在停止中，
     * 所以并发上限交给 Worker 启动器：同一个任务（taskId）在一台 Worker 上最多同时同步 limit 张表。
     */
    private record Concurrency(String taskId, int limit) {
    }

    /**
     * Worker 启动器按固定字段读取的实时同步计划，mode 固定为 CDC。
     *
     * <p>失败重试交给 Zeta 在作业内从断点恢复：retryTimes 是恢复次数，retryIntervalSeconds 是两次恢复的间隔。</p>
     */
    private record CdcSyncJob(String mode, String taskId, String sourceDatabaseId, String targetDatabaseId,
                              String sourceProduct, String targetProduct, String sourceSchema, String targetSchema,
                              List<TableRoute> tables, int batchSize, String startupMode, boolean syncDelete,
                              int retryTimes, int retryIntervalSeconds) {
    }

    private record TableRoute(String source, String target) {
    }

    private static void requireSupportedOptions(FullSyncWizardConfigVO config) {
        if (!FullSyncProductCatalog.ENGINE.equals(config.getEngine())) {
            throw invalid("整库同步统一由 DolphinScheduler 调度 SeaTunnel Zeta 执行");
        }
        if (!Objects.equals(config.getSourceType(), 1)
                || !Objects.equals(config.getIncludeOrExclude(), 1) || !config.isTargetSyncExit()
                || config.isTargetOnlyCreate() || config.isTargetDropTable() || config.isTargetTruncateData()
                || config.isTargetDataSync() || config.isTargetIndexCreate() || config.isSyncDefaultVal()
                || config.isTargetAutoIncrement() || config.isTargetLowerCase() || config.isTargetUpperCase()
                || !blank(config.getWriteMode()) || !blank(config.getSourceSql())
                || !blank(config.getSourceBeforeSqlScripts()) || !blank(config.getSourceAfterSqlScripts())
                || !blank(config.getTargetBeforeSqlScripts()) || !blank(config.getTargetAfterSqlScripts())
                || !blank(config.getPartitionRule()) || !blank(config.getBucketRule())
                || (!config.isAutoCreateTargetTables() && nonEmpty(config.getAppendColumns())) || nonEmpty(config.getTargetDistributedKeys())
                || nonEmpty(config.getTableNameMapper()) || nonEmpty(config.getColumnNameMapper())) {
            throw invalid("整库同步不支持覆盖表结构、清空、脚本或旧式分区分桶规则；建表和追加字段请使用自动建表配置");
        }
        if ("CONTINUE".equals(config.getDirtyDataStrategy())) {
            throw invalid("当前整库同步未配置逐行脏数据留存通道，无法发布脏数据「继续执行」策略");
        }
        if (config.getErrorContinue() == null
                || !("STOP".equals(config.getDirtyDataStrategy()) || "IGNORE".equals(config.getDirtyDataStrategy()))) {
            throw invalid("请选择有效的错误和脏数据处理策略");
        }
        if (Boolean.TRUE.equals(config.getErrorContinue()) && METHOD_REALTIME.equals(config.getExecutionMethod())) {
            throw invalid("实时同步的多张表共用同一 CDC 作业，无法在某张表出错后单独继续其余表；请选择「错误停止执行」");
        }
        if (config.getMaxParallelTables() != null
                && (config.getMaxParallelTables() < 1 || config.getMaxParallelTables() > MAX_TABLES)) {
            throw invalid("同时同步的表数须为 1 至 " + MAX_TABLES);
        }
        if (!Set.of("SERIAL_WAIT", "SERIAL_DISCARD", "SERIAL_PRIORITY").contains(config.getExecutionStrategy())) {
            throw invalid("整库同步只支持串行执行策略，避免多个全量任务并发写入");
        }
    }

    private DatabaseTableMetaRespVO exactTable(EtlConnectionInfo connection, String name) {
        var meta = databases.getTableMeta(connection.getDatabaseId(), name);
        if (meta == null || !name.equals(meta.getTableName()) || !Objects.equals(connection.getSchema(), meta.getSchemaName())
                || !PHYSICAL_TABLE.contains(Objects.toString(meta.getTableType(), "").toUpperCase(Locale.ROOT))
                || meta.getColumns() == null || meta.getColumns().isEmpty()
                || meta.getSchemaName() != null && !meta.getSchemaName().isEmpty() && unsafeIdentifier(meta.getSchemaName())
                || unsafeIdentifier(meta.getTableName())) {
            throw invalid("只能同步当前连接中真实存在且可核对的物理表：" + name);
        }
        return meta;
    }

    /**
     * 核对两张表的字段，返回与来源字段一一对应的目标字段名（按来源表的字段顺序）。
     *
     * <p>预先建好的目标表按字段名对应，字段顺序可以不同：启动器的读取和写入语句都逐个写出字段名。
     * 不同产品对未加引号的标识符大小写处理不同（Oracle、DB2 转大写，PostgreSQL 转小写），批任务允许对应字段
     * 只有大小写不同，由启动器分别按两边的原名读写；实时同步由连接器按来源字段名写入目标，要求完全同名。
     * 平台自己建出的目标表结构是确定的，仍按位置核对，追加的固定字段排在来源字段之后。</p>
     */
    private static List<String> verifyFields(DatabaseTableMetaRespVO source, DatabaseTableMetaRespVO target,
                                             ProductTypeEnum sourceProduct, ProductTypeEnum targetProduct,
                                             boolean exactNames, FullSyncCreateTable createTable) {
        int sourceSize = source.getColumns().size();
        int extensionSize = createTable == null ? 0 : createTable.appendColumns().size();
        if (sourceSize + extensionSize != target.getColumns().size()) {
            throw invalid("目标表 " + target.getTableName() + " 与来源表的同名字段集合不一致");
        }
        for (int index = 0; index < extensionSize; index++) {
            var extension = target.getColumns().get(sourceSize + index);
            if (!createTable.appendColumns().get(index).name().equals(extension.getFieldName())) {
                throw invalid("目标表追加字段顺序与发布时的配置不一致：" + target.getTableName());
            }
        }
        List<String> paired = createTable == null ? pairedNames(source, target)
                : target.getColumns().subList(0, sourceSize).stream().map(DatabaseTableColumnRespVO::getFieldName).toList();
        var outputs = new HashMap<String, DatabaseTableColumnRespVO>();
        target.getColumns().forEach(column -> outputs.put(column.getFieldName(), column));
        for (int index = 0; index < sourceSize; index++) {
            var input = source.getColumns().get(index);
            String name = input.getFieldName();
            String outputName = paired.get(index);
            if (name == null || outputName == null || !name.equalsIgnoreCase(outputName)) {
                throw invalid("目标表 " + target.getTableName() + " 没有与来源同名的字段：" + name);
            }
            if (exactNames && !name.equals(outputName)) {
                throw invalid("实时同步要求来源与目标的字段名大小写一致：" + target.getTableName() + "." + name);
            }
            if (unsafeIdentifier(name) || unsafeIdentifier(outputName)
                    || !FullSyncColumnCompatibility.compatible(input, outputs.get(outputName), sourceProduct, targetProduct)) {
                throw invalid("目标表 " + target.getTableName() + " 的字段类型、容量或可空性不匹配：" + name);
            }
        }
        return paired;
    }

    /**
     * 按来源表的字段顺序，给出目标表里与每个来源字段同名的字段；找不到或无法确定时该位置为 null。
     *
     * <p>先配完全同名的，再在剩下的目标字段里找只有大小写不同的；后者必须唯一，
     * 目标表同时有 code 和 Code 时不替用户猜来源的 CODE 对应哪一个。</p>
     */
    private static List<String> pairedNames(DatabaseTableMetaRespVO source, DatabaseTableMetaRespVO target) {
        var free = new LinkedHashSet<String>();
        target.getColumns().forEach(column -> free.add(column.getFieldName()));
        var pairs = new HashMap<String, String>();
        for (var column : source.getColumns()) {
            String name = column.getFieldName();
            if (name != null && free.remove(name)) {
                pairs.put(name, name);
            }
        }
        for (var column : source.getColumns()) {
            String name = column.getFieldName();
            if (name == null || pairs.containsKey(name)) {
                continue;
            }
            var candidates = free.stream().filter(other -> other != null && other.equalsIgnoreCase(name)).toList();
            if (candidates.size() == 1) {
                pairs.put(name, candidates.getFirst());
                free.remove(candidates.getFirst());
            }
        }
        var result = new ArrayList<String>(source.getColumns().size());
        source.getColumns().forEach(column -> result.add(pairs.get(column.getFieldName())));
        return result;
    }

    /** 把来源表的字段名换成目标表里对应字段的名字，用于比较两边的主键。 */
    private static Set<String> targetNames(DatabaseTableMetaRespVO source, DatabaseTableMetaRespVO target,
                                           List<String> sourceNames) {
        var names = new HashMap<String, String>();
        var paired = pairedNames(source, target);
        for (int index = 0; index < source.getColumns().size(); index++) {
            names.put(source.getColumns().get(index).getFieldName(), paired.get(index));
        }
        return sourceNames.stream().map(name -> Objects.requireNonNullElse(names.get(name), name))
                .collect(Collectors.toSet());
    }

    private static void requireWorkerIdentifiers(EtlTableReference input, EtlTableReference output, List<String> columns,
                                                 List<String> sourceColumns) {
        if (columns.size() > 1600 || columns.stream().anyMatch(name -> !workerIdentifier(name))
                || sourceColumns.stream().anyMatch(name -> !workerIdentifier(name))
                || new HashSet<>(columns).size() != columns.size()
                || new HashSet<>(sourceColumns).size() != sourceColumns.size()
                || !workerIdentifier(input.schema()) || !workerIdentifier(input.table())
                || !workerIdentifier(output.schema()) || !workerIdentifier(output.table())) {
            throw invalid("SeaTunnel 要求库名、表名和列名为 63 字符以内的普通英文标识符");
        }
    }

    private static boolean workerIdentifier(String name) {
        return name != null && WORKER_IDENTIFIER.matcher(name).matches();
    }

    private static void verifyMatchingKeys(DatabaseTableMetaRespVO source, DatabaseTableMetaRespVO target,
                                           String purpose) {
        List<String> keys = target.getPrimaryKeys();
        if (keys == null || keys.isEmpty() || source.getPrimaryKeys() == null
                || !new HashSet<>(keys).equals(targetNames(source, target, source.getPrimaryKeys()))
                || target.getColumns().stream().anyMatch(column -> keys.contains(column.getFieldName())
                    && !Boolean.FALSE.equals(column.getNullable()))) {
            throw invalid(purpose + "要求来源与目标具有相同的非空主键：" + target.getTableName());
        }
    }

    /**
     * Doris 的写入语义由表模型决定：DUPLICATE KEY 表只追加，UNIQUE KEY 表按键覆盖，AGGREGATE 表会聚合。
     * 手动任务只写 DUPLICATE KEY 表，周期任务只写键与来源主键一致的 UNIQUE KEY 表；返回周期任务的写入键。
     */
    private static List<String> dorisWriteKeys(DatabaseTableMetaRespVO source, DatabaseTableMetaRespVO target,
                                               boolean repeatable) {
        DorisNativeSchema.Table table;
        try {
            var comments = target.getColumns().stream().collect(Collectors.toMap(
                    DatabaseTableColumnRespVO::getFieldName, column -> Objects.toString(column.getRemarks(), "")));
            table = DorisNativeSchema.parseCatalog(target.getCreateSql(),
                    Objects.toString(target.getRemarks(), ""), comments);
        } catch (RuntimeException unverifiable) {
            // 无法确认表模型时拒绝写入，防止实际发生聚合或覆盖。
            throw invalid("无法核对 Doris 目标表的表模型：" + target.getTableName());
        }
        if (!repeatable) {
            if (!"DUPLICATE".equals(table.model())) {
                throw invalid("手动追加要求目标是 Doris DUPLICATE KEY 表，UNIQUE KEY 表请改用周期任务按主键写入："
                        + target.getTableName());
            }
            return List.of();
        }
        if (!"UNIQUE".equals(table.model()) || source.getPrimaryKeys() == null
                || !new HashSet<>(table.keys()).equals(targetNames(source, target, source.getPrimaryKeys()))) {
            throw invalid("周期全量要求目标是 Doris UNIQUE KEY 表，且键列与来源主键一致：" + target.getTableName());
        }
        return table.keys();
    }

    /** 只向明细模型追加，不能把一条来源记录写成主键覆盖或聚合。 */
    private void requireStarrocksAppend(EtlConnectionInfo target, String tableName) {
        try (var connection = dbSwitch.openConnection(ProductTypeEnum.STARROCKS, null,
                target.getJdbcUrl(), target.getUsername(), target.getPassword())) {
            if (!"DUP_KEYS".equals(StarrocksJdbcSupport.tableModel(connection, target.getSchema(), tableName, 10))) {
                throw invalid("手动追加要求目标是 StarRocks DUPLICATE KEY 表：" + tableName);
            }
        } catch (java.sql.SQLException ex) {
            throw invalid("无法核对 StarRocks 目标表的表模型：" + tableName);
        }
    }

    private static boolean unsafeIdentifier(String name) {
        return name == null || name.isBlank() || name.indexOf(0) >= 0
                || name.contains("${") || name.contains("$[") || name.contains("!{");
    }

    private static boolean blank(String text) {
        return text == null || text.isBlank();
    }

    private static boolean nonEmpty(List<?> values) {
        return values != null && !values.isEmpty();
    }

    private static RuntimeException invalid(String message) {
        return exception(FULL_SYNC_WIZARD_STEP_INVALID, message);
    }

    /**
     * 多张表未通过核对时的汇总：一次列出全部有问题的表，用户不必改一张、再校验、再发现下一张。
     *
     * <p>汇总的说明只写出前几张；每张表各自的结论作为 suppressed 异常附在汇总上，预检接口逐条展示。</p>
     */
    private static ServiceException tableProblems(List<String> tables, List<ServiceException> problems) {
        String prefix = exception(FULL_SYNC_WIZARD_STEP_INVALID, "").getMessage();
        var details = new ArrayList<String>(problems.size());
        for (int index = 0; index < problems.size(); index++) {
            String text = problems.get(index).getMessage();
            details.add("来源表 " + tables.get(index) + "：" + (text.startsWith(prefix) ? text.substring(prefix.length()) : text));
        }
        int shown = Math.min(SUMMARIZED_PROBLEMS, details.size());
        var summary = exception(FULL_SYNC_WIZARD_STEP_INVALID, "共 " + details.size() + " 张表未通过核对：" + String.join("；", details.subList(0, shown))
                + (details.size() > shown ? "；其余 " + (details.size() - shown) + " 张请查看预检结果" : ""));
        details.forEach(detail -> summary.addSuppressed(new ServiceException(summary.getCode(), detail)));
        return summary;
    }
}
