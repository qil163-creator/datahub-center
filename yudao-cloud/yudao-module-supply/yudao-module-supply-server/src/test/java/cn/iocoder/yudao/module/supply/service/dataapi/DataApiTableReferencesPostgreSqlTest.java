package cn.iocoder.yudao.module.supply.service.dataapi;

import cn.iocoder.yudao.module.supply.dal.mysql.dataapi.DataApiMapper;
import cn.iocoder.yudao.module.supply.service.app.SharingPostgresSupport;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import org.apache.ibatis.datasource.unpooled.UnpooledDataSource;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class DataApiTableReferencesPostgreSqlTest extends SharingPostgresSupport {

    @Override
    protected boolean useLegacyFixture() {
        return false;
    }

    @Test
    void onlyReturnsActiveReleaseForTheRequestedDatasourceAndTable() throws Exception {
        sql("""
                CREATE TABLE dh_supply_api(id bigint PRIMARY KEY, active_release_id bigint, status int, deleted int);
                CREATE TABLE dh_supply_api_release(id bigint PRIMARY KEY, api_id bigint, config_json jsonb, deleted int);
                INSERT INTO dh_supply_api VALUES (1,11,1,0), (2,12,0,0), (3,13,1,0), (4,14,1,0), (5,15,1,0), (6,16,1,0), (7,17,1,0);
                INSERT INTO dh_supply_api_release VALUES
                (10,1,'{"configType":"TABLE","databaseId":8,"tableName":"orders","name":"历史版本"}',0),
                (11,1,'{"configType":"TABLE","databaseId":8,"tableName":"orders","name":"当前版本"}',0),
                (12,2,'{"configType":"TABLE","databaseId":8,"tableName":"orders"}',0),
                (13,3,'{"configType":"TABLE","databaseId":9,"tableName":"orders"}',0),
                (14,4,'{"configType":"TABLE","databaseId":8,"tableName":"other"}',0),
                (15,5,'{"configType":"SQL","databaseId":8,"tableName":"orders"}',0),
                (16,6,'{"configType":"TABLE","databaseId":8,"tableName":"public.orders"}',0),
                (17,7,'{"configType":"TABLE","databaseId":8,"tableName":"archive.orders"}',0);
                """);
        var source = new UnpooledDataSource("org.postgresql.Driver", jdbcUrl + "?currentSchema=datahub-center",
                jdbcUser, jdbcPassword);
        var config = new MybatisConfiguration();
        config.setMapUnderscoreToCamelCase(true);
        config.setEnvironment(new Environment("publishedReferences", new JdbcTransactionFactory(), source));
        config.addMapper(DataApiMapper.class);
        try (var session = new MybatisSqlSessionFactoryBuilder().build(config).openSession()) {
            var hits = session.getMapper(DataApiMapper.class).selectPublishedTableReferences(8L, "public", "orders", 200);
            assertThat(hits).extracting(api -> api.getId()).containsExactly(1L, 6L);
            assertThat(hits.getFirst().getName()).isEqualTo("当前版本");
            assertThat(hits.getLast().getTableReference()).isEqualTo("public.orders");
        }
    }
}
