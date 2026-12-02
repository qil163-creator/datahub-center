package cn.iocoder.yudao.module.asset.service.dataasset;

import cn.iocoder.yudao.module.asset.dal.dataobject.dataasset.AssetCatalogLinkOperationDO;
import cn.iocoder.yudao.module.asset.dal.mysql.dataasset.AssetCatalogLinkOperationMapper;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import org.apache.ibatis.mapping.Environment;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.assertj.core.api.Assertions.assertThat;

@Testcontainers(disabledWithoutDocker = true)
class AssetCatalogLinkClaimPostgreSqlTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @Test
    void queuedAndScheduledDeliveryShareClaimAndRespectRetryTime() {
        var dataSource = new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                POSTGRES.getPassword());
        var jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("""
                CREATE TABLE dh_asset_catalog_link_operation (
                    id bigint PRIMARY KEY, status varchar(16) NOT NULL, outcome varchar(20) NOT NULL,
                    attempts integer NOT NULL, claim_token varchar(64), lease_until timestamp,
                    next_retry_time timestamp, update_time timestamp, last_error varchar(500),
                    deleted smallint NOT NULL DEFAULT 0
                )
                """);
        jdbc.execute("""
                INSERT INTO dh_asset_catalog_link_operation (id, status, outcome, attempts)
                VALUES (12, 'PENDING', 'UNCONFIRMED', 0)
                """);
        var configuration = new MybatisConfiguration();
        configuration.setMapUnderscoreToCamelCase(true);
        configuration.setEnvironment(new Environment("catalog-link-test",
                new SpringManagedTransactionFactory(), dataSource));
        configuration.addMapper(AssetCatalogLinkOperationMapper.class);
        var mapper = new SqlSessionTemplate(new MybatisSqlSessionFactoryBuilder().build(configuration))
                .getMapper(AssetCatalogLinkOperationMapper.class);

        assertThat(mapper.due()).containsExactly(12L);
        assertThat(mapper.claim(12, "immediate")).extracting(AssetCatalogLinkOperationDO::getAttempts)
                .isEqualTo(1);
        assertThat(mapper.claim(12, "scheduled")).isNull();
        assertThat(mapper.complete(12, "immediate", "UNKNOWN", "UNKNOWN", "结果未知")).isEqualTo(1);
        assertThat(mapper.due()).isEmpty();
        assertThat(mapper.claim(12, "scheduled")).isNull();

        jdbc.update("""
                UPDATE dh_asset_catalog_link_operation
                SET next_retry_time=(clock_timestamp() AT TIME ZONE 'Asia/Shanghai')-INTERVAL '1 second'
                WHERE id=12
                """);
        assertThat(mapper.due()).containsExactly(12L);
        assertThat(mapper.claim(12, "scheduled")).extracting(AssetCatalogLinkOperationDO::getAttempts)
                .isEqualTo(2);
        assertThat(mapper.complete(12, "immediate", "SUCCESS", "APPLIED", null)).isZero();
        assertThat(mapper.complete(12, "scheduled", "SUCCESS", "APPLIED", null)).isEqualTo(1);
        assertThat(mapper.due()).isEmpty();
    }
}
