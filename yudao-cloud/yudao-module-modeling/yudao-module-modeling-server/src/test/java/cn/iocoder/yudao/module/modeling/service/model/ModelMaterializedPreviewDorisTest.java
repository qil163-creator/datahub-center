package cn.iocoder.yudao.module.modeling.service.model;

import cn.iocoder.yudao.framework.common.exception.ServiceException;
import cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum;
import cn.iocoder.yudao.framework.dbswitch.data.runtime.DbSwitchRuntime;
import cn.iocoder.yudao.module.modeling.controller.admin.model.vo.ModelFieldItem;
import cn.iocoder.yudao.module.modeling.controller.admin.model.vo.materialized.ModelMaterializedPreviewReqVO;
import cn.iocoder.yudao.module.modeling.controller.admin.model.vo.materialized.ModelMaterializedPublishReqVO;
import cn.iocoder.yudao.module.modeling.dal.dataobject.model.LogicModelDO;
import cn.iocoder.yudao.module.modeling.dal.dataobject.model.ModelDeploymentAttemptDO;
import cn.iocoder.yudao.module.modeling.dal.dataobject.model.ModelMaterializedDO;
import cn.iocoder.yudao.module.modeling.dal.mysql.model.LogicModelMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.DisabledIfSystemProperty;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;

import static cn.iocoder.yudao.module.modeling.enums.ErrorCodeConstants.MODEL_MATERIALIZED_MODE_INVALID;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 通过真实 Doris 检查预检的只读性与重建保护，仅在随机创建的测试库内执行 DDL。 */
@ExtendWith(MockitoExtension.class)
@EnabledIfSystemProperty(named = "datahub.test.doris.url", matches = "jdbc:mysql://127[.]0[.]0[.]1:[0-9]+/.*")
@Timeout(120)
class ModelMaterializedPreviewDorisTest {

    private final String suffix = UUID.randomUUID().toString().replace("-", "");
    private final String schema = "model_preview_it_" + suffix;
    private final String tableName = "orders_" + suffix;
    private final ModelFieldItem id = new ModelFieldItem().setFieldName("id").setDataType("bigint")
            .setNullableFlag(false).setPkFlag(true);
    @Mock private LogicModelMapper logicModelMapper;
    @Mock private LogicModelColumnService columnService;
    @Mock private ModelTypeConfigValidator typeConfigValidator;
    @Mock private ModelHierarchyResolver hierarchyResolver;
    @Mock private ModelTableNameResolver tableNameResolver;
    @Mock private ModelingDatabaseResolver databaseResolver;
    @Mock private ModelMaterializedImpactService impactService;
    @Mock private ModelDeploymentAttemptStore attemptStore;
    @InjectMocks private ModelMaterializedServiceImpl service;
    private Connection connection;
    private DbSwitchRuntime runtime;
    private boolean created;

    @BeforeEach void connect() throws Exception {
        String url = System.getProperty("datahub.test.doris.url");
        String user = System.getenv().getOrDefault("DATAHUB_TEST_DORIS_USER", "root");
        String password = System.getenv().getOrDefault("DATAHUB_TEST_DORIS_PASSWORD", "");
        runtime = DbSwitchRuntime.standalone();
        var executor = new ModelDdlExecutor();
        ReflectionTestUtils.setField(executor, "dbSwitchRuntime", runtime);
        ReflectionTestUtils.setField(service, "ddlExecutor", executor);
        when(logicModelMapper.selectById(1L)).thenReturn(LogicModelDO.builder()
                .id(1L).revision(1L).enabled(1).status("PUBLISHED").name("订单").code("orders")
                .tableType("DETAIL").modelStyle("RELATIONAL").layerId(1L).build());
        when(tableNameResolver.buildFullTableName(any(), eq("orders"))).thenReturn(tableName);
        when(columnService.listByModelId(1L)).thenReturn(List.of(id));
        var info = new ModelingDatabaseResolver.ConnectionInfo().setProductType(ProductTypeEnum.DORIS)
                .setJdbcUrl(url).setUsername(user).setPassword(password).setSchema(schema)
                .setDatabaseId(7L).setConfigurationRevision("r1");
        when(databaseResolver.resolve(7L)).thenReturn(info);
        if (!Boolean.getBoolean("datahub.test.doris.offline")) {
            connection = DriverManager.getConnection(url, user, password);
            sql("CREATE DATABASE `" + schema + "`");
            created = true;
        } else {
            info.setSchema(System.getProperty("datahub.test.doris.schema", "ods"));
        }
    }

    @AfterEach void cleanup() throws Exception {
        try {
            if (created) sql("DROP DATABASE `" + schema + "`");
        } finally {
            if (connection != null) connection.close();
            if (runtime != null) runtime.close();
        }
    }

    @Test
    @DisabledIfSystemProperty(named = "datahub.test.doris.offline", matches = "true")
    void readableWarehousePreviewsCreateAndAlterAndBlocksExistingTableRebuild() throws Exception {
        var request = new ModelMaterializedPreviewReqVO().setModelId(1L).setDatasourceId(7L).setPublishMode("INCREMENT");
        var fresh = service.preview(request);
        assertFalse(fresh.isTableExists());
        assertNotNull(fresh.getPlanToken());
        assertEquals(1, fresh.getDiff().getSummary().getAdded());
        assertEquals(1, fresh.getDdlStatements().size());
        assertFalse(hasTable());
        verifyNoInteractions(attemptStore);

        sql(fresh.getDdlStatements().getFirst());
        sql("INSERT INTO `" + schema + "`.`" + tableName + "` VALUES (17)");
        var region = new ModelFieldItem().setFieldName("region").setDataType("int").setNullableFlag(true);
        when(columnService.listByModelId(1L)).thenReturn(List.of(id, region));
        var increment = service.preview(request);
        assertTrue(increment.isTableExists());
        assertTrue(increment.isHasData());
        assertNotNull(increment.getPlanToken());
        assertEquals(1, increment.getDiff().getSummary().getAdded());
        assertTrue(increment.getDdlStatements().stream().anyMatch(ddl -> ddl.contains("ADD COLUMN")));
        try (var statement = connection.createStatement();
             var rows = statement.executeQuery("SELECT * FROM `" + schema + "`.`" + tableName + "`")) {
            assertEquals(1, rows.getMetaData().getColumnCount());
            assertTrue(rows.next());
            assertEquals(17, rows.getInt(1));
        }
        var rebuild = service.preview(request.setPublishMode("REBUILD"));
        assertNotNull(rebuild.getBlockedReason());
        assertNull(rebuild.getPlanToken());
        assertTrue(rebuild.getDdlStatements().isEmpty());
        var rejected = assertThrows(ServiceException.class, () -> service.publish(new ModelMaterializedPublishReqVO()
                .setModelId(1L).setDatasourceId(7L).setPublishMode("REBUILD").setPlanToken(increment.getPlanToken())));
        assertEquals(MODEL_MATERIALIZED_MODE_INVALID.getCode(), rejected.getCode());
        verifyNoInteractions(attemptStore);

        when(attemptStore.reserve(any(), any())).thenAnswer(call -> {
            ModelMaterializedDO record = call.getArgument(0);
            record.setId(21L);
            return call.<ModelDeploymentAttemptDO>getArgument(1);
        });
        var confirmed = new ModelMaterializedPublishReqVO().setModelId(1L).setDatasourceId(7L)
                .setPublishMode("INCREMENT").setPlanToken(increment.getPlanToken());
        assertEquals(21L, service.publish(confirmed));
        var finished = ArgumentCaptor.forClass(ModelDeploymentAttemptDO.class);
        verify(attemptStore).finish(finished.capture(), eq("SUCCESS"), anyString());
        assertEquals(String.join(";\n", increment.getDdlStatements()), finished.getValue().getDdlSql());
        try (var statement = connection.createStatement();
             var rows = statement.executeQuery("SELECT id, region FROM `" + schema + "`.`" + tableName + "`")) {
            assertTrue(rows.next());
            assertEquals(17, rows.getInt("id"));
            assertNull(rows.getObject("region"));
            assertFalse(rows.next());
        }
        assertTrue(service.preview(request.setPublishMode("INCREMENT")).getDdlStatements().isEmpty());
    }

    @Test
    @EnabledIfSystemProperty(named = "datahub.test.doris.offline", matches = "true")
    void unavailableWarehouseDoesNotInventAnEmptyTargetOrAllowPublication() {
        var preview = new ModelMaterializedPreviewReqVO().setModelId(1L).setDatasourceId(7L).setPublishMode("INCREMENT");
        assertInstanceOf(SQLException.class,
                assertThrows(IllegalStateException.class, () -> service.preview(preview)).getCause());
        var publish = new ModelMaterializedPublishReqVO().setModelId(1L).setDatasourceId(7L).setPublishMode("INCREMENT");
        assertInstanceOf(SQLException.class,
                assertThrows(IllegalStateException.class, () -> service.publish(publish)).getCause());
        verifyNoInteractions(attemptStore);
    }

    private boolean hasTable() throws Exception {
        try (var statement = connection.createStatement(); var rows = statement.executeQuery("SHOW TABLES FROM `" + schema + "`")) {
            return rows.next();
        }
    }

    private void sql(String sql) throws Exception {
        try (var statement = connection.createStatement()) {
            statement.setQueryTimeout(30);
            statement.execute(sql);
        }
    }
}
