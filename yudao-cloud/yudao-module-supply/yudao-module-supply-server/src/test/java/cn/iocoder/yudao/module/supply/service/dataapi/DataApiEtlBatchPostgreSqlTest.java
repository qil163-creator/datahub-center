package cn.iocoder.yudao.module.supply.service.dataapi;

import cn.iocoder.yudao.framework.common.exception.ServiceException;
import cn.iocoder.yudao.framework.common.pojo.CommonResult;
import cn.iocoder.yudao.framework.common.util.object.BeanUtils;
import cn.iocoder.yudao.module.supply.controller.admin.dataapi.vo.DataApiSaveReqVO;
import cn.iocoder.yudao.framework.dbswitch.data.runtime.DbSwitchRuntime;
import cn.iocoder.yudao.framework.security.core.service.SecurityFrameworkService;
import cn.iocoder.yudao.module.dataforge.api.etl.EtlTargetBatchApi;
import cn.iocoder.yudao.module.dataforge.api.etl.dto.EtlTargetBatchDescribeRespDTO;
import cn.iocoder.yudao.module.supply.dal.mysql.apicategory.ApiCategoryMapper;
import cn.iocoder.yudao.module.supply.dal.mysql.appapi.AppApiMapper;
import cn.iocoder.yudao.module.supply.dal.mysql.dataapi.*;
import cn.iocoder.yudao.module.supply.framework.config.SupplyDataApiProperties;
import com.baomidou.mybatisplus.core.*;
import org.apache.ibatis.mapping.Environment;
import org.junit.jupiter.api.*;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.context.annotation.*;
import org.springframework.jdbc.datasource.*;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.nio.file.*;
import java.sql.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static cn.iocoder.yudao.module.supply.enums.ErrorCodeConstants.DATA_API_NOT_EXISTS;
import static cn.iocoder.yudao.module.supply.enums.ErrorCodeConstants.DATA_API_PATH_DUPLICATE;
import static cn.iocoder.yudao.module.supply.enums.ErrorCodeConstants.DATA_API_PUBLISH_CONFLICT;
import static cn.iocoder.yudao.module.supply.enums.ErrorCodeConstants.DATA_API_RELEASED_CANNOT_MODIFY;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class DataApiEtlBatchPostgreSqlTest extends cn.iocoder.yudao.module.supply.service.app.SharingPostgresSupport {
    @Override protected boolean useLegacyFixture() { return false; }
    @Configuration(proxyBeanMethods=false) @EnableTransactionManagement static class Transactions { }
    AnnotationConfigApplicationContext app;
    Connection connection;
    EtlTargetBatchApi remote;
    DataApiService service;
    String migration;

    @BeforeEach void setup() throws Exception {
        connection = DriverManager.getConnection(jdbcUrl,jdbcUser,jdbcPassword);
        sql("DROP SCHEMA IF EXISTS \"datahub-center\" CASCADE; CREATE SCHEMA \"datahub-center\"; SET search_path TO \"datahub-center\"");
        sql("""
            CREATE TABLE dh_supply_api(
             id bigint PRIMARY KEY,category_id bigint,name text,version text,path text,method text,result_format text,
             description text,ip_whitelist text,ip_rule_type text,limit_enabled int,limit_seconds int,limit_count int,status int,api_type text,
             auth_type text,cache_enabled int,cache_seconds int,breaker_enabled int,breaker_error_count int,breaker_window_seconds int,
             breaker_open_seconds int,alarm_enabled int,config_type text,database_id bigint,table_name text,sql_text text,forward_url text,
             forward_method text,request_params jsonb,response_fields jsonb,remark text,provider_dept_id bigint,resource_ref text,
             owner_user_id bigint,active_release_id bigint,draft_revision int,draft_json jsonb,contract_hash text,row_version int,
             max_concurrency int,timeout_seconds int,indicator_config_json text,
             creator text,updater text,create_time timestamp default now(),update_time timestamp default now(),deleted smallint default 0);
            CREATE UNIQUE INDEX uk_dh_supply_api_path_version ON dh_supply_api (path, version) WHERE deleted=0;
            CREATE SEQUENCE dh_supply_api_release_seq;
            CREATE TABLE dh_supply_api_release(id bigint PRIMARY KEY,api_id bigint,revision int,api_version text,
             config_json jsonb,config_hash text,contract_hash text,test_evidence_hash text,publisher text,publish_time timestamp,
             creator text,updater text,create_time timestamp default now(),update_time timestamp default now(),deleted smallint default 0,
             UNIQUE(api_id,revision));
            """);
        Path root = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        while(root!=null && !Files.isDirectory(root.resolve("sql/postgresql/migrations"))) root=root.getParent();
        migration = migrationSql("0095_supply_etl-batch-consumption.sql");
        sql(migration); sql(migration);
        sql("INSERT INTO dh_supply_api(id,name,version,path,method,result_format,status,api_type,auth_type,config_type,etl_batch_id,row_version,owner_user_id,provider_dept_id) VALUES(1,'batch','v1','/batch','GET','LIST',0,'QUERY','APPKEY','ETL_BATCH',10,0,99,1)");
        var ds = new DriverManagerDataSource(jdbcUrl+(jdbcUrl.contains("?")?"&":"?")+"currentSchema=datahub-center",jdbcUser,jdbcPassword);
        var config = new MybatisConfiguration(); config.setMapUnderscoreToCamelCase(true);
        config.setLocalCacheScope(org.apache.ibatis.session.LocalCacheScope.STATEMENT);
        config.setEnvironment(new Environment("etl-publish",new SpringManagedTransactionFactory(),ds));
        config.addMapper(DataApiMapper.class); config.addMapper(DataApiReleaseMapper.class);
        var sessions = new SqlSessionTemplate(new MybatisSqlSessionFactoryBuilder().build(config));
        app = new AnnotationConfigApplicationContext(); app.register(Transactions.class);
        app.getBeanFactory().addBeanPostProcessor(new org.springframework.beans.factory.config.InstantiationAwareBeanPostProcessor() {
            @Override public boolean postProcessAfterInstantiation(Object bean, String name) {
                // Mockito 替身没有真实依赖；保留被测 Service 的真实 @Resource 与事务代理。
                return !mockingDetails(bean).isMock();
            }
        });
        app.registerBean(PlatformTransactionManager.class,()->new DataSourceTransactionManager(ds));
        app.registerBean(DataApiMapper.class,()->sessions.getMapper(DataApiMapper.class));
        app.registerBean(DataApiReleaseMapper.class,()->sessions.getMapper(DataApiReleaseMapper.class));
        app.registerBean(ApiCategoryMapper.class,()->mock(ApiCategoryMapper.class));
        app.registerBean(AppApiMapper.class,()->mock(AppApiMapper.class));
        app.registerBean(SupplyDatabaseResolver.class,()->mock(SupplyDatabaseResolver.class));
        app.registerBean(DbSwitchRuntime.class,()->mock(DbSwitchRuntime.class));
        app.registerBean(DataApiExecutor.class,()->mock(DataApiExecutor.class));
        app.registerBean(SecurityFrameworkService.class,()->mock(SecurityFrameworkService.class));
        app.registerBean(SupplyDataApiProperties.class);
        remote=mock(EtlTargetBatchApi.class); app.registerBean(EtlTargetBatchApi.class,()->remote);
        app.registerBean(DataApiEtlBatchService.class); app.registerBean(DataApiServiceImpl.class); app.refresh();
        service=app.getBean(DataApiService.class); }
    @AfterEach void cleanup() throws Exception { if(app!=null)app.close(); if(connection!=null)connection.close();  }

    @Test void preflightHasNoTransactionOrRowLockAndPublicationPersistsFrozenBatch() throws Exception {
        when(remote.describe(any())).thenAnswer(call->{
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            try(var independent=DriverManager.getConnection(jdbcUrl,jdbcUser,jdbcPassword);var s=independent.createStatement()) {
                independent.setAutoCommit(false); s.execute("SELECT id FROM \"datahub-center\".dh_supply_api WHERE id=1 FOR UPDATE NOWAIT"); independent.rollback();
            }
            return CommonResult.success(description());
        });
        Long release=service.publishDataApi(1L,0, 0); assertNotNull(release);
        assertEquals("a".repeat(64),scalarText("SELECT etl_batch_hash FROM dh_supply_api WHERE id=1"));
        assertEquals("10",scalarText("SELECT config_json->>'etlBatchId' FROM dh_supply_api_release"));
        assertEquals("dwd",scalarText("SELECT config_json->>'etlSchemaName' FROM dh_supply_api_release"));
        assertEquals("1",scalarText("SELECT row_version FROM dh_supply_api WHERE id=1"));
        assertEquals("3",scalarText("SELECT count(*) FROM pg_attribute WHERE attrelid='dh_supply_api'::regclass AND attname IN('etl_batch_id','etl_batch_hash','etl_schema_name') AND col_description(attrelid,attnum) IS NOT NULL"));
    }

    @Test void batchChangedDuringPreflightCannotBePublishedUnderOldEvidence() throws Exception {
        when(remote.describe(any())).thenAnswer(call->{ sql("UPDATE dh_supply_api SET etl_batch_id=11 WHERE id=1"); return CommonResult.success(description()); });
        assertThrows(RuntimeException.class,()->service.publishDataApi(1L,0, 0));
        assertEquals("0",scalarText("SELECT count(*) FROM dh_supply_api_release"));
        assertEquals("0",scalarText("SELECT status FROM dh_supply_api WHERE id=1"));
    }

    @Test void unavailableBatchCannotBeActivatedOrRolledBackAndOldReleaseRemainsImmutable() throws Exception {
        when(remote.describe(any())).thenReturn(CommonResult.success(description()));
        var release=service.publishDataApi(1L,0, 0);
        var before=scalarText("SELECT config_json::text FROM dh_supply_api_release");
        service.updateDataApiStatus(1L,0,1, 0);
        var unavailable=description(); unavailable.setAvailable(false);
        when(remote.describe(any())).thenReturn(CommonResult.success(unavailable));
        assertThrows(RuntimeException.class,()->service.updateDataApiStatus(1L,1,2, 0));
        assertThrows(RuntimeException.class,()->service.rollbackDataApi(1L,release,2, 0));
        assertEquals(before,scalarText("SELECT config_json::text FROM dh_supply_api_release"));
        assertEquals("0",scalarText("SELECT status FROM dh_supply_api WHERE id=1"));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void concurrentWhitelistOrDraftEditSurvivesAndRejectsStalePublication(boolean whitelist) throws Exception {
        when(remote.describe(any())).thenAnswer(call -> {
            if (whitelist) sql("UPDATE dh_supply_api SET ip_whitelist='127.0.0.1' WHERE id=1");
            else sql("UPDATE dh_supply_api SET draft_revision=1, draft_json=jsonb_build_object('name','new draft') WHERE id=1");
            return CommonResult.success(description());
        });
        assertThrows(RuntimeException.class, () -> service.publishDataApi(1L, 0, 0));
        assertEquals("0", scalarText("SELECT count(*) FROM dh_supply_api_release"));
        assertEquals("0", scalarText("SELECT status FROM dh_supply_api WHERE id=1"));
        if (whitelist) assertEquals("127.0.0.1", scalarText("SELECT ip_whitelist FROM dh_supply_api WHERE id=1"));
        else assertEquals("new draft", scalarText("SELECT draft_json->>'name' FROM dh_supply_api WHERE id=1"));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void publishAndDeleteSerializeOnTheSameApi(boolean publishFirst) throws Exception {
        sql("UPDATE dh_supply_api SET config_type='TABLE', database_id=3, table_name='orders' WHERE id=1");
        var transaction = new TransactionTemplate(app.getBean(PlatformTransactionManager.class));
        var firstWrote = new CountDownLatch(1);
        var allowCommit = new CountDownLatch(1);
        try (var workers = Executors.newFixedThreadPool(2)) {
            var first = workers.submit(() -> transaction.executeWithoutResult(status -> {
                applyLifecycleOperation(publishFirst);
                firstWrote.countDown();
                try {
                    assertTrue(allowCommit.await(12, TimeUnit.SECONDS));
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError("等待提交时被中断", ex);
                }
            }));
            Future<ServiceException> second;
            try {
                assertTrue(firstWrote.await(8, TimeUnit.SECONDS), "先执行的操作应持锁并完成写入");
                second = workers.submit(() -> assertThrows(ServiceException.class,
                        () -> applyLifecycleOperation(!publishFirst)));
                awaitLifecycleLock(second);
            } finally {
                allowCommit.countDown();
            }
            first.get(8, TimeUnit.SECONDS);
            var conflict = second.get(8, TimeUnit.SECONDS);
            assertEquals(publishFirst ? DATA_API_RELEASED_CANNOT_MODIFY.getCode() : DATA_API_NOT_EXISTS.getCode(),
                    conflict.getCode());
        }
        assertEquals(publishFirst ? "1:0" : "0:1",
                scalarText("SELECT status || ':' || deleted FROM dh_supply_api WHERE id=1"));
        assertEquals(publishFirst ? "1" : "0", scalarText("SELECT count(*) FROM dh_supply_api_release"));
        assertEquals(publishFirst ? "1" : "0", scalarText("""
                SELECT count(*) FROM dh_supply_api a
                JOIN dh_supply_api_release r ON r.id=a.active_release_id AND r.api_id=a.id
                WHERE a.id=1 AND a.deleted=0
                """));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void onlyOneEditorCanSaveTheSameDraftRevision(boolean published) throws Exception {
        sql("UPDATE dh_supply_api SET config_type='TABLE', database_id=3, table_name='orders' WHERE id=1");
        Long releaseId = published ? service.publishDataApi(1L, 0, 0) : null;
        var original = service.getDataApi(1L);
        var first = BeanUtils.toBean(original, DataApiSaveReqVO.class);
        var second = BeanUtils.toBean(original, DataApiSaveReqVO.class);
        first.setName("编辑者一");
        second.setName("编辑者二");
        var start = new CountDownLatch(1);
        try (var workers = Executors.newFixedThreadPool(2)) {
            var one = workers.submit(() -> saveAfter(start, first));
            var two = workers.submit(() -> saveAfter(start, second));
            start.countDown();
            boolean firstWon = one.get(8, TimeUnit.SECONDS);
            assertNotEquals(firstWon, two.get(8, TimeUnit.SECONDS));
            var saved = service.getDataApi(1L);
            assertEquals(firstWon ? first.getName() : second.getName(), saved.getName());
            assertEquals(1, saved.getDraftRevision());
            assertEquals(original.getRowVersion(), saved.getRowVersion());
            assertEquals(releaseId, saved.getActiveReleaseId());
        }
        if (published) {
            assertEquals("batch", service.getDataApiDocument(1L).getName());
            assertEquals(DATA_API_PUBLISH_CONFLICT.getCode(), assertThrows(ServiceException.class,
                    () -> service.rollbackDataApi(1L, releaseId, original.getRowVersion(), 0)).getCode());
        }
        assertEquals(DATA_API_PUBLISH_CONFLICT.getCode(), assertThrows(ServiceException.class,
                () -> service.publishDataApi(1L, original.getRowVersion(), 0)).getCode());
        assertEquals(DATA_API_PUBLISH_CONFLICT.getCode(), assertThrows(ServiceException.class,
                () -> service.updateDataApiStatus(1L, 1, original.getRowVersion(), null)).getCode());
        assertEquals(1, service.getDataApi(1L).getDraftRevision());
        assertEquals(releaseId, service.getDataApi(1L).getActiveReleaseId());
    }

    @Test
    void duplicateRouteDuringPublishOrRollbackKeepsActiveReleaseAndDraft() throws Exception {
        sql("UPDATE dh_supply_api SET config_type='TABLE', database_id=3, table_name='orders' WHERE id=1");
        Long first = service.publishDataApi(1L, 0, 0);
        var edit = BeanUtils.toBean(service.getDataApi(1L), DataApiSaveReqVO.class);
        edit.setPath("/second");
        service.updateDataApi(edit);
        Long active = service.publishDataApi(1L, 1, 1);
        sql("INSERT INTO dh_supply_api (id, path, version) VALUES (2, '/batch', 'v1')");
        edit = BeanUtils.toBean(service.getDataApi(1L), DataApiSaveReqVO.class);
        edit.setPath("/batch");
        service.updateDataApi(edit);

        assertEquals(DATA_API_PATH_DUPLICATE.getCode(), assertThrows(ServiceException.class,
                () -> service.publishDataApi(1L, 2, 2)).getCode());
        assertEquals(DATA_API_PATH_DUPLICATE.getCode(), assertThrows(ServiceException.class,
                () -> service.rollbackDataApi(1L, first, 2, 2)).getCode());
        var preserved = service.getDataApi(1L);
        assertEquals(active, preserved.getActiveReleaseId());
        assertEquals(2, preserved.getDraftRevision());
        assertEquals(2, preserved.getRowVersion());
        assertEquals("/batch", preserved.getPath());
        assertEquals("/second", service.getDataApiDocument(1L).getPath());
        assertEquals("2", scalarText("SELECT count(*) FROM dh_supply_api_release WHERE api_id=1"));
    }

    private boolean saveAfter(CountDownLatch start, DataApiSaveReqVO request) throws InterruptedException {
        assertTrue(start.await(8, TimeUnit.SECONDS));
        try {
            service.updateDataApi(request);
            return true;
        } catch (ServiceException ex) {
            assertEquals(DATA_API_PUBLISH_CONFLICT.getCode(), ex.getCode());
            return false;
        }
    }

    private void applyLifecycleOperation(boolean publish) {
        if (publish) {
            service.publishDataApi(1L, 0, 0);
        } else {
            service.deleteDataApi(1L);
        }
    }

    private void awaitLifecycleLock(Future<?> operation) throws Exception {
        String waiting = " FROM pg_stat_activity WHERE datname=current_database()"
                + " AND cardinality(pg_blocking_pids(pid))>0";
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        while (scalar("SELECT count(*)" + waiting) == 0) {
            assertFalse(operation.isDone(), "后执行的操作应等待同一 API 的行锁");
            assertTrue(System.nanoTime() < deadline, "未发现后执行的操作等待 API 行锁");
            Thread.sleep(10);
        }
        assertEquals(1, scalar("SELECT count(*)" + waiting + " AND query ILIKE '%dh_supply_api%FOR UPDATE%'"),
                "后执行的操作应先锁定并重新读取 API");
    }

    private EtlTargetBatchDescribeRespDTO description(){var d=new EtlTargetBatchDescribeRespDTO();d.setBatchId(10L);d.setAvailable(true);d.setPayloadHash("a".repeat(64));d.setDatabaseId(3L);d.setSchemaName("dwd");d.setTableName("orders");return d;}
    protected void sql(String sql)throws SQLException{try(var s=connection.createStatement()){s.execute(sql);}}
    private String scalarText(String sql)throws SQLException{try(var s=connection.createStatement();var r=s.executeQuery(sql)){assertTrue(r.next());return r.getString(1);}}
}
