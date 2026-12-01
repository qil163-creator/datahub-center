package cn.iocoder.yudao.module.governance.service.quality;

import cn.iocoder.yudao.framework.common.pojo.CommonResult;
import cn.iocoder.yudao.framework.common.util.json.JsonUtils;
import cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum;
import cn.iocoder.yudao.framework.mybatis.core.handler.DefaultDBFieldHandler;
import cn.iocoder.yudao.framework.quality.core.audit.AuditSqlRegistry;
import cn.iocoder.yudao.module.governance.dal.dataobject.quality.QualityCheckObjectDO;
import cn.iocoder.yudao.module.governance.dal.dataobject.quality.QualityRuleDO;
import cn.iocoder.yudao.module.governance.dal.dataobject.quality.QualityTaskDO;
import cn.iocoder.yudao.module.governance.dal.mysql.quality.QualityAlertMapper;
import cn.iocoder.yudao.module.governance.dal.mysql.quality.QualityAuditLogMapper;
import cn.iocoder.yudao.module.governance.dal.mysql.quality.QualityIssueDataMapper;
import cn.iocoder.yudao.module.governance.dal.mysql.quality.QualityTaskInstanceMapper;
import cn.iocoder.yudao.module.governance.service.master.MasterDatabaseResolver;
import cn.iocoder.yudao.module.governance.support.SingleTenantPostgreSqlFixture;
import cn.iocoder.yudao.module.system.api.notify.NotifyMessageSendApi;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.baomidou.mybatisplus.core.toolkit.GlobalConfigUtils;
import com.baomidou.mybatisplus.extension.incrementer.PostgreKeyGenerator;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.apache.ibatis.mapping.Environment;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** 用真实 PostgreSQL 锁与事务验证租约失效、结果回滚和提交后告警。 */
@EnabledIfSystemProperty(named = "datahub.test.postgres.url", matches = "jdbc:postgresql://127[.]0[.]0[.]1:[0-9]{1,5}/[A-Za-z0-9_]+")
@Timeout(30)
class QualityRunLeasePostgreSqlTest {

    private static final String PREFIX = "dh_governance_quality_";
    private final String schema = "quality_run_lease_" + UUID.randomUUID().toString().replace("-", "");
    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
            new LinkedBlockingQueue<>());
    private final ScheduledThreadPoolExecutor heartbeat = new ScheduledThreadPoolExecutor(1);
    private JdbcTemplate admin;
    private JdbcTemplate db;
    private DataSource source;
    private QualityTaskExecutor executor;
    private QualityRunService recovery;
    private MasterDatabaseResolver databases;
    private MasterDatabaseResolver.ConnectionInfo route;
    private NotifyMessageSendApi notify;

    @BeforeEach
    void createFixture() {
        String url = System.getProperty("datahub.test.postgres.url");
        String user = System.getProperty("datahub.test.postgres.user", "dataforge_test");
        admin = new JdbcTemplate(new DriverManagerDataSource(url, user, ""));
        admin.execute("CREATE SCHEMA " + schema);
        source = new DriverManagerDataSource(url + "?currentSchema=" + schema, user, "");
        db = new JdbcTemplate(source);
        SingleTenantPostgreSqlFixture.copyCurrentTables(db, schema,
                List.of(PREFIX + "task_instance", PREFIX + "audit_log", PREFIX + "issue_data", PREFIX + "alert"));
        db.execute("CREATE TABLE source_rows (id integer)");
        db.update("INSERT INTO source_rows (id) VALUES (NULL), (1)");

        var config = new MybatisConfiguration();
        config.setMapUnderscoreToCamelCase(true);
        config.setEnvironment(new Environment("quality-lease", new SpringManagedTransactionFactory(), source));
        var global = GlobalConfigUtils.getGlobalConfig(config);
        global.setMetaObjectHandler(new DefaultDBFieldHandler());
        global.getDbConfig().setKeyGenerators(List.of(new PostgreKeyGenerator()));
        config.addMapper(QualityTaskInstanceMapper.class);
        config.addMapper(QualityAuditLogMapper.class);
        config.addMapper(QualityIssueDataMapper.class);
        config.addMapper(QualityAlertMapper.class);
        var sessions = new SqlSessionTemplate(new MybatisSqlSessionFactoryBuilder().build(config));
        QualityTaskInstanceMapper instances = sessions.getMapper(QualityTaskInstanceMapper.class);

        executor = QualityRuntimeFixture.executor();
        ReflectionTestUtils.setField(executor, "instanceMapper", instances);
        ReflectionTestUtils.setField(executor, "transactionTemplate",
                new TransactionTemplate(new DataSourceTransactionManager(source)));
        ReflectionTestUtils.setField(executor, "auditLogMapper", sessions.getMapper(QualityAuditLogMapper.class));
        ReflectionTestUtils.setField(executor, "issueDataMapper", sessions.getMapper(QualityIssueDataMapper.class));
        ReflectionTestUtils.setField(executor, "alertMapper", sessions.getMapper(QualityAlertMapper.class));
        ReflectionTestUtils.setField(executor, "auditSqlRegistry", new AuditSqlRegistry());
        ReflectionTestUtils.setField(executor, "workers", java.util.Map.of("default", workers));
        ReflectionTestUtils.setField(executor, "gateHeartbeat", heartbeat);
        recovery = new QualityRunService();
        ReflectionTestUtils.setField(recovery, "instanceMapper", instances);
        ReflectionTestUtils.setField(recovery, "executor", executor);

        route = new MasterDatabaseResolver.ConnectionInfo();
        route.setProductType(ProductTypeEnum.POSTGRESQL);
        route.setSchema(schema);
        databases = mock(MasterDatabaseResolver.class);
        when(databases.resolve(any(), any())).thenReturn(route);
        when(databases.createDataSource(route)).thenAnswer(call -> openSource());
        ReflectionTestUtils.setField(executor, "databaseResolver", databases);
        notify = mock(NotifyMessageSendApi.class);
        ReflectionTestUtils.setField(executor, "notifyMessageSendApi", notify);
    }

    @AfterEach
    void cleanFixture() throws InterruptedException {
        workers.shutdownNow();
        heartbeat.shutdownNow();
        assertTrue(workers.awaitTermination(5, TimeUnit.SECONDS));
        assertTrue(heartbeat.awaitTermination(5, TimeUnit.SECONDS));
        if (admin != null) {
            admin.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
        }
    }

    @Test
    void recoveredRunLateResultAndNoticeAreRejected() throws Exception {
        enqueue();
        var reading = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        when(databases.createDataSource(route)).thenAnswer(call -> {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            reading.countDown();
            assertTrue(resume.await(8, TimeUnit.SECONDS));
            return openSource();
        });
        executor.dispatchGate(100L);
        try {
            assertTrue(reading.await(8, TimeUnit.SECONDS));
            assertEquals("RUNNING", status());
            db.update("UPDATE " + PREFIX + "task_instance SET lease_until = ?", LocalDateTime.now().minusMinutes(1));
            var claim = new QualityTaskExecutor.RunLease(100L, db.queryForObject(
                    "SELECT start_time FROM " + PREFIX + "task_instance", LocalDateTime.class));
            assertEquals(false, ReflectionTestUtils.<Boolean>invokeMethod(executor, "renewLease", claim));
            recovery.recover();
            assertEquals("UNKNOWN", status());
        } finally {
            resume.countDown();
        }
        awaitWorker();
        assertEquals("UNKNOWN", status());
        assertEquals(0, count("audit_log"));
        assertEquals(0, count("issue_data"));
        assertEquals(0, count("alert"));
        verifyNoInteractions(notify);
    }

    @Test
    void aLiveRunCommitsResultsAndAlertsBeforeNotifying() throws Exception {
        enqueue();
        when(notify.sendSingleMessageToAdmin(any())).thenAnswer(call -> {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            assertEquals("SUCCESS", status());
            assertEquals(1, count("alert"));
            return CommonResult.success(1L);
        });
        executor.dispatchGate(100L);
        awaitWorker();
        assertEquals("SUCCESS", status());
        assertEquals(1, count("audit_log"));
        assertEquals(1, count("issue_data"));
        assertEquals(1, count("alert"));
        verify(notify).sendSingleMessageToAdmin(any());
    }

    @Test
    void aFailedIssueInsertRollsBackTheRuleAudit() throws Exception {
        enqueue();
        db.execute("ALTER TABLE " + PREFIX + "issue_data ADD CHECK (issue_count < 0)");
        executor.dispatchGate(100L);
        awaitWorker();
        assertEquals("FAILED", status());
        assertEquals(0, count("audit_log"));
        assertEquals(0, count("issue_data"));
        assertEquals(0, count("alert"));
        verifyNoInteractions(notify);
    }

    @Test
    void aFailedAlertInsertRollsBackTheSuccessfulTerminalWriteAndSuppressesNotice() throws Exception {
        enqueue();
        db.execute("ALTER TABLE " + PREFIX + "alert ADD CHECK (issue_count < 0)");
        executor.dispatchGate(100L);
        awaitWorker();
        assertEquals("FAILED", status());
        assertEquals(1, count("audit_log"));
        assertEquals(1, count("issue_data"));
        assertEquals(0, count("alert"));
        verifyNoInteractions(notify);
    }

    private void enqueue() {
        var definition = new QualityTaskExecutor.GateDefinition();
        definition.setTask(QualityTaskDO.builder().id(1L).taskName("租约验证").retryCount(0).ownerUserId(9L).build());
        definition.setObjects(List.of(QualityCheckObjectDO.builder().id(2L).datasourceConnId(3L)
                .datasourceType("THIRD_PARTY").tableName("source_rows").build()));
        definition.setRules(List.of(QualityRuleDO.builder().id(4L).ruleName("校验空值").severity("HIGH")
                .checkLevel("FIELD").strategyKey("NOT_NULL_VALIDATION").paramSchema("{\"column\":\"id\"}")
                .collectIssueDetail(1).build()));
        db.update("INSERT INTO " + PREFIX + "task_instance (id, task_id, instance_status, definition_snapshot) "
                + "VALUES (100, 1, 'QUEUED', ?)", JsonUtils.toJsonString(definition));
    }

    private HikariDataSource openSource() {
        var config = new HikariConfig();
        config.setDataSource(source);
        config.setMaximumPoolSize(1);
        return new HikariDataSource(config);
    }

    private void awaitWorker() throws Exception {
        workers.submit(() -> { }).get(12, TimeUnit.SECONDS);
    }

    private String status() {
        return db.queryForObject("SELECT instance_status FROM " + PREFIX + "task_instance", String.class);
    }

    private int count(String table) {
        return db.queryForObject("SELECT count(*) FROM " + PREFIX + table, Integer.class);
    }
}
