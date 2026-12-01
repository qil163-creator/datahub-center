package cn.iocoder.yudao.module.asset.service.dataexport;

import cn.iocoder.yudao.module.asset.dal.dataobject.dataexport.DataExportRequestDO;
import cn.iocoder.yudao.module.asset.dal.mysql.dataexport.DataExportRequestMapper;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.baomidou.mybatisplus.core.toolkit.GlobalConfigUtils;
import org.apache.ibatis.mapping.Environment;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.assertThat;

/** 在升级后的隔离 PostgreSQL 中验证撤回领取与审批抢占边界。 */
@EnabledIfSystemProperty(named = "datahub.test.postgres.url",
        matches = "jdbc:postgresql://127[.]0[.]0[.]1:[0-9]+/[A-Za-z0-9_]+_test")
@Timeout(30)
class DataExportCancellationPostgreSqlTest {

    private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 1, 10, 0);
    private JdbcTemplate control;
    private String schema;
    private DataExportRequestMapper mapper;

    @BeforeEach
    void setup() {
        String url = System.getProperty("datahub.test.postgres.url");
        String user = System.getProperty("datahub.test.postgres.user", "dataforge_test");
        schema = "asset_export_cancel_" + UUID.randomUUID().toString().replace("-", "");
        control = new JdbcTemplate(new DriverManagerDataSource(url, user, ""));
        control.execute("CREATE SCHEMA " + schema);
        var dataSource = new DriverManagerDataSource(url + "?currentSchema=" + schema + "&socketTimeout=10",
                user, "");
        var jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("CREATE TABLE dh_asset_data_export (LIKE \"datahub-center\".dh_asset_data_export INCLUDING ALL)");
        jdbc.execute("""
                INSERT INTO dh_asset_data_export
                    (id, user_id, datasource_id, schema_name, table_name, sql_text, row_limit, reason)
                SELECT id, 9, 1, 'public', 'test', 'SELECT 1', 1, 'test' FROM generate_series(1, 4) AS id
                """);

        var configuration = new MybatisConfiguration();
        configuration.setMapUnderscoreToCamelCase(true);
        configuration.setEnvironment(new Environment("asset-export-cancel-test",
                new SpringManagedTransactionFactory(), dataSource));
        GlobalConfigUtils.getGlobalConfig(configuration).getDbConfig()
                .setLogicDeleteValue("1").setLogicNotDeleteValue("0");
        configuration.addMapper(DataExportRequestMapper.class);
        var sessions = new SqlSessionTemplate(new MybatisSqlSessionFactoryBuilder().build(configuration));
        mapper = sessions.getMapper(DataExportRequestMapper.class);
    }

    @AfterEach
    void cleanup() {
        if (schema != null) {
            control.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
        }
    }

    @Test
    void claimsOnlyOnceUntilDueTimeAndDoesNotStarveOtherWithdrawals() throws Exception {
        assertThat(mapper.requestCancellation(1L, 8L, NOW)).isZero();
        assertThat(mapper.requestCancellation(1L, 9L, NOW)).isEqualTo(1);
        assertThat(mapper.requestCancellation(2L, 9L, NOW)).isEqualTo(1);
        var launch = new CountDownLatch(1);
        try (var workers = Executors.newFixedThreadPool(2)) {
            var first = workers.submit(() -> {
                launch.await();
                return mapper.claimCancellation(1L, NOW, NOW.plusMinutes(5));
            });
            var second = workers.submit(() -> {
                launch.await();
                return mapper.claimCancellation(1L, NOW, NOW.plusMinutes(5));
            });
            launch.countDown();
            assertThat(first.get() + second.get()).isEqualTo(1);
        }
        assertThat(mapper.selectDueCancellations(NOW)).extracting(DataExportRequestDO::getId).containsExactly(2L);
        assertThat(mapper.claimCancellation(1L, NOW.plusMinutes(5), NOW.plusMinutes(10))).isEqualTo(1);
    }

    @Test
    void confirmedTerminalAndRejectedStartRespectBindingAndTheWinningState() {
        assertThat(mapper.requestCancellation(1L, 9L, NOW)).isEqualTo(1);
        assertThat(mapper.bindProcess(1L, "pi-1")).isEqualTo(1);
        assertThat(mapper.bindProcess(1L, "pi-other")).isZero();
        assertThat(mapper.finishRejectedStart(1L)).isZero();
        assertThat(mapper.transitConfirmed(1L, "pi-1", "PENDING", "APPROVED",
                "已审批", NOW, NOW.plusHours(24))).isZero();
        assertThat(mapper.transitConfirmed(1L, "pi-other", "CANCEL_PENDING", "CANCELED",
                "已撤回", null, null)).isZero();
        assertThat(mapper.transitConfirmed(1L, "pi-1", "CANCEL_PENDING", "CANCELED",
                "已撤回", null, null)).isEqualTo(1);
        assertThat(mapper.selectById(1L).getCancelRetryAt()).isNull();
        assertThat(mapper.claimCancellation(1L, NOW, NOW.plusMinutes(5))).isZero();

        assertThat(mapper.requestCancellation(2L, 9L, NOW)).isEqualTo(1);
        assertThat(mapper.finishRejectedStart(2L)).isEqualTo(1);
        assertThat(mapper.finishRejectedStart(3L)).isEqualTo(1);
        assertThat(List.of(mapper.selectById(1L), mapper.selectById(2L), mapper.selectById(3L)))
                .extracting(DataExportRequestDO::getStatus).containsExactly("CANCELED", "CANCELED", "FAILED");
        assertThat(mapper.selectById(2L).getCancelRetryAt()).isNull();
        assertThat(mapper.bindProcess(2L, "too-late")).isZero();
    }
}
