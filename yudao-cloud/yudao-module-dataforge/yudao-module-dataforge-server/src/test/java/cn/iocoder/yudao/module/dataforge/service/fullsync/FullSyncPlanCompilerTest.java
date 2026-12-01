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

import java.nio.charset.StandardCharsets;
import java.util.Base64;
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
        properties.setDatabaseBindings(Map.of(10L, binding(20), 11L, binding(21)));
        compiler = new FullSyncPlanCompiler();
        ReflectionTestUtils.setField(compiler, "access", access);
        ReflectionTestUtils.setField(compiler, "connections", connections);
        ReflectionTestUtils.setField(compiler, "databases", databases);
        ReflectionTestUtils.setField(compiler, "properties", properties);
        ReflectionTestUtils.setField(compiler, "runtime", runtime);
        ReflectionTestUtils.setField(compiler, "catalogs", catalogs);
    }

    @Test
    void compilesOneOrderedNativeTaskPerExactPhysicalMappingUsingAdministratorDatasourceIds() {
        when(runtime.environmentCode("DATAX")).thenReturn(-1L);
        allowPostgres("DATAX");
        usePostgresConnections();
        tablePair("orders", "ods_orders");
        tablePair("items", "ods_items");
        var config = config();
        config.setDataxJobJson("{\"job\":{\"content\":[]}}");
        config.setDsSourceDatasourceCode(1000001L);
        config.setDsTargetDatasourceCode(1000002L);
        config.setSourceSelectedTables(List.of("orders", "items"));
        config.setConfigMap(Map.of("orders", target("ods_orders"), "items", target("ods_items")));

        var plan = compiler.compile(9L, config);

        assertEquals(2, plan.nodes().size());
        assertFalse(plan.repeatable());
        var first = plan.nodes().getFirst();
        assertEquals("DATAX", first.taskType());
        assertEquals(List.of(first.id()), plan.nodes().getLast().upstream());
        assertEquals(20, first.parameters().get("dataSource"));
        assertEquals(21, first.parameters().get("dataTarget"));
        assertEquals(0, first.parameters().get("customConfig"));
        assertNull(first.parameters().get("rawScript"));
        assertTrue(first.parameters().get("sql").toString().contains("\"orders\""));
        assertEquals("\"public\".\"ods_orders\"", first.parameters().get("targetTable"));
        verify(access).requireDatabase(10L);
        verify(access).requireDatabase(11L);
    }

    @Test
    void periodicWritesUseManagedUpsertAndRejectMissingVerifiedWorkerPlugin() {
        when(runtime.environmentCode("DATAX")).thenReturn(-1L);
        allowPostgres("DATAX");
        usePostgresConnections();
        var config = config();
        config.setExecutionMethod("CRON");
        config.setTaskType(3);
        config.setCron("0 0 3 * * ?");

        assertThrows(ServiceException.class, () -> compiler.compile(9L, config));
        verifyNoInteractions(databases);

        properties.setDataxUpsertWorkerGroups(Set.of("default"));
        tablePair("orders", "ods_orders");
        var plan = compiler.compile(9L, config);

        assertTrue(plan.repeatable());
        assertEquals("DATAX_UPSERT", plan.nodes().getFirst().taskType());
        assertEquals(List.of("id"), plan.nodes().getFirst().parameters().get("upsertKeys"));
    }

    @Test
    void rejectsUnverifiedDorisTargetBeforeReadingTableMetadata() {
        when(runtime.environmentCode("DATAX")).thenReturn(-1L);
        when(connections.resolve(10L)).thenReturn(connection(10L, ProductTypeEnum.POSTGRESQL));
        when(connections.resolve(11L)).thenReturn(connection(11L, ProductTypeEnum.DORIS));
        assertThrows(ServiceException.class, () -> compiler.compile(9L, config()));
        verifyNoInteractions(databases);
    }

    @Test
    void dataxDorisAppendUsesManagedWorkerAndRequiresADuplicateKeyTarget() {
        when(runtime.environmentCode("DATAX")).thenReturn(57L);
        when(catalogs.dataxDorisWorkerGroups()).thenReturn(List.of("default"));
        when(catalogs.products("DATAX")).thenReturn(new FullSyncProductCatalog.Products(
                List.of("POSTGRESQL"), List.of("DORIS"), List.of(), Map.of("POSTGRESQL", List.of("DORIS"))));
        properties.setDataxDorisDatabaseIds(Set.of(10L, 11L));
        properties.setDatabaseBindings(Map.of());
        when(connections.resolve(10L)).thenReturn(connection(10L, ProductTypeEnum.POSTGRESQL));
        when(connections.resolve(11L)).thenReturn(connection(11L, ProductTypeEnum.DORIS));
        when(databases.getTableMeta(10L, "orders")).thenReturn(table("orders"));
        var doris = table("ods_orders");
        doris.getColumns().getFirst().setFieldTypeName("BIGINT");
        var ddl = "CREATE TABLE `ods_orders` (`id` bigint NOT NULL) ENGINE=OLAP DUPLICATE KEY(`id`) "
                + "DISTRIBUTED BY HASH(`id`) BUCKETS 1 PROPERTIES('replication_num'='1')";
        doris.setCreateSql(ddl.replace("DUPLICATE", "UNIQUE"));
        when(databases.getTableMeta(11L, "ods_orders")).thenReturn(doris);
        assertThrows(ServiceException.class, () -> compiler.compile(9L, config()));

        doris.setCreateSql(ddl);
        var plan = compiler.compile(9L, config());
        assertNull(plan.sourceDatasourceId());
        assertNull(plan.targetDatasourceId());
        var node = plan.nodes().getFirst();
        assertEquals("SHELL", node.taskType());
        String command = node.parameters().get("rawScript").toString();
        String prefix = "exec /opt/datahub/datax/bin/run ";
        assertTrue(command.startsWith(prefix));
        var job = JsonUtils.parseMap(new String(Base64.getUrlDecoder().decode(command.substring(prefix.length())),
                StandardCharsets.UTF_8));
        assertEquals(Map.of("sourceDatabaseId", "10", "targetDatabaseId", "11", "sourceProduct", "POSTGRESQL",
                "sourceSchema", "public", "sourceTable", "orders", "targetSchema", "public", "targetTable", "ods_orders",
                "columns", List.of("id"), "batchSize", 1000), job);
    }

    @Test
    void dbSwitchCompilesStructuredPluginParametersWithManagedConnectionIds() {
        when(runtime.environmentCode("DBSWITCH")).thenReturn(57L);
        allowPostgres("DBSWITCH");
        properties.setDbSwitchPluginWorkerGroups(Set.of("default", "unmanaged"));
        properties.setDbSwitchDatabaseIds(Set.of(10L, 11L));
        properties.setDatabaseBindings(Map.of());
        usePostgresConnections();
        tablePair("orders", "ods_orders");
        var config = config();
        config.setEngine("DBSWITCH");
        config.setBatchSize(512);
        config.setNativePlanFingerprint("previously-published");

        var plan = compiler.compile(9L, config);

        assertEquals(List.of("default"), compiler.dbSwitchWorkerGroups());
        assertFalse(plan.repeatable());
        assertNull(plan.sourceDatasourceId());
        assertEquals(57L, plan.environmentCode());
        var node = plan.nodes().getFirst();
        assertEquals("DBSWITCH", node.taskType());
        assertEquals(Set.of("job", "localParams", "resourceList"), node.parameters().keySet());
        var workflow = WorkflowDefinitionParameters.build("同步", "", plan.nodes(), List.of(35L),
                new WorkflowDefinitionParameters.Execution("MEDIUM", "default", 57L, 0, 1, 0, "SERIAL_WAIT"));
        var task = JsonUtils.parseArray(workflow.getTaskDefinitionJson(), Map.class).getFirst();
        assertEquals("DBSWITCH", task.get("taskType"));
        assertEquals(Map.ofEntries(Map.entry("sourceDatabaseId", "10"), Map.entry("targetDatabaseId", "11"),
                Map.entry("sourceProduct", "POSTGRESQL"), Map.entry("targetProduct", "POSTGRESQL"),
                Map.entry("sourceSchema", "public"), Map.entry("sourceTable", "orders"),
                Map.entry("targetSchema", "public"), Map.entry("targetTable", "ods_orders"),
                Map.entry("columns", List.of("id")), Map.entry("batchSize", 512), Map.entry("upsertKeys", List.of())),
                ((Map<?, ?>) task.get("taskParams")).get("job"));

        assertTrue(plan.fingerprint().matches("[0-9a-f]{64}:DBSWITCH:1"));
        config.setNativePlanFingerprint(plan.fingerprint());
        assertEquals(plan.fingerprint(), compiler.compile(9L, config).fingerprint());
        config.setExecutionMethod("CRON");
        config.setTaskType(3);
        config.setCron("0 0 3 * * ?");
        var cron = compiler.compile(9L, config);
        assertTrue(cron.repeatable());
        assertNotEquals(plan.fingerprint(), cron.fingerprint());
        assertEquals("DBSWITCH", cron.nodes().getFirst().taskType());
        assertEquals(List.of("id"), ((Map<?, ?>) cron.nodes().getFirst().parameters().get("job")).get("upsertKeys"));
    }

    private void allowPostgres(String engine) {
        var postgres = List.of("POSTGRESQL");
        when(catalogs.products(engine)).thenReturn(new FullSyncProductCatalog.Products(
                postgres, postgres, postgres, Map.of("POSTGRESQL", postgres)));
    }

    @Test
    void dbSwitchRequiresPluginWorkerBeforeAccessingDatabase() {
        when(runtime.environmentCode("DBSWITCH")).thenReturn(57L);
        properties.setDbSwitchDatabaseIds(Set.of(10L, 11L));
        assertTrue(compiler.dbSwitchWorkerGroups().isEmpty());
        var config = config();
        config.setEngine("DBSWITCH");
        assertThrows(ServiceException.class, () -> compiler.compile(9L, config));
        verifyNoInteractions(access, connections, databases);
    }

    @Test
    void seaTunnelCompilesNativeNodeWithFixedScriptAndCredentialFreePlan() {
        when(runtime.environmentCode("SEATUNNEL")).thenReturn(58L);
        when(catalogs.seaTunnelWorkerGroups()).thenReturn(List.of("default"));
        when(catalogs.products("SEATUNNEL")).thenReturn(new FullSyncProductCatalog.Products(List.of("POSTGRESQL"),
                List.of("POSTGRESQL"), List.of(), Map.of("POSTGRESQL", List.of("POSTGRESQL"))));
        properties.setSeaTunnelDatabaseIds(Set.of(10L, 11L));
        properties.setDatabaseBindings(Map.of());
        usePostgresConnections();
        tablePair("orders", "ods_orders");
        var config = config();
        config.setEngine("SEATUNNEL");
        config.setSeatunnelConfig("不允许用户提交原生运行脚本");

        var plan = compiler.compile(9L, config);
        var node = plan.nodes().getFirst();
        assertEquals("SEATUNNEL", node.taskType());
        assertEquals("seatunnel.sh", node.parameters().get("startupScript"));
        assertEquals(true, node.parameters().get("useCustom"));
        assertNull(plan.sourceDatasourceId());
        var workerPlan = JsonUtils.parseMap(node.parameters().get("rawScript").toString());
        assertEquals(Map.ofEntries(Map.entry("sourceDatabaseId", "10"), Map.entry("targetDatabaseId", "11"),
                Map.entry("sourceProduct", "POSTGRESQL"), Map.entry("targetProduct", "POSTGRESQL"),
                Map.entry("sourceSchema", "public"), Map.entry("sourceTable", "orders"),
                Map.entry("targetSchema", "public"), Map.entry("targetTable", "ods_orders"),
                Map.entry("columns", List.of("id")), Map.entry("batchSize", 1000), Map.entry("upsertKeys", List.of())),
                workerPlan);

        config.setExecutionMethod("CRON");
        assertThrows(ServiceException.class, () -> compiler.compile(9L, config));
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

    private static IntegrationRuntimeProperties.DatabaseBinding binding(int id) {
        var binding = new IntegrationRuntimeProperties.DatabaseBinding();
        binding.setDsDatasourceId(id);
        binding.setDsType("POSTGRESQL");
        return binding;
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
