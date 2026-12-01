package cn.iocoder.yudao.framework.dbswitch.runner;

import cn.iocoder.yudao.framework.dbswitch.common.config.BatchLimits;
import cn.iocoder.yudao.framework.dbswitch.common.config.ConfiguredJdbcDrivers;
import cn.iocoder.yudao.framework.dbswitch.common.config.DbSwitchOptions;
import cn.iocoder.yudao.framework.dbswitch.common.entity.MapperConfig;
import cn.iocoder.yudao.framework.dbswitch.common.type.DBTableType;
import cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum;
import cn.iocoder.yudao.framework.dbswitch.config.DbSwitchProperties;
import cn.iocoder.yudao.framework.dbswitch.core.model.ColumnDescription;
import cn.iocoder.yudao.framework.dbswitch.core.model.MetadataValue;
import cn.iocoder.yudao.framework.dbswitch.core.model.TableReadPlan;
import cn.iocoder.yudao.framework.dbswitch.core.schema.NativeSchemaReader;
import cn.iocoder.yudao.framework.dbswitch.core.service.RestrictedSelectGuard;
import cn.iocoder.yudao.framework.dbswitch.data.config.MigrationRequest;
import cn.iocoder.yudao.framework.dbswitch.data.domain.DbSwitchTableResult;
import cn.iocoder.yudao.framework.dbswitch.data.domain.MigrationTermination;
import cn.iocoder.yudao.framework.dbswitch.data.entity.SourceDataSourceProperties;
import cn.iocoder.yudao.framework.dbswitch.data.runtime.DbSwitchRuntime;
import cn.iocoder.yudao.framework.dbswitch.data.service.MigrationService;
import cn.iocoder.yudao.framework.dbswitch.data.util.MigrationWriteModes;
import cn.iocoder.yudao.framework.dbswitch.spi.DatabaseOperation;
import cn.iocoder.yudao.framework.dbswitch.spi.DbSwitchProductDescriptor;
import cn.iocoder.yudao.framework.dbswitch.spi.DbSwitchProductRegistry;
import cn.iocoder.yudao.framework.dbswitch.spi.OperationCapability;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

public final class DbSwitchRunner {

    private static final ProductTypeEnum PRODUCT = ProductTypeEnum.POSTGRESQL;
    private static final int MAX_PAYLOAD_LENGTH = 96 * 1024;
    private static final int MAX_CONNECTION_FILE_BYTES = 256 * 1024;
    private static final int METADATA_TIMEOUT_SECONDS = 15;
    private static final Set<String> PLAN_FIELDS = Set.of("sourceDatabaseId", "sourceSchema", "sourceTable",
            "targetDatabaseId", "targetSchema", "targetTable", "sourceProduct", "targetProduct", "columns",
            "batchSize", "upsertKeys");
    private static final Set<String> CONNECTION_FIELDS = Set.of("jdbcUrl", "username", "password",
            "product", "driverProfileId");
    private static final Set<String> PHYSICAL_TABLE_TYPES = Set.of("TABLE", "BASE TABLE");
    private static final Set<String> HIVE_TABLE_TYPES = Set.of("MANAGED_TABLE", "EXTERNAL_TABLE");
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();
    private static final Pattern NATIVE_TYPE = Pattern.compile(
            "smallint|integer|bigint|boolean|date|text|character varying(?:\\(\\d+\\))?|numeric(?:\\(\\d+,-?\\d+\\))?");

    private DbSwitchRunner() {
    }

    public static void main(String[] args) {
        if (args.length != 1) {
            System.err.println("DB Switch 需要一个工作流计划参数");
            System.exit(2);
            return;
        }
        int result = run(args[0], Path.of(System.getenv().getOrDefault("DBSWITCH_CONNECTIONS_FILE",
                "/opt/datahub/dbswitch/conf/connections.json")));
        if (result != 0) {
            System.exit(result);
        }
    }

    static int run(String payload, Path bindingsFile) {
        var service = new AtomicReference<MigrationService>();
        var stopping = new AtomicBoolean();
        var exited = new CountDownLatch(1);
        Thread owner = Thread.currentThread();
        Thread shutdown = Thread.ofPlatform().unstarted(() -> {
            stopping.set(true);
            try {
                MigrationService active = service.get();
                if (active != null) {
                    active.interrupt();
                } else {
                    owner.interrupt();
                }
                exited.await(20, TimeUnit.SECONDS);
            } catch (InterruptedException cancelled) {
                Thread.currentThread().interrupt();
            }
        });
        Runtime.getRuntime().addShutdownHook(shutdown);
        String phase = "解析同步计划";
        try {
            Plan plan = parsePlan(payload);
            phase = "匹配 Worker 数据源";
            var bindings = readBindings(bindingsFile);
            Binding source = binding(bindings, plan.source(), false);
            Binding target = binding(bindings, plan.target(), true);
            var products = DbSwitchProductRegistry.discover();
            requireProductCapabilities(plan, products);
            phase = "复核源和目标物理表";
            try (var drivers = drivers(bindings);
                 var runtime = new DbSwitchRuntime(products, DbSwitchOptions.defaults().withOlapStreamLoad(false), drivers);
                 var sourceConnection = open(runtime, plan.source(), source);
                 var targetConnection = open(runtime, plan.target(), target)) {
                verifyRelations(plan, runtime, source, target, sourceConnection, targetConnection);
                phase = "执行数据同步";
                var migration = new MigrationService(request(plan, source, target),
                        DbSwitchRunner::logTableResult, null, runtime);
                service.set(migration);
                if (stopping.get()) {
                    migration.interrupt();
                }
                System.out.println("DB Switch 开始执行" + (plan.upsertKeys().isEmpty() ? "已有目标表追加" : "按主键插入或更新"));
                var result = migration.run();
                var tables = result.getTableResultList();
                var transfer = tables.size() == 1 ? tables.getFirst().getTransferSummary() : null;
                if (stopping.get() || !result.getIfAllSuccess().get()
                        || result.getTermination() != MigrationTermination.CONFIRMED || transfer == null
                        || transfer.readRows() != transfer.acknowledgedRows()) {
                    System.err.println("DB Switch 同步未完整成功，请核对已提交行");
                    return 1;
                }
                System.out.printf("DB Switch 同步成功，已确认写入行数=%d%n", transfer.acknowledgedRows());
                return 0;
            }
        } catch (Exception failure) {
            System.err.printf("DB Switch %s失败%s%n", phase, stopping.get() ? "，已请求停止" : "");
            return 1;
        } finally {
            exited.countDown();
            try {
                Runtime.getRuntime().removeShutdownHook(shutdown);
            } catch (IllegalStateException inShutdown) {
                // JVM 已进入停止流程，由已注册的停止处理收敛。
            }
        }
    }

    private static void logTableResult(DbSwitchTableResult table) {
        var progress = table.getBatchProgress();
        System.out.printf("DB Switch 表执行结果=%s，已读取=%d，已确认写入=%d%n",
                table.getIfSuccess().get() ? "成功" : "失败",
                progress == null ? 0 : progress.readRows(), progress == null ? 0 : progress.acknowledgedRows());
        String diagnostic = table.getErrorMsg();
        if (diagnostic != null && diagnostic.matches(
                "Migration failed; type=[A-Za-z0-9_$]+; externalWriteUnconfirmed=(true|false)")) {
            System.err.println(diagnostic);
        }
    }

    static Plan parsePlan(String payload) throws IOException {
        if (payload == null || payload.isEmpty() || payload.length() > MAX_PAYLOAD_LENGTH
                || !payload.matches("[A-Za-z0-9_-]+")) {
            throw new IllegalArgumentException("同步计划编码无效");
        }
        JsonNode node = JSON.readTree(Base64.getUrlDecoder().decode(payload));
        if (node == null || !node.isObject() || node.size() < 7 || node.size() > PLAN_FIELDS.size()) {
            throw new IllegalArgumentException("同步计划字段无效");
        }
        node.fieldNames().forEachRemaining(name -> {
            if (!PLAN_FIELDS.contains(name)) {
                throw new IllegalArgumentException("同步计划含有未知字段");
            }
        });
        Relation source = relation(node, "source");
        Relation target = relation(node, "target");
        if (source.equals(target)) {
            throw new IllegalArgumentException("源表与目标表相同");
        }
        var columns = identifiers(node.path("columns"), 1600, source.product(), target.product());
        JsonNode keyNode = node.path("upsertKeys");
        var keys = keyNode.isMissingNode() ? List.<String>of()
                : identifiers(keyNode, 32, source.product(), target.product());
        if (columns.isEmpty() || !columns.containsAll(keys)) {
            throw new IllegalArgumentException("字段或主键定义无效");
        }
        JsonNode batch = node.path("batchSize");
        int batchSize = batch.isMissingNode() ? 1000 : batch.isIntegralNumber() && batch.canConvertToInt()
                ? batch.intValue() : 0;
        if (batchSize < 1 || batchSize > 10_000) {
            throw new IllegalArgumentException("批次大小无效");
        }
        return new Plan(source, target, columns, batchSize, keys);
    }

    private static List<String> identifiers(JsonNode node, int limit, ProductTypeEnum source, ProductTypeEnum target) {
        if (!node.isArray() || node.size() > limit) {
            throw new IllegalArgumentException("字段列表无效");
        }
        var names = new ArrayList<String>(node.size());
        node.forEach(item -> names.add(identifier(target, identifier(source, item.textValue()))));
        if (new HashSet<>(names).size() != names.size()) {
            throw new IllegalArgumentException("字段列表含有重复名称");
        }
        return List.copyOf(names);
    }

    private static Relation relation(JsonNode node, String prefix) {
        String id = node.path(prefix + "DatabaseId").textValue();
        if (id == null || !id.matches("[1-9][0-9]{0,18}") || Long.parseLong(id) <= 0) {
            throw new IllegalArgumentException("数据源编号无效");
        }
        JsonNode productNode = node.path(prefix + "Product");
        ProductTypeEnum product = productNode.isMissingNode() ? PRODUCT : parseProduct(productNode.textValue());
        String schema = node.path(prefix + "Schema").textValue();
        if (product == ProductTypeEnum.SQLITE3 && (schema == null || schema.isBlank())) {
            schema = "main";
        }
        schema = identifier(product, schema);
        if (product == PRODUCT && (schema.startsWith("pg_") || "information_schema".equals(schema))) {
            throw new IllegalArgumentException("任务不能使用 PostgreSQL 系统模式");
        }
        return new Relation(id, product, schema, identifier(product, node.path(prefix + "Table").textValue()));
    }

    private static ProductTypeEnum parseProduct(String value) {
        if (value == null) {
            throw new IllegalArgumentException("数据库产品无效");
        }
        ProductTypeEnum product = ProductTypeEnum.valueOf(value);
        if (product == ProductTypeEnum.UNKNOWN || !product.isUseSql() || product.getDriveClassName() == null) {
            throw new IllegalArgumentException("不支持当前数据库产品");
        }
        return product;
    }

    private static String identifier(ProductTypeEnum product, String value) {
        if (value == null || value.isBlank() || value.chars().anyMatch(Character::isISOControl)
                || !StandardCharsets.UTF_8.newEncoder().canEncode(value)) {
            throw new IllegalArgumentException("物理标识符无效");
        }
        RestrictedSelectGuard.quotePhysicalIdentifier(product, value);
        return value;
    }

    private static JsonNode readBindings(Path file) throws IOException {
        if (!Files.isRegularFile(file)) {
            throw new IOException("Worker 数据源文件不存在");
        }
        try (var input = Files.newInputStream(file)) {
            byte[] bytes = input.readNBytes(MAX_CONNECTION_FILE_BYTES + 1);
            if (bytes.length > MAX_CONNECTION_FILE_BYTES) {
                throw new IOException("Worker 数据源文件过大");
            }
            JsonNode bindings = JSON.readTree(bytes);
            if (bindings == null || !bindings.isObject()) {
                throw new IOException("Worker 数据源文件无效");
            }
            return bindings;
        }
    }

    private static Binding binding(JsonNode root, Relation relation, boolean target) {
        JsonNode node = root.path(relation.databaseId());
        String url = node.path("jdbcUrl").textValue();
        String user = node.path("username").textValue();
        String password = node.path("password").textValue();
        JsonNode productNode = node.path("product");
        ProductTypeEnum product = productNode.isMissingNode() ? PRODUCT : parseProduct(productNode.textValue());
        String driverProfile = node.path("driverProfileId").textValue();
        if (!node.isObject() || product != relation.product() || url == null || !url.startsWith("jdbc:")
                || user == null || password == null) {
            throw new IllegalArgumentException("Worker 数据源绑定缺失或产品不匹配");
        }
        node.fieldNames().forEachRemaining(field -> {
            if (!CONNECTION_FIELDS.contains(field)) {
                throw new IllegalArgumentException("Worker 数据源绑定配置含有未知字段");
            }
        });
        if (product == PRODUCT && !url.startsWith("jdbc:postgresql://")) {
            throw new IllegalArgumentException("PostgreSQL Worker 数据源需要 PostgreSQL JDBC URL");
        }
        if (product == ProductTypeEnum.SQLITE3 && (!url.startsWith("jdbc:sqlite:file:")
                || !url.matches(target ? ".*[?&]mode=rw(?:&.*)?" : ".*[?&]mode=(?:ro|rw)(?:&.*)?"))) {
            throw new IllegalArgumentException("SQLite Worker 数据源须使用仅打开已有文件的 JDBC URI");
        }
        return new Binding(url, user, password, driverProfile);
    }

    private static ConfiguredJdbcDrivers drivers(JsonNode bindings) throws IOException {
        var profiles = new HashMap<String, DbSwitchProperties.DriverProfile>();
        JsonNode specification = bindings.path("driverProfiles");
        if (!specification.isMissingNode()) {
            if (!specification.isObject() || specification.size() > 64) {
                throw new IllegalArgumentException("Worker JDBC 驱动配置无效");
            }
            var entries = specification.fields();
            while (entries.hasNext()) {
                var entry = entries.next();
                profiles.put(entry.getKey(), JSON.treeToValue(entry.getValue(), DbSwitchProperties.DriverProfile.class));
            }
        }
        return new ConfiguredJdbcDrivers(Map.of(), profiles);
    }

    private static Connection open(DbSwitchRuntime runtime, Relation relation, Binding binding) throws SQLException {
        if (binding.driverProfileId() != null) {
            runtime.drivers().find(relation.product(), binding.driverProfileId()).orElseThrow(() ->
                    new IllegalArgumentException("Worker 未配置数据源的受管 JDBC 驱动"));
        }
        return runtime.openConnection(relation.product(), binding.driverProfileId(),
                binding.jdbcUrl(), binding.username(), binding.password());
    }

    private static void requireProductCapabilities(Plan plan, DbSwitchProductRegistry products) {
        var source = products.product(plan.source().product());
        var target = products.product(plan.target().product());
        requireCapability(source, DatabaseOperation.METADATA);
        requireCapability(source, DatabaseOperation.READ);
        requireCapability(target, DatabaseOperation.METADATA);
        requireCapability(target, plan.upsertKeys().isEmpty()
                ? DatabaseOperation.WRITE_INSERT : DatabaseOperation.WRITE_UPSERT);
        if (source.product() != target.product() && !products.typeMappings().supports(source.product(), target.product())) {
            throw new UnsupportedOperationException("Worker 数据库组合缺少 DB Switch 无损类型映射");
        }
    }

    private static void requireCapability(DbSwitchProductDescriptor product, DatabaseOperation operation) {
        OperationCapability.Status status = product.capabilities().get(operation).status();
        if (status != OperationCapability.Status.DECLARED && status != OperationCapability.Status.VERIFIED) {
            throw new UnsupportedOperationException("Worker 数据库产品缺少声明的运行能力");
        }
    }

    private static void verifyRelations(Plan plan, DbSwitchRuntime runtime, Binding sourceBinding, Binding targetBinding,
            Connection source, Connection target) throws SQLException {
        if (plan.source().product() == PRODUCT) {
            lockPostgresql(source, plan.source());
        }
        if (plan.target().product() == PRODUCT) {
            lockPostgresql(target, plan.target());
        }
        if (samePhysicalRelation(plan, sourceBinding, targetBinding, source, target)) {
            throw new IllegalArgumentException("源端与目标端绑定解析到同一张物理表");
        }
        var sourceTable = verifyTable(runtime, source, plan.source(), false);
        var targetTable = verifyTable(runtime, target, plan.target(), true);
        if (!sourceTable.columns().keySet().equals(Set.copyOf(plan.columns()))
                || !sourceTable.columns().keySet().equals(targetTable.columns().keySet())
                || plan.source().product() == plan.target().product()
                && !sourceTable.columns().equals(targetTable.columns())) {
            throw new IllegalArgumentException("物理字段与发布计划不一致，或者两端原生字段类型不同");
        }
        if (!plan.upsertKeys().isEmpty() && (!plan.upsertKeys().equals(sourceTable.keys())
                || !plan.upsertKeys().equals(targetTable.keys()))) {
            throw new IllegalArgumentException("源端与目标端的实际主键必须与发布计划中的有序主键一致");
        }
    }

    private static boolean samePhysicalRelation(Plan plan, Binding source, Binding target,
            Connection sourceConnection, Connection targetConnection) throws SQLException {
        if (!plan.source().schema().equals(plan.target().schema())
                || !plan.source().table().equals(plan.target().table())) {
            return false;
        }
        if (source.jdbcUrl().equals(target.jdbcUrl())) {
            return true;
        }
        if (plan.source().product() != plan.target().product()) {
            return false;
        }
        return switch (plan.source().product()) {
            case POSTGRESQL -> databaseIdentity(sourceConnection).equals(databaseIdentity(targetConnection));
            case MYSQL -> mysqlServerIdentity(sourceConnection, false).equals(mysqlServerIdentity(targetConnection, false));
            case MARIADB -> mysqlServerIdentity(sourceConnection, true).equals(mysqlServerIdentity(targetConnection, true));
            default -> false;
        };
    }

    private static String mysqlServerIdentity(Connection connection, boolean mariaDb) throws SQLException {
        String identitySql = mariaDb
                ? "SELECT CONCAT_WS('|', @@GLOBAL.server_id, @@GLOBAL.hostname, @@GLOBAL.port, @@GLOBAL.datadir)"
                : "SELECT @@GLOBAL.server_uuid";
        try (var statement = connection.createStatement()) {
            statement.setQueryTimeout(METADATA_TIMEOUT_SECONDS);
            try (var rows = statement.executeQuery(identitySql)) {
                String identity = rows.next() ? rows.getString(1) : null;
                if (identity == null || identity.isBlank() || rows.next()) {
                    throw new SQLException("MySQL 兼容数据库身份无法验证");
                }
                return identity;
            }
        }
    }

    private static void lockPostgresql(Connection connection, Relation relation) throws SQLException {
        if (!"PostgreSQL".equals(connection.getMetaData().getDatabaseProductName())) {
            throw new IllegalArgumentException("连接产品不是 PostgreSQL");
        }
        connection.setAutoCommit(false);
        try (var statement = connection.createStatement()) {
            statement.setQueryTimeout(METADATA_TIMEOUT_SECONDS);
            statement.execute("LOCK TABLE ONLY "
                    + RestrictedSelectGuard.qualifiedTableName(PRODUCT, relation.schema(), relation.table())
                    + " IN ACCESS SHARE MODE NOWAIT");
        }
    }

    private static DatabaseIdentity databaseIdentity(Connection connection) throws SQLException {
        try (var statement = connection.createStatement()) {
            statement.setQueryTimeout(METADATA_TIMEOUT_SECONDS);
            try (var rows = statement.executeQuery(
                    "SELECT pg_catalog.current_database(), pg_catalog.pg_postmaster_start_time()")) {
                if (!rows.next()) {
                    throw new SQLException("无法确认 PostgreSQL 数据库身份");
                }
                return new DatabaseIdentity(rows.getString(1), rows.getTimestamp(2).toInstant());
            }
        }
    }

    private static VerifiedTable verifyTable(DbSwitchRuntime runtime, Connection connection, Relation relation,
            boolean target) throws SQLException {
        if (relation.product() == PRODUCT) {
            return verifyPostgresqlTable(connection, relation, target);
        }
        var dialect = runtime.products().metadata(relation.product());
        var tables = dialect.queryTableList(connection, relation.schema()).stream()
                .filter(table -> relation.schema().equals(table.getSchemaName()) && relation.table().equals(table.getTableName()))
                .filter(table -> table.getTableType() != null && (PHYSICAL_TABLE_TYPES.contains(table.getTableType())
                        || relation.product() == ProductTypeEnum.HIVE && HIVE_TABLE_TYPES.contains(table.getTableType())))
                .toList();
        if (tables.size() != 1) {
            throw new IllegalArgumentException("Worker 找不到发布计划中的物理表");
        }
        Map<String, VerifiedColumn> columns = new HashMap<>();
        for (var column : dialect.queryTableColumnMeta(connection, relation.schema(), relation.table())) {
            if (column.getFieldTypeName() == null || target && column.isAutoIncrement()
                    || columns.putIfAbsent(column.getFieldName(), shape(column, column.getFieldTypeName())) != null) {
                throw new IllegalArgumentException("Worker 物理表字段无法安全验证");
            }
        }
        return new VerifiedTable(columns, dialect.queryTablePrimaryKeys(connection, relation.schema(), relation.table()));
    }

    private static VerifiedTable verifyPostgresqlTable(Connection connection, Relation relation, boolean target)
            throws SQLException {
        var relationSchema = NativeSchemaReader.read(connection, PRODUCT, relation.schema(), relation.table(),
                METADATA_TIMEOUT_SECONDS);
        var extras = relationSchema.additionalObjects();
        if (!Boolean.TRUE.equals(relationSchema.existence().value()) || !extras.known()
                || extras.value() != null && extras.value().stream().anyMatch(DbSwitchRunner::unsupportedObject)) {
            throw new IllegalArgumentException("仅支持无触发器、策略或重写规则的普通物理表");
        }
        Map<String, VerifiedColumn> result = new HashMap<>();
        for (var column : relationSchema.columns()) {
            var evidence = column.getMetadataEvidence();
            String type = evidence.nativeType().value();
            String defaultExpression = evidence.defaultExpression().value();
            if (type == null || !NATIVE_TYPE.matcher(type).matches()
                    || target && (evidence.identity().state() != MetadataValue.State.ABSENT
                    || evidence.generatedExpression().state() != MetadataValue.State.ABSENT
                    || defaultExpression != null && defaultExpression.contains("nextval("))) {
                throw new IllegalArgumentException("物理表含有未开放的字段类型或自动生成列");
            }
            result.put(column.getFieldName(), shape(column, type));
        }
        return new VerifiedTable(result, relationSchema.primaryKeys());
    }

    private static VerifiedColumn shape(ColumnDescription column, String nativeType) {
        return new VerifiedColumn(nativeType, column.getFieldType(), column.getLength(), column.getPrecision(),
                column.getScaleSize());
    }

    private static boolean unsupportedObject(String name) {
        return "table-options".equals(name) || name.startsWith("trigger:") || name.startsWith("policy:")
                || name.startsWith("rule:");
    }

    private static MigrationRequest request(Plan plan, Binding source, Binding target) {
        var request = new MigrationRequest();
        request.setExpectedPhysicalColumns(plan.columns());
        var input = new SourceDataSourceProperties();
        input.setSourceProductType(plan.source().product());
        input.setUrl(source.jdbcUrl());
        input.setDriverClassName(plan.source().product().getDriveClassName());
        input.setDriverProfileId(source.driverProfileId());
        input.setUsername(source.username());
        input.setPassword(source.password());
        input.setSourceSchema(plan.source().schema());
        input.setPoolSize(2);
        input.setTableType(DBTableType.TABLE);
        input.setIncludeOrExclude(1);
        input.setSourceTableNames(List.of(plan.source().table()));
        if (!plan.upsertKeys().isEmpty()) {
            input.setSourcePrimaryKeys(plan.upsertKeys());
        }
        if (plan.source().product() == PRODUCT) {
            input.setTableReadMode(TableReadPlan.ReadMode.ONLY);
        }
        input.setFetchSize(plan.batchSize());
        var mapping = new MapperConfig();
        mapping.setTargetTableName(plan.target().table());
        input.setConfigMap(Map.of(plan.source().table(), mapping));
        request.getSource().add(input);
        var output = request.getTarget();
        output.setTargetProductType(plan.target().product());
        output.setUrl(target.jdbcUrl());
        output.setDriverClassName(plan.target().product().getDriveClassName());
        output.setDriverProfileId(target.driverProfileId());
        output.setUsername(target.username());
        output.setPassword(target.password());
        output.setTargetSchema(plan.target().schema());
        output.setPoolSize(2);
        output.setWriteMode(plan.upsertKeys().isEmpty() ? MigrationWriteModes.APPEND_EXISTING
                : MigrationWriteModes.UPSERT_EXISTING);
        var limits = BatchLimits.defaults();
        output.setBatchLimits(new BatchLimits(plan.batchSize(), limits.maxBatchBytes(), limits.maxCellBytes(),
                limits.maxBindParameters(), limits.maxBatchAgeMillis()));
        return request;
    }

    record Relation(String databaseId, ProductTypeEnum product, String schema, String table) {
    }

    record Plan(Relation source, Relation target, List<String> columns, int batchSize, List<String> upsertKeys) {
    }

    private record VerifiedTable(Map<String, VerifiedColumn> columns, List<String> keys) {
    }

    private record VerifiedColumn(String nativeType, int jdbcType, Integer length, Integer precision, int scale) {
    }

    private record Binding(String jdbcUrl, String username, String password, String driverProfileId) {
    }

    private record DatabaseIdentity(String database, Instant postmasterStartedAt) {
    }
}
