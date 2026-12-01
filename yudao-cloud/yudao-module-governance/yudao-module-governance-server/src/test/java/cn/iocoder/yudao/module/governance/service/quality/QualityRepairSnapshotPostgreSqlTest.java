package cn.iocoder.yudao.module.governance.service.quality;

import cn.iocoder.yudao.framework.common.util.json.JsonUtils;
import cn.iocoder.yudao.module.governance.dal.dataobject.quality.QualityRepairOrderDO;
import cn.iocoder.yudao.module.governance.dal.mysql.quality.QualityRepairOrderMapper;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.assertj.core.api.Assertions.assertThat;

@Testcontainers(disabledWithoutDocker = true)
class QualityRepairSnapshotPostgreSqlTest {

    @Container
    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    @ParameterizedTest
    @ValueSource(strings = {"text", "jsonb"})
    void approvalUpdatePersistsSnapshotOnBothColumnTypes(String columnType) throws Exception {
        var source = new DriverManagerDataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
        var config = new MybatisConfiguration();
        config.setEnvironment(new Environment("repair-snapshot", new JdbcTransactionFactory(), source));
        config.addMapper(QualityRepairOrderMapper.class);
        var sessions = new MybatisSqlSessionFactoryBuilder().build(config);
        try (var session = sessions.openSession(); var sql = session.getConnection().createStatement()) {
            sql.execute("CREATE TEMP TABLE dh_governance_quality_repair_order (id bigint PRIMARY KEY, approved_snapshot "
                    + columnType + ", approve_status text, execution_token text, lease_until timestamp,"
                    + "update_time timestamp, updater text, deleted smallint DEFAULT 0)");
            sql.execute("INSERT INTO dh_governance_quality_repair_order (id) VALUES (2)");
            var order = new QualityRepairOrderDO();
            order.setId(2L);
            order.setApproveStatus(QualityRepairOrderDO.APPROVE_PASSED);
            order.setApprovedSnapshot("{\"schemaVersion\":2,\"objectId\":30}");
            assertThat(session.getMapper(QualityRepairOrderMapper.class).updateById(order)).isEqualTo(1);

            try (var result = sql.executeQuery("SELECT approve_status, approved_snapshot FROM dh_governance_quality_repair_order WHERE id = 2")) {
                assertThat(result.next()).isTrue();
                assertThat(result.getString(1)).isEqualTo(QualityRepairOrderDO.APPROVE_PASSED);
                assertThat(JsonUtils.parseMap(result.getString(2))).isEqualTo(JsonUtils.parseMap(order.getApprovedSnapshot()));
            }
        }
    }
}
