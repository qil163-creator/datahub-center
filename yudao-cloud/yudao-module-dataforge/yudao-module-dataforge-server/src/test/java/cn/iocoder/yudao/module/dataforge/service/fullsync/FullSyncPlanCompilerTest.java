package cn.iocoder.yudao.module.dataforge.service.fullsync;

import cn.iocoder.yudao.framework.common.exception.ServiceException;
import cn.iocoder.yudao.framework.common.util.json.JsonUtils;
import cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum;
import cn.iocoder.yudao.framework.dolphinscheduler.model.WorkflowDefinitionParameters;
import cn.iocoder.yudao.framework.etl.core.connection.EtlConnectionInfo;
import cn.iocoder.yudao.module.dataforge.controller.admin.database.vo.DatabaseTableColumnRespVO;
import cn.iocoder.yudao.module.dataforge.controller.admin.database.vo.DatabaseTableMetaRespVO;
import cn.iocoder.yudao.module.dataforge.controller.admin.fullsync.vo.FullSyncWizardConfigVO;
import cn.iocoder.yudao.module.dataforge.service.access.config.AccessTableMapping;
import cn.iocoder.yudao.module.dataforge.service.database.DatabaseService;
import cn.iocoder.yudao.module.dataforge.service.etl.EtlConnectionResolverAdapter;
import cn.iocoder.yudao.module.dataforge.service.integration.IntegrationRuntimeProperties;
import cn.iocoder.yudao.module.dataforge.service.security.ExecutionAccessService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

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
        assertEquals(Set.of("startupScript", "useCustom", "rawScript", "localParams", "resourceList"),
                first.parameters().keySet());
        assertEquals("seatunnel.sh", first.parameters().get("startupScript"));
        assertEquals(true, first.parameters().get("useCustom"));
        assertEquals(Map.ofEntries(Map.entry("sourceDatabaseId", "10"), Map.entry("targetDatabaseId", "11"),
                Map.entry("sourceProduct", "POSTGRESQL"), Map.entry("targetProduct", "POSTGRESQL"),
                Map.entry("sourceSchema", "public"), Map.entry("sourceTable", "orders"),
                Map.entry("targetSchema", "public"), Map.entry("targetTable", "ods_orders"),
                Map.entry("columns", List.of("id")), Map.entry("batchSize", 1000), Map.entry("upsertKeys", List.of())),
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
    void rejectsRetiredEnginesBeforeAccessingDatabase() {
        when(runtime.environmentCode("SEATUNNEL")).thenReturn(58L);
        for (String engine : List.of("DATAX", "DBSWITCH")) {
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
        assertThrows(ServiceException.class, () -> compiler.compile(9L, periodic));

        // UNIQUE KEY 表按键覆盖：周期任务可以写，键须与来源主键一致。
        doris.setCreateSql(ddl.replace("DUPLICATE", "UNIQUE"));
        var plan = compiler.compile(9L, periodic);
        assertTrue(plan.repeatable());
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
