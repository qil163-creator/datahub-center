package cn.iocoder.yudao.module.dataforge.service.fullsync;

import cn.iocoder.yudao.framework.common.util.json.JsonUtils;
import cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum;
import cn.iocoder.yudao.framework.dbswitch.product.doris.DorisNativeSchema;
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
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static cn.iocoder.yudao.framework.common.exception.util.ServiceExceptionUtil.exception;
import static cn.iocoder.yudao.module.dataforge.enums.ErrorCodeConstants.FULL_SYNC_WIZARD_STEP_INVALID;

/** 使用平台元数据与受管连接编译整库同步工作流。 */
@Component
class FullSyncPlanCompiler {

    private static final Set<String> PHYSICAL_TABLE = Set.of("TABLE", "BASE TABLE", "MANAGED_TABLE", "EXTERNAL_TABLE");
    private static final Set<String> SUPPORTED_TYPES = Set.of("INT2", "INT4", "INT8", "SMALLINT", "INTEGER", "BIGINT",
            "BOOL", "BOOLEAN", "DATE", "VARCHAR", "TEXT", "NUMERIC", "DECIMAL");
    private static final String DB_SWITCH_PLUGIN_FINGERPRINT_SUFFIX = ":DBSWITCH:1";
    private static final int MAX_TABLES = 100;
    private static final int MAX_WORKER_PAYLOAD_LENGTH = 96 * 1024;
    private static final Pattern WORKER_IDENTIFIER = Pattern.compile("[A-Za-z_][A-Za-z0-9_]{0,62}");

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

    record Plan(Long projectCode, String workerGroup, String executionUser, Long environmentCode,
                Integer sourceDatasourceId, Integer targetDatasourceId, String sourceDatasourceType,
                String targetDatasourceType, List<WorkflowDefinitionParameters.Node> nodes, String fingerprint,
                boolean repeatable) {
    }

    List<String> dbSwitchWorkerGroups() {
        return properties.eligibleWorkerGroups(properties.getDbSwitchPluginWorkerGroups(), properties.getDbSwitchDatabaseIds());
    }

    Plan compile(Long wizardId, FullSyncWizardConfigVO config) {
        boolean dbSwitch = "DBSWITCH".equals(config.getEngine());
        boolean seaTunnel = "SEATUNNEL".equals(config.getEngine());
        String workerGroup = config.getWorkerGroup();
        var project = properties.getDsProjectCode();
        String executionUser = properties.getTenantCode();
        Long environment = runtime.environmentCode(config.getEngine());
        if (project == null || project <= 0 || workerGroup == null || !properties.getWorkerGroups().contains(workerGroup)
                || executionUser == null || executionUser.isBlank() || "root".equalsIgnoreCase(executionUser)
                || environment == null) {
            throw invalid("请配置受管 DolphinScheduler 项目、执行环境、执行用户和 Worker 分组");
        }
        requireSupportedOptions(config);
        Long sourceId = config.getSourceDatabaseId();
        Long targetId = config.getTargetDatabaseId();
        if (dbSwitch && (!dbSwitchWorkerGroups().contains(workerGroup)
                || !properties.getDbSwitchDatabaseIds().containsAll(List.of(sourceId, targetId)))) {
            throw invalid("请配置已部署 DBSWITCH 任务插件、运行程序及受管连接的 Worker 分组");
        }
        if (seaTunnel && (!catalogs.seaTunnelWorkerGroups().contains(workerGroup)
                || !properties.getSeaTunnelDatabaseIds().containsAll(List.of(sourceId, targetId)))) {
            throw invalid("请为 SeaTunnel 配置专用 DS 环境、已部署执行脚本的 Worker 分组及受管数据连接");
        }
        access.requireDatabase(sourceId);
        access.requireDatabase(targetId);
        EtlConnectionInfo source = connections.resolve(sourceId);
        EtlConnectionInfo target = connections.resolve(targetId);
        ProductTypeEnum sourceProduct = source.getProductType();
        ProductTypeEnum targetProduct = target.getProductType();
        boolean repeatable = "CRON".equals(config.getExecutionMethod());
        boolean datax = "DATAX".equals(config.getEngine());
        boolean dataxDoris = datax && targetProduct == ProductTypeEnum.DORIS;
        boolean nativeDatax = datax && !dataxDoris;
        if (dataxDoris && (repeatable || !catalogs.dataxDorisWorkerGroups().contains(workerGroup)
                || !properties.getDataxDorisDatabaseIds().containsAll(List.of(sourceId, targetId)))) {
            throw invalid(repeatable ? "DataX 写入 Doris 仅支持人工追加"
                    : "请为 DataX Doris 配置已部署运行程序的 Worker 分组及受管数据连接");
        }
        if (!catalogs.products(config.getEngine()).supports(sourceProduct, targetProduct, repeatable)
                || nativeDatax && !FullSyncDataxAdapter.supportsPair(sourceProduct, targetProduct, repeatable)) {
            throw invalid(repeatable ? "所选引擎和目标连接缺少按主键周期写入能力" : "所选引擎或连接缺少表结构读取或写入能力");
        }
        Integer sourceBinding = nativeDatax ? FullSyncDataxAdapter.datasourceBinding(properties, sourceId, sourceProduct) : null;
        Integer targetBinding = nativeDatax ? FullSyncDataxAdapter.datasourceBinding(properties, targetId, targetProduct) : null;
        int batchSize = config.getBatchSize() == null ? 1000 : config.getBatchSize();
        if (!nativeDatax && (batchSize < 1 || batchSize > 10_000)) {
            throw invalid("批次大小须为 1 至 10000");
        }
        if (repeatable && nativeDatax && !properties.getDataxUpsertWorkerGroups().contains(workerGroup)) {
            throw invalid("周期全量同步要求执行 Worker 已安装平台受管 DATAX_UPSERT 插件");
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
        var targets = new HashSet<String>();
        for (String sourceName : selected) {
            var mapping = config.getConfigMap() == null ? null : config.getConfigMap().get(sourceName);
            String targetName = mapping == null ? null : mapping.getTargetTableName();
            if (targetName == null || targetName.isBlank() || !targets.add(targetName)
                    || nonEmpty(mapping.getRegexColumnMapper()) || nonEmpty(mapping.getRegexTableMapper())
                    || mapping.getDorisOptions() != null
                    || nonEmpty(mapping.getSourcePrimaryKeys())
                    || mapping.getIncreaseColumnName() != null || mapping.getTimestampColumn() != null) {
                throw invalid("请为每张来源表指定不同的现有目标表，整库同步只接受同名字段映射");
            }
            var sourceMeta = exactTable(source, sourceName);
            var targetMeta = exactTable(target, targetName);
            verifyFields(sourceMeta, targetMeta, sourceProduct, targetProduct, dbSwitch);
            if (dataxDoris) {
                requireDorisDuplicateKey(targetMeta);
            }
            var input = EtlTableReference.resolve(source, sourceName, null);
            var output = EtlTableReference.resolve(target, targetName, null);
            boolean sameConnection = sourceBinding != null && sourceBinding.equals(targetBinding)
                    || source.getJdbcUrl() != null && source.getJdbcUrl().equals(target.getJdbcUrl());
            if (sameConnection && Objects.equals(input.schema(), output.schema()) && input.table().equals(output.table())) {
                throw invalid("源表和目标表不能是同一个物理表");
            }
            if (repeatable) {
                verifyMatchingKeys(sourceMeta, targetMeta, dbSwitch);
            }
            var columns = targetMeta.getColumns().stream().map(DatabaseTableColumnRespVO::getFieldName).toList();
            String taskType;
            Map<String, Object> parameters;
            if (dbSwitch || seaTunnel) {
                var job = new TableSyncJob(sourceId.toString(), targetId.toString(), sourceProduct.name(), targetProduct.name(),
                        input.schema(), input.table(), output.schema(), output.table(), columns, batchSize,
                        repeatable ? targetMeta.getPrimaryKeys() : List.of());
                if (seaTunnel) {
                    requireWorkerIdentifiers("SeaTunnel", input, output, columns);
                    taskType = "SEATUNNEL";
                    parameters = seaTunnelParameters(job);
                } else {
                    taskType = "DBSWITCH";
                    parameters = dbSwitchParameters(job);
                }
            } else if (dataxDoris) {
                requireWorkerIdentifiers("DataX 写入 Doris", input, output, columns);
                taskType = "SHELL";
                var job = new DataxDorisJob(sourceId.toString(), targetId.toString(), sourceProduct.name(),
                        input.schema(), input.table(), output.schema(), output.table(), columns, batchSize);
                parameters = dataxDorisParameters(job);
            } else {
                taskType = repeatable ? "DATAX_UPSERT" : "DATAX";
                parameters = FullSyncDataxAdapter.parameters(sourceBinding, targetBinding, sourceProduct, targetProduct,
                        input, output, columns, targetMeta.getPrimaryKeys(), batchSize, repeatable);
            }
            String id = "table_" + (nodes.size() + 1);
            List<String> upstream = nodes.isEmpty() ? List.of() : List.of(nodes.getLast().id());
            nodes.add(new WorkflowDefinitionParameters.Node(id, sourceName + " → " + targetName,
                    taskType, parameters, upstream));
            tableEvidence.add(List.of(sourceMeta, targetMeta));
        }
        String fingerprint = DigestUtils.sha256Hex(JsonUtils.toJsonString(List.of(
                wizardId, project, workerGroup, executionUser, environment,
                Objects.toString(source.getConfigurationRevision(), ""),
                Objects.toString(target.getConfigurationRevision(), ""), tableEvidence, nodes,
                config.getTaskPriority(), config.getExecutionStrategy(), config.getRetryTimes(),
                config.getRetryInterval(), config.getDelayTime(), Objects.toString(config.getCron(), ""))));
        if (dbSwitch) {
            fingerprint = fingerprint + DB_SWITCH_PLUGIN_FINGERPRINT_SUFFIX;
        }
        return new Plan(project, workerGroup, executionUser, environment, sourceBinding, targetBinding,
                nativeDatax ? FullSyncDataxAdapter.datasourceType(sourceProduct) : null,
                nativeDatax ? FullSyncDataxAdapter.datasourceType(targetProduct) : null,
                List.copyOf(nodes), fingerprint, repeatable);
    }

    private static Map<String, Object> dbSwitchParameters(TableSyncJob job) {
        byte[] json = JsonUtils.toJsonByte(job);
        // Worker 会把结构化计划编码为无填充 Base64，运行程序按编码后的长度限流。
        if (json.length > MAX_WORKER_PAYLOAD_LENGTH * 3 / 4) {
            throw invalid("DB Switch 单表同步计划超出 Worker 参数上限");
        }
        var parameters = new LinkedHashMap<String, Object>();
        parameters.put("job", JsonUtils.parseMap(new String(json, StandardCharsets.UTF_8)));
        parameters.put("localParams", List.of());
        parameters.put("resourceList", List.of());
        return parameters;
    }

    private static Map<String, Object> dataxDorisParameters(DataxDorisJob job) {
        String payload = Base64.getUrlEncoder().withoutPadding().encodeToString(
                JsonUtils.toJsonString(job).getBytes(StandardCharsets.UTF_8));
        if (payload.length() > MAX_WORKER_PAYLOAD_LENGTH) {
            throw invalid("单表同步计划超出 Worker 参数上限");
        }
        return Map.of("rawScript", "exec /opt/datahub/datax/bin/run " + payload,
                "localParams", List.of(), "resourceList", List.of());
    }

    private static Map<String, Object> seaTunnelParameters(TableSyncJob job) {
        String config = JsonUtils.toJsonString(job);
        if (config.getBytes(StandardCharsets.UTF_8).length > MAX_WORKER_PAYLOAD_LENGTH) {
            throw invalid("SeaTunnel 单表同步计划超出 Worker 参数上限");
        }
        return Map.of("startupScript", "seatunnel.sh", "useCustom", true, "rawScript", config,
                "localParams", List.of(), "resourceList", List.of());
    }

    private record DataxDorisJob(String sourceDatabaseId, String targetDatabaseId, String sourceProduct,
                                 String sourceSchema, String sourceTable, String targetSchema, String targetTable,
                                 List<String> columns, int batchSize) {
    }

    private record TableSyncJob(String sourceDatabaseId, String targetDatabaseId, String sourceProduct,
                                String targetProduct, String sourceSchema, String sourceTable, String targetSchema,
                                String targetTable, List<String> columns, int batchSize, List<String> upsertKeys) {
    }

    private static void requireSupportedOptions(FullSyncWizardConfigVO config) {
        if (!Set.of("DATAX", "DBSWITCH", "SEATUNNEL").contains(Objects.toString(config.getEngine(), ""))
                || !Objects.equals(config.getSourceType(), 1)
                || !Objects.equals(config.getIncludeOrExclude(), 1) || !config.isTargetSyncExit()
                || config.isTargetOnlyCreate() || config.isTargetDropTable() || config.isTargetTruncateData()
                || config.isTargetDataSync() || config.isTargetIndexCreate() || config.isSyncDefaultVal()
                || config.isTargetAutoIncrement() || config.isTargetLowerCase() || config.isTargetUpperCase()
                || !blank(config.getWriteMode()) || !blank(config.getSourceSql())
                || !blank(config.getSourceBeforeSqlScripts()) || !blank(config.getSourceAfterSqlScripts())
                || !blank(config.getTargetBeforeSqlScripts()) || !blank(config.getTargetAfterSqlScripts())
                || !blank(config.getPartitionRule()) || !blank(config.getBucketRule())
                || nonEmpty(config.getAppendColumns()) || nonEmpty(config.getTargetDistributedKeys())
                || nonEmpty(config.getTableNameMapper()) || nonEmpty(config.getColumnNameMapper())
                || Boolean.TRUE.equals(config.getErrorContinue()) || !"STOP".equals(config.getDirtyDataStrategy())) {
            throw invalid("整库同步只向现有表写入，失败即停止，不支持建表、清空、脚本或忽略坏行");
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

    private static void verifyFields(DatabaseTableMetaRespVO source, DatabaseTableMetaRespVO target,
                                     ProductTypeEnum sourceProduct, ProductTypeEnum targetProduct, boolean dbSwitch) {
        if (source.getColumns().size() != target.getColumns().size()) {
            throw invalid("目标表 " + target.getTableName() + " 与来源表的同名字段集合不一致");
        }
        for (int index = 0; index < source.getColumns().size(); index++) {
            var input = source.getColumns().get(index);
            var output = target.getColumns().get(index);
            if (!input.getFieldName().equals(output.getFieldName()) || unsafeIdentifier(input.getFieldName())
                    || Boolean.TRUE.equals(output.getAutoIncrement())
                    || !Boolean.FALSE.equals(input.getNullable()) && Boolean.FALSE.equals(output.getNullable())
                    || dbSwitch && sourceProduct == targetProduct && !sameNativeField(input, output)
                    || !dbSwitch && !compatibleDataxField(input, output, sourceProduct, targetProduct)) {
                throw invalid("目标表 " + target.getTableName() + " 的字段顺序、类型、容量或可空性不匹配：" + input.getFieldName());
            }
        }
    }

    private static boolean sameNativeField(DatabaseTableColumnRespVO input, DatabaseTableColumnRespVO output) {
        String from = Objects.toString(input.getFieldTypeName(), "").trim();
        String to = Objects.toString(output.getFieldTypeName(), "").trim();
        return !from.isEmpty() && from.equalsIgnoreCase(to)
                && Objects.equals(input.getLength(), output.getLength())
                && Objects.equals(input.getPrecision(), output.getPrecision())
                && Objects.equals(input.getScale(), output.getScale());
    }

    private static void requireDorisDuplicateKey(DatabaseTableMetaRespVO target) {
        var comments = target.getColumns().stream().collect(Collectors.toMap(DatabaseTableColumnRespVO::getFieldName,
                column -> Objects.toString(column.getRemarks(), "")));
        try {
            if ("DUPLICATE".equals(DorisNativeSchema.parseCatalog(target.getCreateSql(),
                    Objects.toString(target.getRemarks(), ""), comments).model())) {
                return;
            }
        } catch (IllegalArgumentException ignored) {
            // 无法确认表模型时拒绝追加，防止实际写入发生聚合或覆盖。
        }
        throw invalid("DataX 追加要求目标是可核对的 Doris DUPLICATE KEY 表：" + target.getTableName());
    }

    private static void requireWorkerIdentifiers(String engine, EtlTableReference input,
                                                  EtlTableReference output, List<String> columns) {
        if (columns.size() > 1600 || columns.stream().anyMatch(name -> !workerIdentifier(name))
                || !workerIdentifier(input.schema()) || !workerIdentifier(input.table())
                || !workerIdentifier(output.schema()) || !workerIdentifier(output.table())) {
            throw invalid(engine + "要求库名、表名和列名为 63 字符以内的普通英文标识符");
        }
    }

    private static boolean workerIdentifier(String name) {
        return name != null && WORKER_IDENTIFIER.matcher(name).matches();
    }

    private static boolean compatibleDataxField(DatabaseTableColumnRespVO input, DatabaseTableColumnRespVO output,
                                               ProductTypeEnum sourceProduct, ProductTypeEnum targetProduct) {
        String from = baseType(input.getFieldTypeName());
        String to = baseType(output.getFieldTypeName());
        if (sourceProduct == ProductTypeEnum.POSTGRESQL && targetProduct == ProductTypeEnum.POSTGRESQL) {
            return SUPPORTED_TYPES.contains(from) && from.equals(to)
                    && Objects.equals(input.getLength(), output.getLength())
                    && Objects.equals(input.getPrecision(), output.getPrecision())
                    && Objects.equals(input.getScale(), output.getScale());
        }
        return FullSyncDataxAdapter.compatibleColumn(input, output, sourceProduct, targetProduct);
    }

    private static void verifyMatchingKeys(DatabaseTableMetaRespVO source, DatabaseTableMetaRespVO target,
                                           boolean dbSwitch) {
        List<String> keys = target.getPrimaryKeys();
        if (keys == null || keys.isEmpty() || source.getPrimaryKeys() == null
                || !new HashSet<>(keys).equals(new HashSet<>(source.getPrimaryKeys()))
                || target.getColumns().stream().anyMatch(column -> keys.contains(column.getFieldName())
                    && !Boolean.FALSE.equals(column.getNullable()))) {
            throw invalid("周期全量要求来源与目标具有相同的非空主键：" + target.getTableName());
        }
        if (dbSwitch && !keys.equals(source.getPrimaryKeys())) {
            throw invalid("DB Switch 周期同步要求来源与目标的主键列顺序一致：" + target.getTableName());
        }
    }

    private static boolean unsafeIdentifier(String name) {
        return name == null || name.isBlank() || name.indexOf(0) >= 0
                || name.contains("${") || name.contains("$[") || name.contains("!{");
    }

    private static String baseType(String type) {
        String value = Objects.toString(type, "").toUpperCase(Locale.ROOT);
        int parameters = value.indexOf('(');
        return (parameters < 0 ? value : value.substring(0, parameters)).trim();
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
}
