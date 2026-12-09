package cn.iocoder.yudao.module.dataforge.service.fullsync;

import cn.iocoder.yudao.framework.common.exception.ServiceException;
import cn.iocoder.yudao.framework.common.util.json.JsonUtils;
import cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum;
import cn.iocoder.yudao.framework.dolphinscheduler.model.WorkflowDefinitionParameters;
import cn.iocoder.yudao.framework.etl.core.connection.EtlConnectionInfo;
import cn.iocoder.yudao.module.dataforge.controller.admin.database.vo.DatabaseTableColumnRespVO;
import cn.iocoder.yudao.module.dataforge.controller.admin.database.vo.DatabaseTableMetaRespVO;
import cn.iocoder.yudao.module.dataforge.controller.admin.database.vo.DatabaseTableRespVO;
import cn.iocoder.yudao.module.dataforge.controller.admin.fullsync.vo.FullSyncWizardConfigVO;
import cn.iocoder.yudao.module.dataforge.service.access.config.AccessTableMapping;
import cn.iocoder.yudao.module.dataforge.service.database.DatabaseService;
import cn.iocoder.yudao.module.dataforge.service.etl.EtlConnectionResolverAdapter;
import cn.iocoder.yudao.module.dataforge.service.integration.IntegrationRuntimeProperties;
import cn.iocoder.yudao.module.dataforge.service.security.ExecutionAccessService;
import org.apache.commons.codec.digest.DigestUtils;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class FullSyncPlanCompilerTest {

    @Mock private ExecutionAccessService access;
    @Mock private EtlConnectionResolverAdapter connections;
    @Mock private DatabaseService databases;
    @Mock private FullSyncDsRuntime runtime;
    @Mock private FullSyncProductCatalog catalogs;
    private FullSyncPlanCompiler compiler;
    private IntegrationRuntimeProperties properties;

    @BeforeEach
    void setUp() {
        properties = new IntegrationRuntimeProperties();
        properties.setDsProjectCode(123L);
        properties.setTenantCode("datahub");
        properties.setSeaTunnelDatabaseIds(Set.of(10L, 11L));
        compiler = new FullSyncPlanCompiler();
        ReflectionTestUtils.setField(compiler, "access", access);
        ReflectionTestUtils.setField(compiler, "connections", connections);
        ReflectionTestUtils.setField(compiler, "databases", databases);
        ReflectionTestUtils.setField(compiler, "properties", properties);
        ReflectionTestUtils.setField(compiler, "runtime", runtime);
        ReflectionTestUtils.setField(compiler, "catalogs", catalogs);
    }

    @Test
    void compilesOneOrderedSeaTunnelNodePerMappingWithCredentialFreePlan() {
        useSeaTunnelWorker();
        allow("POSTGRESQL");
        usePostgresConnections();
        tablePair("orders", "ods_orders");
        tablePair("items", "ods_items");
        var config = config();
        config.setSeatunnelConfig("不允许用户提交原生运行脚本");
        config.setSourceSelectedTables(List.of("orders", "items"));
        config.setConfigMap(Map.of("orders", target("ods_orders"), "items", target("ods_items")));

        var plan = compiler.compile(9L, config);

        assertEquals(2, plan.nodes().size());
        assertFalse(plan.repeatable());
        assertEquals(58L, plan.environmentCode());
        assertTrue(plan.fingerprint().matches("[0-9a-f]{64}"));
        var first = plan.nodes().getFirst();
        assertEquals("SEATUNNEL", first.taskType());
        assertEquals(List.of(first.id()), plan.nodes().getLast().upstream());
        // 键序固定：摘要按它序列化，不能随 JVM 的集合遍历顺序变化。
        assertEquals(List.of("localParams", "rawScript", "resourceList", "startupScript", "useCustom"),
                List.copyOf(first.parameters().keySet()));
        assertFalse(plan.realtime());
        assertEquals("seatunnel.sh", first.parameters().get("startupScript"));
        assertEquals(true, first.parameters().get("useCustom"));
        assertEquals(Map.ofEntries(Map.entry("sourceDatabaseId", "10"), Map.entry("targetDatabaseId", "11"),
                Map.entry("sourceProduct", "POSTGRESQL"), Map.entry("targetProduct", "POSTGRESQL"),
                Map.entry("sourceSchema", "public"), Map.entry("sourceTable", "orders"),
                Map.entry("targetSchema", "public"), Map.entry("targetTable", "ods_orders"),
                Map.entry("columns", List.of("id")), Map.entry("sourceColumns", List.of("id")),
                Map.entry("batchSize", 1000), Map.entry("upsertKeys", List.of())),
                JsonUtils.parseMap(first.parameters().get("rawScript").toString()));
        var workflow = WorkflowDefinitionParameters.build("同步", "", plan.nodes(), List.of(35L, 36L),
                new WorkflowDefinitionParameters.Execution("MEDIUM", "default", 58L, 0, 1, 0, "SERIAL_WAIT"));
        assertEquals("SEATUNNEL", JsonUtils.parseArray(workflow.getTaskDefinitionJson(), Map.class).getFirst()
                .get("taskType"));
        verify(access).requireDatabase(10L);
        verify(access).requireDatabase(11L);
        assertEquals(plan.fingerprint(), compiler.compile(9L, config).fingerprint());
    }

    @Test
    void continuingOnFailureFreezesIndependentBatchNodesForManualAndCron() {
        useSeaTunnelWorker();
        allow("POSTGRESQL");
        usePostgresConnections();
        tablePair("orders", "ods_orders");
        tablePair("items", "ods_items");
        var config = config();
        var single = compiler.compile(9L, config);
        config.setErrorContinue(true);
        assertFalse(compiler.compile(9L, config).frozenAs(single.fingerprint()));
        config.setSourceSelectedTables(List.of("orders", "items"));
        config.setConfigMap(Map.of("orders", target("ods_orders"), "items", target("ods_items")));
        for (boolean cron : List.of(false, true)) {
            if (cron) periodic(config);
            config.setErrorContinue(false);
            var stop = compiler.compile(9L, config);
            assertEquals(List.of(stop.nodes().getFirst().id()), stop.nodes().getLast().upstream());
            config.setErrorContinue(true);
            var proceed = compiler.compile(9L, config);
            assertEquals(2, proceed.nodes().size());
            assertTrue(proceed.nodes().stream().allMatch(node -> node.upstream().isEmpty()));
            assertFalse(proceed.frozenAs(stop.fingerprint()));
        }
    }

    @Test
    void parallelLimitOfAContinuingTaskIsFrozenIntoEveryTablePlan() {
        useSeaTunnelWorker();
        allow("POSTGRESQL");
        usePostgresConnections();
        tablePair("orders", "ods_orders");
        tablePair("items", "ods_items");
        var config = config();
        config.setErrorContinue(true);
        config.setSourceSelectedTables(List.of("orders", "items"));
        config.setConfigMap(Map.of("orders", target("ods_orders"), "items", target("ods_items")));
        var unlimited = compiler.compile(9L, config);
        // 没有设置上限的任务，计划和摘要保持原样，已发布的任务不受影响。
        assertTrue(unlimited.nodes().stream().noneMatch(node ->
                JsonUtils.parseMap(node.parameters().get("rawScript").toString()).containsKey("concurrency")));

        config.setMaxParallelTables(3);
        var limited = compiler.compile(9L, config);

        assertEquals(2, limited.nodes().size());
        for (var node : limited.nodes()) {
            assertTrue(node.upstream().isEmpty());
            assertEquals(Map.of("taskId", "9", "limit", 3),
                    JsonUtils.parseMap(node.parameters().get("rawScript").toString()).get("concurrency"));
        }
        assertFalse(limited.frozenAs(unlimited.fingerprint()));
        config.setMaxParallelTables(4);
        assertFalse(compiler.compile(9L, config).frozenAs(limited.fingerprint()));
    }

    @Test
    void parallelLimitHasNoEffectOnTasksThatRunTableByTable() {
        useSeaTunnelWorker();
        allow("POSTGRESQL");
        usePostgresConnections();
        tablePair("orders", "ods_orders");
        var config = config();
        var serial = compiler.compile(9L, config);

        config.setMaxParallelTables(3);

        assertTrue(compiler.compile(9L, config).frozenAs(serial.fingerprint()));
    }

    @Test
    void parallelLimitOutsideTheTaskTableRangeIsRefusedBeforeInspectingTables() {
        when(runtime.environmentCode("SEATUNNEL")).thenReturn(58L);
        var config = config();
        config.setErrorContinue(true);
        for (int invalid : List.of(0, -1, 101)) {
            config.setMaxParallelTables(invalid);
            assertTrue(assertThrows(ServiceException.class, () -> compiler.compile(9L, config))
                    .getMessage().contains("同时同步的表数须为 1 至 100"));
        }
        verifyNoInteractions(databases, access, catalogs, connections);
    }

    @Test
    void blocksUnimplementedDirtyRowRetentionAndCdcBranchingBeforeInspectingTables() {
        when(runtime.environmentCode("SEATUNNEL")).thenReturn(58L);
        var config = config();
        config.setDirtyDataStrategy("CONTINUE");
        assertTrue(assertThrows(ServiceException.class, () -> compiler.compile(9L, config))
                .getMessage().contains("留存"));
        config.setDirtyDataStrategy("STOP");
        config.setExecutionMethod("REALTIME");
        config.setTaskType(1);
        config.setErrorContinue(true);
        assertTrue(assertThrows(ServiceException.class, () -> compiler.compile(9L, config))
                .getMessage().contains("实时"));
        verifyNoInteractions(databases, access, catalogs, connections);
    }

    @Test
    void rejectsIgnoreForOtherTargetsBeforeInspectingTables() {
        useSeaTunnelWorker();
        usePostgresConnections();
        var config = config();
        config.setDirtyDataStrategy("IGNORE");
        assertTrue(assertThrows(ServiceException.class, () -> compiler.compile(9L, config))
                .getMessage().contains("Doris"));
        verifyNoInteractions(databases);
    }

    @Test
    void periodicTasksUpsertByMatchingNonNullPrimaryKeys() {
        useSeaTunnelWorker();
        allow("POSTGRESQL");
        usePostgresConnections();
        tablePair("orders", "ods_orders");
        var config = config();
        config.setBatchSize(512);
        var manual = compiler.compile(9L, config);
        periodic(config);

        var plan = compiler.compile(9L, config);

        assertTrue(plan.repeatable());
        assertNotEquals(manual.fingerprint(), plan.fingerprint());
        var workerPlan = JsonUtils.parseMap(plan.nodes().getFirst().parameters().get("rawScript").toString());
        assertEquals(List.of("id"), workerPlan.get("upsertKeys"));
        assertEquals(512, workerPlan.get("batchSize"));

        var target = table("ods_orders");
        target.setPrimaryKeys(List.of());
        when(databases.getTableMeta(11L, "ods_orders")).thenReturn(target);
        assertThrows(ServiceException.class, () -> compiler.compile(9L, config));
    }

    @Test
    void periodicTasksAllowAutomaticRetryWhileManualAppendDoesNot() {
        useSeaTunnelWorker();
        allow("POSTGRESQL");
        usePostgresConnections();
        var config = config();
        config.setRetryTimes(2);

        assertThrows(ServiceException.class, () -> compiler.compile(9L, config));
        verifyNoInteractions(databases);

        tablePair("orders", "ods_orders");
        periodic(config);
        assertTrue(compiler.compile(9L, config).repeatable());
    }

    @Test
    void requiresManagedSeaTunnelWorkerAndConnectionsBeforeAccessingDatabase() {
        when(runtime.environmentCode("SEATUNNEL")).thenReturn(58L);
        when(catalogs.seaTunnelWorkerGroups()).thenReturn(List.of());
        assertThrows(ServiceException.class, () -> compiler.compile(9L, config()));

        when(catalogs.seaTunnelWorkerGroups()).thenReturn(List.of("default"));
        properties.setSeaTunnelDatabaseIds(Set.of(10L));
        assertThrows(ServiceException.class, () -> compiler.compile(9L, config()));
        verifyNoInteractions(access, connections, databases);
    }

    @Test
    void rejectsOtherEnginesBeforeAccessingDatabase() {
        when(runtime.environmentCode("SEATUNNEL")).thenReturn(58L);
        for (String engine : List.of("DATAX", "DBSWITCH", "SPARK", "FLINK")) {
            var config = config();
            config.setEngine(engine);
            assertThrows(ServiceException.class, () -> compiler.compile(9L, config));
        }
        verifyNoInteractions(access, connections, databases, catalogs);
    }

    @Test
    void rejectsUnsupportedTargetProductBeforeReadingTableMetadata() {
        useSeaTunnelWorker();
        allow("POSTGRESQL");
        when(connections.resolve(10L)).thenReturn(connection(10L, ProductTypeEnum.POSTGRESQL));
        when(connections.resolve(11L)).thenReturn(connection(11L, ProductTypeEnum.DORIS));
        assertThrows(ServiceException.class, () -> compiler.compile(9L, config()));
        verifyNoInteractions(databases);
    }

    @Test
    void dorisTargetAppendsToDuplicateKeyTablesAndOverwritesUniqueKeyTablesByKey() {
        useSeaTunnelWorker();
        var targets = List.of("DORIS", "POSTGRESQL");
        when(catalogs.products()).thenReturn(new FullSyncProductCatalog.Products(
                List.of("POSTGRESQL"), targets, targets, Map.of("POSTGRESQL", targets)));
        when(connections.resolve(10L)).thenReturn(connection(10L, ProductTypeEnum.POSTGRESQL));
        when(connections.resolve(11L)).thenReturn(connection(11L, ProductTypeEnum.DORIS));
        when(databases.getTableMeta(10L, "orders")).thenReturn(table("orders"));
        var doris = table("ods_orders");
        doris.getColumns().getFirst().setFieldTypeName("BIGINT");
        String ddl = "CREATE TABLE `ods_orders` (`id` bigint NOT NULL) ENGINE=OLAP DUPLICATE KEY(`id`) "
                + "DISTRIBUTED BY HASH(`id`) BUCKETS 1 PROPERTIES('replication_num'='1')";
        doris.setCreateSql(ddl);
        when(databases.getTableMeta(11L, "ods_orders")).thenReturn(doris);
        var manual = config();
        var periodic = config();
        periodic(periodic);

        // DUPLICATE KEY 表只追加：手动任务可以写，周期任务会重复写入，拒绝。
        var appended = JsonUtils.parseMap(compiler.compile(9L, manual).nodes().getFirst()
                .parameters().get("rawScript").toString());
        assertEquals("DORIS", appended.get("targetProduct"));
        assertEquals("public", appended.get("targetSchema"));
        assertEquals(List.of(), appended.get("upsertKeys"));
        assertFalse(appended.containsKey("dirtyDataStrategy"));
        var strict = compiler.compile(9L, manual);
        manual.setDirtyDataStrategy("IGNORE");
        var ignoring = compiler.compile(9L, manual);
        assertFalse(ignoring.frozenAs(strict.fingerprint()));
        assertEquals("IGNORE", JsonUtils.parseMap(ignoring.nodes().getFirst().parameters()
                .get("rawScript").toString()).get("dirtyDataStrategy"));
        assertThrows(ServiceException.class, () -> compiler.compile(9L, periodic));

        // UNIQUE KEY 表按键覆盖：周期任务可以写，键须与来源主键一致。
        doris.setCreateSql(ddl.replace("DUPLICATE", "UNIQUE"));
        periodic.setDirtyDataStrategy("IGNORE");
        var plan = compiler.compile(9L, periodic);
        assertTrue(plan.repeatable());
        assertEquals("IGNORE", JsonUtils.parseMap(plan.nodes().getFirst().parameters()
                .get("rawScript").toString()).get("dirtyDataStrategy"));
        assertEquals(List.of("id"), JsonUtils.parseMap(plan.nodes().getFirst().parameters().get("rawScript").toString())
                .get("upsertKeys"));
        assertThrows(ServiceException.class, () -> compiler.compile(9L, manual));
        var source = table("orders");
        source.setPrimaryKeys(List.of());
        when(databases.getTableMeta(10L, "orders")).thenReturn(source);
        assertThrows(ServiceException.class, () -> compiler.compile(9L, periodic));

        // 表模型无法核对时一律拒绝。
        when(databases.getTableMeta(10L, "orders")).thenReturn(table("orders"));
        for (String unverifiable : new String[] {null, "", "CREATE TABLE `ods_orders` (`id` bigint NOT NULL)"}) {
            doris.setCreateSql(unverifiable);
            assertThrows(ServiceException.class, () -> compiler.compile(9L, manual));
            assertThrows(ServiceException.class, () -> compiler.compile(9L, periodic));
        }
    }

    @Test
    void rejectsIncompatibleColumnsAndUnsafeWorkerIdentifiers() {
        useSeaTunnelWorker();
        allow("POSTGRESQL");
        usePostgresConnections();
        when(databases.getTableMeta(10L, "orders")).thenReturn(table("orders"));
        var narrow = table("ods_orders");
        narrow.getColumns().getFirst().setFieldTypeName("int4");
        when(databases.getTableMeta(11L, "ods_orders")).thenReturn(narrow);
        assertThrows(ServiceException.class, () -> compiler.compile(9L, config()));

        var source = table("orders");
        source.getColumns().getFirst().setFieldName("order-id");
        source.setPrimaryKeys(List.of("order-id"));
        var target = table("ods_orders");
        target.getColumns().getFirst().setFieldName("order-id");
        target.setPrimaryKeys(List.of("order-id"));
        when(databases.getTableMeta(10L, "orders")).thenReturn(source);
        when(databases.getTableMeta(11L, "ods_orders")).thenReturn(target);
        assertThrows(ServiceException.class, () -> compiler.compile(9L, config()));
    }

    @Test
    void fingerprintsFrozenBeforeTheKeyOrderFixStillMatchThePlan() {
        useSeaTunnelWorker();
        allow("POSTGRESQL");
        usePostgresConnections();
        tablePair("orders", "ods_orders");
        var config = config();
        var plan = compiler.compile(9L, config);
        var evidence = plan.evidence();

        // 按另一种键序整体序列化，得到修复前某次启动可能冻结下来的摘要。
        var order = List.of("resourceList", "rawScript", "useCustom", "localParams", "startupScript");
        var reordered = evidence.nodes().stream().map(node -> {
            var parameters = new LinkedHashMap<String, Object>();
            order.forEach(key -> parameters.put(key, node.parameters().get(key)));
            return new WorkflowDefinitionParameters.Node(node.id(), node.name(), node.taskType(), parameters,
                    node.upstream(), node.priority());
        }).toList();
        var parts = new ArrayList<Object>(evidence.before());
        parts.add(reordered);
        parts.addAll(evidence.after());
        String legacy = DigestUtils.sha256Hex(JsonUtils.toJsonString(parts));

        assertNotEquals(plan.fingerprint(), legacy);
        assertTrue(plan.frozenAs(legacy));
        assertTrue(plan.frozenAs(plan.fingerprint()));
        assertEquals(120, evidence.legacyFingerprints().size());
        // 键序修复之后、改按表结构计算之前冻结的摘要，是固定键序下的同一组成。
        var fixedOrder = new ArrayList<Object>(evidence.before());
        fixedOrder.add(evidence.nodes());
        fixedOrder.addAll(evidence.after());
        assertTrue(evidence.legacyFingerprints().contains(DigestUtils.sha256Hex(JsonUtils.toJsonString(fixedOrder))));
        assertFalse(plan.frozenAs("0".repeat(64)));
        assertFalse(plan.frozenAs(null));

        // 计划内容变了，历史摘要也不再匹配。
        config.setBatchSize(2000);
        assertFalse(compiler.compile(9L, config).frozenAs(legacy));
    }

    @Test
    void fingerprintIgnoresDdlTextCommentsAndDefaultsThatDoNotChangeHowRowsAreWritten() {
        useSeaTunnelWorker();
        allow("POSTGRESQL");
        usePostgresConnections();
        var source = table("orders");
        var target = table("ods_orders");
        source.setCreateSql("CREATE TABLE `orders` (`id` bigint NOT NULL AUTO_INCREMENT) AUTO_INCREMENT=5");
        target.setCreateSql("CREATE TABLE `ods_orders` (`id` bigint NOT NULL) AUTO_INCREMENT=5");
        when(databases.getTableMeta(10L, "orders")).thenReturn(source);
        when(databases.getTableMeta(11L, "ods_orders")).thenReturn(target);
        var config = config();
        String published = compiler.compile(9L, config).fingerprint();

        // 表里每写入一行，MySQL 建表语句里的自增起点就变一次；注释和默认值的调整同样不影响读写。
        source.setCreateSql("CREATE TABLE `orders` (`id` bigint NOT NULL AUTO_INCREMENT) AUTO_INCREMENT=6");
        target.setCreateSql("CREATE TABLE `ods_orders` (`id` bigint NOT NULL) AUTO_INCREMENT=6");
        source.setRemarks("订单");
        target.setRemarks("订单明细层");
        source.getColumns().getFirst().setRemarks("订单编号");
        source.getColumns().getFirst().setDefaultValue("0");

        var later = compiler.compile(9L, config);
        assertEquals(published, later.fingerprint());
        assertTrue(later.frozenAs(published));
    }

    @Test
    void fingerprintFollowsEveryTablePropertyThatDecidesHowRowsAreReadAndWritten() {
        useSeaTunnelWorker();
        allow("POSTGRESQL");
        usePostgresConnections();
        var config = config();
        tablePair("orders", "ods_orders");
        var published = compiler.compile(9L, config).fingerprint();
        Map<String, java.util.function.Consumer<DatabaseTableMetaRespVO>> changes = new LinkedHashMap<>();
        changes.put("可空性", meta -> meta.getColumns().getFirst().setNullable(true));
        changes.put("长度", meta -> meta.getColumns().getFirst().setLength(19));
        changes.put("精度", meta -> meta.getColumns().getFirst().setPrecision(19));
        changes.put("小数位", meta -> meta.getColumns().getFirst().setScale(2));
        changes.put("主键标记", meta -> meta.getColumns().getFirst().setPk(true));
        changes.put("分区键", meta -> meta.getColumns().getFirst().setPartitionKey(true));
        changes.put("主键", meta -> meta.setPrimaryKeys(List.of()));
        changes.put("表类型", meta -> meta.setTableType("BASE TABLE"));
        changes.forEach((property, change) -> {
            var source = table("orders");
            var target = table("ods_orders");
            change.accept(source);
            change.accept(target);
            when(databases.getTableMeta(10L, "orders")).thenReturn(source);
            when(databases.getTableMeta(11L, "ods_orders")).thenReturn(target);
            assertFalse(compiler.compile(9L, config).frozenAs(published), property);
        });
        // 目标列不允许自增，只在来源一侧变化。
        var source = table("orders");
        source.getColumns().getFirst().setAutoIncrement(true);
        when(databases.getTableMeta(10L, "orders")).thenReturn(source);
        when(databases.getTableMeta(11L, "ods_orders")).thenReturn(table("ods_orders"));
        assertFalse(compiler.compile(9L, config).frozenAs(published), "自增");
    }

    @Test
    void fingerprintsFrozenFromTheFullTableMetadataStillMatchBatchAndRealtimePlans() {
        useSeaTunnelWorker();
        when(catalogs.seaTunnelCdcWorkerGroups()).thenReturn(List.of("default"));
        allowRealtime("POSTGRESQL");
        usePostgresConnections();
        var source = table("orders");
        var target = table("ods_orders");
        source.setCreateSql("CREATE TABLE orders (id int8 NOT NULL)");
        when(databases.getTableMeta(10L, "orders")).thenReturn(source);
        when(databases.getTableMeta(11L, "ods_orders")).thenReturn(target);
        for (var config : List.of(config(), realtime(config()))) {
            var plan = compiler.compile(9L, config);
            // 改按表结构计算之前，摘要直接取自整份表元数据；这样发布的任务不重新发布也要能通过运行前核对。
            String legacy = DigestUtils.sha256Hex(JsonUtils.toJsonString(java.util.Arrays.asList(
                    9L, 123L, config.getWorkerGroup(), "datahub", 58L, "revision-10", "revision-11",
                    List.of(List.of(source, target)), plan.nodes(), config.getTaskPriority(),
                    config.getExecutionStrategy(), config.getRetryTimes(), config.getRetryInterval(),
                    config.getDelayTime(), "")));

            assertNotEquals(legacy, plan.fingerprint(), config.getExecutionMethod());
            assertTrue(plan.frozenAs(legacy), config.getExecutionMethod());
            // 旧摘要仍然随整份元数据变化，不会因此放过表结构的改动。
            target.setCreateSql("CREATE TABLE ods_orders (id int8 NOT NULL, extra text)");
            assertFalse(compiler.compile(9L, config).frozenAs(legacy), config.getExecutionMethod());
            target.setCreateSql(null);
        }
    }

    @Test
    void realtimeTaskCompilesIntoOneStreamNodeCarryingEveryTable() {
        useSeaTunnelWorker();
        when(catalogs.seaTunnelCdcWorkerGroups()).thenReturn(List.of("default"));
        allowRealtime("POSTGRESQL");
        usePostgresConnections();
        tablePair("orders", "ods_orders");
        tablePair("items", "items");
        var config = realtime(config());
        config.setSourceSelectedTables(List.of("orders", "items"));
        config.setConfigMap(Map.of("orders", target("ods_orders"), "items", target("items")));
        config.setRetryTimes(3);
        config.setRetryInterval(2);

        var plan = compiler.compile(9L, config);

        assertTrue(plan.realtime());
        assertTrue(plan.repeatable());
        assertEquals(1, plan.nodes().size());
        var node = plan.nodes().getFirst();
        assertEquals("stream", node.id());
        assertEquals("SEATUNNEL", node.taskType());
        assertEquals(List.of(), node.upstream());
        assertEquals("seatunnel.sh", node.parameters().get("startupScript"));
        // 字段与 Worker 启动器的 CDC_PLAN_FIELDS 一一对应；失败重试的间隔换算为秒交给 Zeta。
        assertEquals(Map.ofEntries(Map.entry("mode", "CDC"), Map.entry("taskId", "9"),
                Map.entry("sourceDatabaseId", "10"), Map.entry("targetDatabaseId", "11"),
                Map.entry("sourceProduct", "POSTGRESQL"), Map.entry("targetProduct", "POSTGRESQL"),
                Map.entry("sourceSchema", "public"), Map.entry("targetSchema", "public"),
                Map.entry("tables", List.of(Map.of("source", "orders", "target", "ods_orders"),
                        Map.of("source", "items", "target", "items"))),
                Map.entry("batchSize", 1000), Map.entry("startupMode", "INITIAL"), Map.entry("syncDelete", false),
                Map.entry("retryTimes", 3), Map.entry("retryIntervalSeconds", 120)),
                JsonUtils.parseMap(node.parameters().get("rawScript").toString()));
        assertTrue(plan.frozenAs(plan.fingerprint()));
        assertEquals(plan.fingerprint(), compiler.compile(9L, config).fingerprint());

        // 启动方式和删除处理进入冻结的运行计划，发布后改动会被运行前核对拦下。
        config.setCdcSyncDelete(true);
        assertNotEquals(plan.fingerprint(), compiler.compile(9L, config).fingerprint());
        config.setCdcSyncDelete(false);
        config.setCdcStartupMode("LATEST");
        assertNotEquals(plan.fingerprint(), compiler.compile(9L, config).fingerprint());
    }

    @Test
    void realtimeTaskRequiresACdcWorkerGroupAndExplicitCdcOptionsBeforeAccessingDatabase() {
        useSeaTunnelWorker();
        when(catalogs.seaTunnelCdcWorkerGroups()).thenReturn(List.of(), List.of("default"));
        var config = realtime(config());

        var failure = assertThrows(ServiceException.class, () -> compiler.compile(9L, config));
        assertTrue(failure.getMessage().contains("CDC 启动器"));
        config.setCdcStartupMode(null);
        assertThrows(ServiceException.class, () -> compiler.compile(9L, config));
        config.setCdcStartupMode("SPECIFIC");
        assertThrows(ServiceException.class, () -> compiler.compile(9L, config));
        config.setCdcStartupMode("LATEST");
        config.setCdcSyncDelete(null);
        assertThrows(ServiceException.class, () -> compiler.compile(9L, config));

        verifyNoInteractions(access, connections, databases);
    }

    @Test
    void realtimeTaskOnlyRunsBetweenVerifiedProductsAndTablesWithMatchingPrimaryKeys() {
        useSeaTunnelWorker();
        when(catalogs.seaTunnelCdcWorkerGroups()).thenReturn(List.of("default"));
        usePostgresConnections();
        var products = List.of("POSTGRESQL");
        var directions = Map.of("POSTGRESQL", products);
        // 批任务支持的方向不代表实时同步也支持。
        when(catalogs.products()).thenReturn(
                new FullSyncProductCatalog.Products(products, products, products, directions),
                new FullSyncProductCatalog.Products(products, products, products, directions, directions));
        var config = realtime(config());

        assertThrows(ServiceException.class, () -> compiler.compile(9L, config));
        verifyNoInteractions(databases);

        when(databases.getTableMeta(10L, "orders")).thenReturn(table("orders"));
        var keyless = table("ods_orders");
        keyless.setPrimaryKeys(List.of());
        when(databases.getTableMeta(11L, "ods_orders")).thenReturn(keyless);
        var failure = assertThrows(ServiceException.class, () -> compiler.compile(9L, config));
        assertTrue(failure.getMessage().contains("实时同步要求来源与目标具有相同的非空主键"));
    }

    @Test
    void batchTasksPairColumnsThatDifferOnlyInCaseAndKeepBothSpellings() {
        useSeaTunnelWorker();
        var targets = List.of("POSTGRESQL", "CLICKHOUSE");
        when(catalogs.products()).thenReturn(new FullSyncProductCatalog.Products(
                List.of("ORACLE"), targets, List.of("POSTGRESQL"), Map.of("ORACLE", targets)));
        when(connections.resolve(10L)).thenReturn(connection(10L, ProductTypeEnum.ORACLE));
        when(connections.resolve(11L)).thenReturn(connection(11L, ProductTypeEnum.POSTGRESQL));
        // Oracle 把未加引号的标识符存成大写，PostgreSQL 存成小写。
        var source = table("orders");
        var key = source.getColumns().getFirst();
        key.setFieldName("ID");
        key.setFieldTypeName("NUMBER");
        key.setPrecision(18);
        key.setScale(0);
        source.setPrimaryKeys(List.of("ID"));
        when(databases.getTableMeta(10L, "orders")).thenReturn(source);
        when(databases.getTableMeta(11L, "ods_orders")).thenReturn(table("ods_orders"));
        var config = config();
        periodic(config);

        var plan = compiler.compile(9L, config);

        var workerPlan = JsonUtils.parseMap(plan.nodes().getFirst().parameters().get("rawScript").toString());
        assertEquals(List.of("ID"), workerPlan.get("sourceColumns"));
        assertEquals(List.of("id"), workerPlan.get("columns"));
        assertEquals(List.of("id"), workerPlan.get("upsertKeys"));
        assertEquals("ORACLE", workerPlan.get("sourceProduct"));

        // 名称不只是大小写不同时仍然拒绝。
        key.setFieldName("ORDER_ID");
        source.setPrimaryKeys(List.of("ORDER_ID"));
        assertThrows(ServiceException.class, () -> compiler.compile(9L, config));
    }

    @Test
    void existingTargetColumnsArePairedByNameWhateverTheirOrder() {
        useSeaTunnelWorker();
        var targets = List.of("POSTGRESQL", "CLICKHOUSE");
        when(catalogs.products()).thenReturn(new FullSyncProductCatalog.Products(
                List.of("ORACLE"), targets, List.of("POSTGRESQL"), Map.of("ORACLE", targets)));
        when(connections.resolve(10L)).thenReturn(connection(10L, ProductTypeEnum.ORACLE));
        when(connections.resolve(11L)).thenReturn(connection(11L, ProductTypeEnum.POSTGRESQL));
        var source = table("orders");
        var key = column("ID", "NUMBER", false);
        key.setPrecision(18);
        key.setScale(0);
        var amount = column("AMOUNT", "NUMBER", true);
        amount.setPrecision(18);
        amount.setScale(0);
        source.setColumns(List.of(key, amount));
        source.setPrimaryKeys(List.of("ID"));
        // 目标表是另外建的，字段顺序与来源相反。
        var target = table("ods_orders");
        target.setColumns(List.of(column("amount", "int8", true), column("id", "int8", false)));
        when(databases.getTableMeta(10L, "orders")).thenReturn(source);
        when(databases.getTableMeta(11L, "ods_orders")).thenReturn(target);
        var config = config();
        periodic(config);

        var plan = compiler.compile(9L, config);

        var workerPlan = JsonUtils.parseMap(plan.nodes().getFirst().parameters().get("rawScript").toString());
        assertEquals(List.of("ID", "AMOUNT"), workerPlan.get("sourceColumns"));
        assertEquals(List.of("id", "amount"), workerPlan.get("columns"));
        assertEquals(List.of("id"), workerPlan.get("upsertKeys"));
    }

    @Test
    void sourceColumnWithoutASameNamedTargetColumnIsNamedInTheRefusal() {
        useSeaTunnelWorker();
        allow("POSTGRESQL");
        usePostgresConnections();
        var source = table("orders");
        source.setColumns(List.of(column("id", "int8", false), column("amount", "int8", true)));
        var target = table("ods_orders");
        target.setColumns(List.of(column("id", "int8", false), column("total", "int8", true)));
        when(databases.getTableMeta(10L, "orders")).thenReturn(source);
        when(databases.getTableMeta(11L, "ods_orders")).thenReturn(target);

        var failure = assertThrows(ServiceException.class, () -> compiler.compile(9L, config()));

        assertTrue(failure.getMessage().contains("没有与来源同名的字段：amount"), failure.getMessage());
    }

    @Test
    void targetColumnsThatDifferOnlyInCaseAreNotGuessedBetween() {
        useSeaTunnelWorker();
        var targets = List.of("POSTGRESQL", "CLICKHOUSE");
        when(catalogs.products()).thenReturn(new FullSyncProductCatalog.Products(
                List.of("ORACLE"), targets, List.of("POSTGRESQL"), Map.of("ORACLE", targets)));
        when(connections.resolve(10L)).thenReturn(connection(10L, ProductTypeEnum.ORACLE));
        when(connections.resolve(11L)).thenReturn(connection(11L, ProductTypeEnum.POSTGRESQL));
        var source = table("orders");
        var key = column("ID", "NUMBER", false);
        key.setPrecision(18);
        key.setScale(0);
        var code = column("CODE", "NUMBER", true);
        code.setPrecision(18);
        code.setScale(0);
        source.setColumns(List.of(key, code, column("NOTE", "NUMBER", true)));
        source.setPrimaryKeys(List.of("ID"));
        // PostgreSQL 加引号后可以同时有 code 和 Code，来源的 CODE 对应哪一个无从判断。
        var target = table("ods_orders");
        target.setColumns(List.of(column("id", "int8", false), column("code", "int8", true), column("Code", "int8", true)));
        when(databases.getTableMeta(10L, "orders")).thenReturn(source);
        when(databases.getTableMeta(11L, "ods_orders")).thenReturn(target);

        var failure = assertThrows(ServiceException.class, () -> compiler.compile(9L, config()));

        assertTrue(failure.getMessage().contains("没有与来源同名的字段：CODE"), failure.getMessage());
    }

    @Test
    void everyTableThatFailsVerificationIsReportedAtOnce() {
        useSeaTunnelWorker();
        allow("POSTGRESQL");
        usePostgresConnections();
        tablePair("orders", "ods_orders");
        // items 的目标表缺少同名字段，users 的目标字段放不下来源的值。
        var items = table("items");
        items.setColumns(List.of(column("id", "int8", false), column("sku", "int8", true)));
        var odsItems = table("ods_items");
        odsItems.setColumns(List.of(column("id", "int8", false), column("code", "int8", true)));
        when(databases.getTableMeta(10L, "items")).thenReturn(items);
        when(databases.getTableMeta(11L, "ods_items")).thenReturn(odsItems);
        when(databases.getTableMeta(10L, "users")).thenReturn(table("users"));
        var narrow = table("ods_users");
        narrow.getColumns().getFirst().setFieldTypeName("int4");
        when(databases.getTableMeta(11L, "ods_users")).thenReturn(narrow);
        var config = config();
        config.setSourceSelectedTables(List.of("orders", "items", "users"));
        config.setConfigMap(Map.of("orders", target("ods_orders"), "items", target("ods_items"),
                "users", target("ods_users")));

        var failure = assertThrows(ServiceException.class, () -> compiler.compile(9L, config));

        assertTrue(failure.getMessage().contains("共 2 张表未通过核对"), failure.getMessage());
        assertEquals(2, failure.getSuppressed().length);
        assertTrue(failure.getSuppressed()[0].getMessage().contains("来源表 items："), failure.getSuppressed()[0].getMessage());
        assertTrue(failure.getSuppressed()[0].getMessage().contains("sku"));
        assertTrue(failure.getSuppressed()[1].getMessage().contains("来源表 users："), failure.getSuppressed()[1].getMessage());
    }

    @Test
    void unreadableMetadataStopsTheCheckInsteadOfBeingRepeatedForEveryTable() {
        useSeaTunnelWorker();
        allow("POSTGRESQL");
        usePostgresConnections();
        // 连接本身出了问题：逐表重试只会让用户等满每张表的超时。
        when(databases.getTableMeta(10L, "orders")).thenThrow(new ServiceException(500, "数据源连接失败"));
        var config = config();
        config.setSourceSelectedTables(List.of("orders", "items"));
        config.setConfigMap(Map.of("orders", target("ods_orders"), "items", target("ods_items")));

        var failure = assertThrows(ServiceException.class, () -> compiler.compile(9L, config));

        assertEquals("数据源连接失败", failure.getMessage());
        verify(databases, never()).getTableMeta(10L, "items");
    }

    private static DatabaseTableColumnRespVO column(String name, String type, boolean nullable) {
        var column = new DatabaseTableColumnRespVO();
        column.setFieldName(name);
        column.setFieldTypeName(type);
        column.setNullable(nullable);
        return column;
    }

    @Test
    void periodicTasksExplainAppendOnlyTargets() {
        useSeaTunnelWorker();
        var targets = List.of("POSTGRESQL", "CLICKHOUSE");
        when(catalogs.products()).thenReturn(new FullSyncProductCatalog.Products(
                List.of("POSTGRESQL"), targets, List.of("POSTGRESQL"), Map.of("POSTGRESQL", targets)));
        when(connections.resolve(10L)).thenReturn(connection(10L, ProductTypeEnum.POSTGRESQL));
        when(connections.resolve(11L)).thenReturn(connection(11L, ProductTypeEnum.CLICKHOUSE));
        var config = config();
        periodic(config);

        var failure = assertThrows(ServiceException.class, () -> compiler.compile(9L, config));

        assertTrue(failure.getMessage().contains("只支持追加写入"));
        verifyNoInteractions(databases);
    }

    @Test
    void realtimeTaskRequiresIdenticalColumnNames() {
        useSeaTunnelWorker();
        when(catalogs.seaTunnelCdcWorkerGroups()).thenReturn(List.of("default"));
        allowRealtime("POSTGRESQL");
        usePostgresConnections();
        var source = table("orders");
        source.getColumns().getFirst().setFieldName("ID");
        source.setPrimaryKeys(List.of("ID"));
        when(databases.getTableMeta(10L, "orders")).thenReturn(source);
        when(databases.getTableMeta(11L, "ods_orders")).thenReturn(table("ods_orders"));

        var failure = assertThrows(ServiceException.class, () -> compiler.compile(9L, realtime(config())));

        assertTrue(failure.getMessage().contains("字段名大小写一致"));
    }

    @Test
    void compilesMissingTableAndKeepsPublishedFingerprintWhenItAppears() {
        useSeaTunnelWorker();
        var targets = List.of("DORIS");
        when(catalogs.products()).thenReturn(new FullSyncProductCatalog.Products(
                List.of("POSTGRESQL"), targets, targets, Map.of("POSTGRESQL", targets)));
        when(connections.resolve(10L)).thenReturn(connection(10L, ProductTypeEnum.POSTGRESQL));
        when(connections.resolve(11L)).thenReturn(connection(11L, ProductTypeEnum.DORIS));
        var source = table("orders");
        when(databases.getTableMeta(10L, "orders")).thenReturn(source);
        var config = config();
        config.setAutoCreateTargetTables(true);
        var fixed = new FullSyncWizardConfigVO.AppendColumn();
        fixed.setName("origin"); fixed.setType("STRING"); fixed.setValue("北区'O");
        config.setAppendColumns(List.of(fixed));
        config.setTableProperties(Map.of("orders", Map.of("bucketColumn", "id", "bucketCount", 3, "replicaCount", 1)));
        var conflicting = new DatabaseTableRespVO();
        conflicting.setTableName("ODS_ORDERS");
        when(databases.getTableList(11L)).thenReturn(List.of(conflicting), List.of());
        assertTrue(assertThrows(ServiceException.class, () -> compiler.compile(9L, config)).getMessage().contains("大小写"));
        var initial = compiler.compile(9L, config);
        assertEquals(List.of("ods_orders"), initial.createTargets());
        var raw = JsonUtils.parseMap(initial.nodes().getFirst().parameters().get("rawScript").toString());
        var create = (Map<?, ?>) raw.get("createTable");
        assertEquals(List.of(Map.of("name", "id", "type", "BIGINT", "nullable", false)), create.get("columns"));
        assertEquals("id", create.get("bucketColumn"));
        assertEquals(3, create.get("bucketCount"));
        assertEquals(1, create.get("replicaCount"));
        assertEquals(List.of(Map.of("name", "origin", "type", "STRING", "value", "北区'O")), create.get("appendColumns"));
        assertEquals(List.of("id"), raw.get("columns"));
        config.setNativePlanFingerprint(initial.fingerprint());
        config.setNativeCreateTargets(initial.createTargets());
        var listed = new DatabaseTableRespVO();
        listed.setTableName("ods_orders");
        when(databases.getTableList(11L)).thenReturn(List.of(listed));
        var observed = table("ods_orders");
        observed.getColumns().getFirst().setFieldTypeName("BIGINT");
        var extra = new DatabaseTableColumnRespVO();
        extra.setFieldName("origin"); extra.setFieldTypeName("VARCHAR"); extra.setNullable(false);
        observed.setColumns(List.of(observed.getColumns().getFirst(), extra));
        observed.setCreateSql("CREATE TABLE `ods_orders` (`id` BIGINT NOT NULL COMMENT '', `origin` VARCHAR(255) NOT NULL "
                + "DEFAULT \"北区'O\" COMMENT '') ENGINE=OLAP DUPLICATE KEY(`id`) DISTRIBUTED BY HASH(`id`) BUCKETS 3");
        when(databases.getTableMeta(11L, "ods_orders")).thenReturn(observed);
        assertTrue(compiler.compile(9L, config).frozenAs(initial.fingerprint()));
        observed.setCreateSql(observed.getCreateSql().replace("DUPLICATE", "UNIQUE"));
        assertThrows(ServiceException.class, () -> compiler.compile(9L, config));
    }

    @Test
    void appendsToExistingStarrocksDuplicateTablesAndRefusesPrimaryTables() throws Exception {
        useSeaTunnelWorker();
        var targets = List.of("STARROCKS");
        when(catalogs.products()).thenReturn(new FullSyncProductCatalog.Products(
                List.of("POSTGRESQL"), targets, List.of(), Map.of("POSTGRESQL", targets)));
        when(connections.resolve(10L)).thenReturn(connection(10L, ProductTypeEnum.POSTGRESQL));
        when(connections.resolve(11L)).thenReturn(connection(11L, ProductTypeEnum.STARROCKS));
        when(databases.getTableMeta(10L, "orders")).thenReturn(table("orders"));
        var target = table("ods_orders");
        target.getColumns().getFirst().setFieldTypeName("BIGINT");
        when(databases.getTableMeta(11L, "ods_orders")).thenReturn(target);
        var runtime = mock(cn.iocoder.yudao.framework.dbswitch.data.runtime.DbSwitchRuntime.class);
        var connection = mock(java.sql.Connection.class);
        var query = mock(java.sql.PreparedStatement.class);
        var rows = mock(java.sql.ResultSet.class);
        ReflectionTestUtils.setField(compiler, "dbSwitch", runtime);
        when(runtime.openConnection(ProductTypeEnum.STARROCKS, null, null, null, null)).thenReturn(connection);
        when(connection.prepareStatement(contains("information_schema.tables_config"))).thenReturn(query);
        when(query.executeQuery()).thenReturn(rows);
        when(rows.next()).thenReturn(true, false, true, false);
        when(rows.getString(1)).thenReturn("PRIMARY_KEYS", "DUP_KEYS");
        assertThrows(ServiceException.class, () -> compiler.compile(9L, config()));
        var node = compiler.compile(9L, config()).nodes().getFirst();
        assertFalse(JsonUtils.parseMap(node.parameters().get("rawScript").toString()).containsKey("createTable"));
    }

    @Test
    void validatesLayoutAndFixedValuesWithoutTakingSql() {
        var source = table("orders");
        var day = new DatabaseTableColumnRespVO();
        day.setFieldName("business_day"); day.setFieldTypeName("DATE"); day.setNullable(false);
        source.setColumns(List.of(source.getColumns().getFirst(), day));
        var from = ProductTypeEnum.POSTGRESQL;
        for (var target : List.of(ProductTypeEnum.DORIS, ProductTypeEnum.STARROCKS)) {
            var plan = FullSyncCreateTable.plan(source, from, target,
                    Map.of("partitionColumn", "business_day", "bucketColumn", "id", "bucketCount", 3), List.of());
            assertEquals("business_day", plan.partitionColumn());
            assertEquals("DATE", plan.columns().getLast().type());
            assertThrows(ServiceException.class, () -> FullSyncCreateTable.plan(source, from, target,
                    Map.of("partitionColumn", "id"), List.of()));
            assertThrows(ServiceException.class, () -> FullSyncCreateTable.plan(source, from, target,
                    Map.of("bucketColumn", "id", "bucketCount", 1025), List.of()));
        }
        var ch = table("events");
        ch.getColumns().getFirst().setFieldTypeName("Date32");
        assertEquals("Date32", FullSyncCreateTable.plan(ch, ProductTypeEnum.CLICKHOUSE, ProductTypeEnum.CLICKHOUSE,
                Map.of("partitionColumn", "id"), List.of()).columns().getFirst().type());
        assertThrows(ServiceException.class, () -> FullSyncCreateTable.plan(ch, ProductTypeEnum.CLICKHOUSE,
                ProductTypeEnum.CLICKHOUSE, Map.of("replicaCount", 1), List.of()));
        var fixed = new FullSyncWizardConfigVO.AppendColumn();
        fixed.setName("ID"); fixed.setType("INTEGER"); fixed.setValue("5");
        assertThrows(ServiceException.class, () -> FullSyncCreateTable.plan(source, from, ProductTypeEnum.DORIS,
                Map.of(), List.of(fixed)));
        fixed.setName("fixed_value"); fixed.setValue("2147483648");
        assertThrows(ServiceException.class, () -> FullSyncCreateTable.plan(source, from, ProductTypeEnum.DORIS,
                Map.of(), List.of(fixed)));
        fixed.setType("BOOLEAN"); fixed.setValue("true");
        assertEquals("true", FullSyncCreateTable.plan(source, from, ProductTypeEnum.DORIS, Map.of(),
                List.of(fixed)).appendColumns().getFirst().value());
        fixed.setType("STRING"); fixed.setValue("北区 O'Brien \"A\"");
        assertTrue(assertThrows(ServiceException.class, () -> FullSyncCreateTable.plan(
                source, from, ProductTypeEnum.DORIS, Map.of(), List.of(fixed))).getMessage().contains("引号"));
        for (var product : List.of(ProductTypeEnum.STARROCKS, ProductTypeEnum.CLICKHOUSE)) {
            assertEquals(fixed.getValue(), FullSyncCreateTable.plan(table("orders"), from, product, Map.of(),
                    List.of(fixed)).appendColumns().getFirst().value());
        }
    }

    @Test
    void compilesAppendColumnMetadataAndRejectsInvalidPrecision() {
        var amount = new FullSyncWizardConfigVO.AppendColumn();
        amount.setName("fixed_amount"); amount.setType("DECIMAL"); amount.setLength(12); amount.setScale(4);
        amount.setValue("-12345678.1200"); amount.setDescription("入库金额");
        var source = table("orders");
        var settings = Map.of("targetComment", "订单");
        var plan = FullSyncCreateTable.plan(source, ProductTypeEnum.POSTGRESQL, ProductTypeEnum.DORIS, settings, List.of(amount));
        assertEquals("订单", plan.comment());
        var fixed = plan.appendColumns().getFirst();
        assertEquals(12, fixed.length()); assertEquals(4, fixed.scale()); assertEquals("入库金额", fixed.description());
        amount.setValue("-123456789.00");
        assertThrows(ServiceException.class, () -> FullSyncCreateTable.plan(source, ProductTypeEnum.POSTGRESQL, ProductTypeEnum.DORIS,
                settings, List.of(amount)));
        amount.setType("STRING"); amount.setLength(4); amount.setScale(null); amount.setValue("中文");
        assertThrows(ServiceException.class, () -> FullSyncCreateTable.plan(source, ProductTypeEnum.POSTGRESQL, ProductTypeEnum.STARROCKS,
                settings, List.of(amount)));
    }

    private void allowRealtime(String product) {
        var products = List.of(product);
        when(catalogs.products()).thenReturn(new FullSyncProductCatalog.Products(
                products, products, products, Map.of(product, products), Map.of(product, products)));
    }

    private static FullSyncWizardConfigVO realtime(FullSyncWizardConfigVO config) {
        config.setExecutionMethod("REALTIME");
        config.setTaskType(1);
        config.setExecutionStrategy("SERIAL_DISCARD");
        config.setCdcStartupMode("INITIAL");
        config.setCdcSyncDelete(false);
        return config;
    }

    private void useSeaTunnelWorker() {
        when(runtime.environmentCode("SEATUNNEL")).thenReturn(58L);
        when(catalogs.seaTunnelWorkerGroups()).thenReturn(List.of("default"));
    }

    private void allow(String product) {
        var products = List.of(product);
        when(catalogs.products()).thenReturn(new FullSyncProductCatalog.Products(
                products, products, products, Map.of(product, products)));
    }

    private static void periodic(FullSyncWizardConfigVO config) {
        config.setExecutionMethod("CRON");
        config.setTaskType(3);
        config.setCron("0 0 3 * * ?");
    }

    private void usePostgresConnections() {
        when(connections.resolve(10L)).thenReturn(connection(10L, ProductTypeEnum.POSTGRESQL));
        when(connections.resolve(11L)).thenReturn(connection(11L, ProductTypeEnum.POSTGRESQL));
    }

    private void tablePair(String source, String target) {
        when(databases.getTableMeta(10L, source)).thenReturn(table(source));
        when(databases.getTableMeta(11L, target)).thenReturn(table(target));
    }

    private static DatabaseTableMetaRespVO table(String name) {
        var column = new DatabaseTableColumnRespVO();
        column.setFieldName("id");
        column.setFieldTypeName("int8");
        column.setNullable(false);
        var meta = new DatabaseTableMetaRespVO();
        meta.setSchemaName("public");
        meta.setTableName(name);
        meta.setTableType("TABLE");
        meta.setColumns(List.of(column));
        meta.setPrimaryKeys(List.of("id"));
        return meta;
    }

    private static EtlConnectionInfo connection(long id, ProductTypeEnum product) {
        var connection = new EtlConnectionInfo();
        connection.setDatabaseId(id);
        connection.setProductType(product);
        connection.setSchema("public");
        connection.setConfigurationRevision("revision-" + id);
        return connection;
    }

    private static AccessTableMapping target(String tableName) {
        var mapping = new AccessTableMapping();
        mapping.setTargetTableName(tableName);
        return mapping;
    }

    private static FullSyncWizardConfigVO config() {
        var config = new FullSyncWizardConfigVO();
        config.setSourceDatabaseId(10L);
        config.setTargetDatabaseId(11L);
        config.setSourceType(1);
        config.setIncludeOrExclude(1);
        config.setTargetSyncExit(true);
        config.setSourceSelectedTables(List.of("orders"));
        config.setConfigMap(Map.of("orders", target("ods_orders")));
        return config;
    }
}
