package cn.iocoder.yudao.module.dataforge.service.fullsync;

import cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum;
import cn.iocoder.yudao.framework.dbswitch.data.runtime.DbSwitchRuntime;
import cn.iocoder.yudao.module.dataforge.dal.dataobject.databasetype.DatabaseTypeDO;
import cn.iocoder.yudao.module.dataforge.service.databasetype.DatabaseTypeService;
import cn.iocoder.yudao.module.dataforge.service.integration.IntegrationRuntimeProperties;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class FullSyncProductCatalogTest {

    @Test
    void exposesEveryTableStructuredProductTheLauncherRegistersAndRequiresDedicatedEnvironment() {
        var types = mock(DatabaseTypeService.class);
        when(types.getDatabaseTypeList(any())).thenReturn(List.of(
                connector("POSTGRESQL", "RELATIONAL", "JDBC"),
                connector("MYSQL", "RELATIONAL", "JDBC"),
                connector("MARIADB", "RELATIONAL", "JDBC"),
                connector("DORIS", "ANALYTICAL", "JDBC"),
                connector("ORACLE", "RELATIONAL", "JDBC"),
                connector("CLICKHOUSE", "ANALYTICAL", "JDBC"),
                connector("STARROCKS", "ANALYTICAL", "JDBC"),
                connector("HIVE", "ANALYTICAL", "JDBC"),
                connector("TDENGINE", "TIME_SERIES", "JDBC"),
                connector("INFLUXDB3", "TIME_SERIES", "JDBC"),
                connector("SYBASE", "RELATIONAL", "JDBC"),
                connector("GBASE8C", "RELATIONAL", "JDBC"),
                connector("ODPS", "ANALYTICAL", "ODPS"),
                connector("MONGODB", "NOSQL_CACHE", "JDBC")));
        var catalog = new FullSyncProductCatalog();
        var properties = new IntegrationRuntimeProperties();
        ReflectionTestUtils.setField(catalog, "databaseTypes", types);
        ReflectionTestUtils.setField(catalog, "properties", properties);
        try (var runtime = DbSwitchRuntime.standalone()) {
            ReflectionTestUtils.setField(catalog, "dbSwitch", runtime);
            var products = catalog.products();
            // 公开受管启动器登记的按表存储产品；文档存储（MongoDB）和启动器未登记的产品即使启用也不能选。
            assertEquals(List.of("CLICKHOUSE", "DORIS", "HIVE", "INFLUXDB3", "MARIADB", "MYSQL", "ORACLE", "POSTGRESQL",
                    "STARROCKS", "SYBASE", "TDENGINE"), products.sourceProducts().stream().sorted().toList());
            // Hive、TDengine、InfluxDB 3、Sybase 只能读取，StarRocks 可向明细表追加。
            assertEquals(List.of("CLICKHOUSE", "DORIS", "MARIADB", "MYSQL", "ORACLE", "POSTGRESQL", "STARROCKS"),
                    products.targetProducts().stream().sorted().toList());
            assertTrue(products.supports(ProductTypeEnum.CLICKHOUSE, ProductTypeEnum.MYSQL, true));
            assertTrue(products.supports(ProductTypeEnum.CLICKHOUSE, ProductTypeEnum.CLICKHOUSE, false));
            assertTrue(products.supports(ProductTypeEnum.TDENGINE, ProductTypeEnum.MYSQL, true));
            assertTrue(products.supports(ProductTypeEnum.INFLUXDB3, ProductTypeEnum.ORACLE, false));
            assertFalse(products.supports(ProductTypeEnum.MYSQL, ProductTypeEnum.TDENGINE, false));
            assertFalse(products.supports(ProductTypeEnum.MYSQL, ProductTypeEnum.INFLUXDB3, false));
            assertTrue(products.supports(ProductTypeEnum.SYBASE, ProductTypeEnum.POSTGRESQL, false));
            assertFalse(products.supports(ProductTypeEnum.MYSQL, ProductTypeEnum.SYBASE, false));
            // ClickHouse 只能追加，不用于周期任务。
            assertEquals(List.of("DORIS", "MARIADB", "MYSQL", "ORACLE", "POSTGRESQL"),
                    products.periodicTargetProducts().stream().sorted().toList());
            assertTrue(products.supports(ProductTypeEnum.ORACLE, ProductTypeEnum.CLICKHOUSE, false));
            assertFalse(products.supports(ProductTypeEnum.ORACLE, ProductTypeEnum.CLICKHOUSE, true));
            assertTrue(products.supports(ProductTypeEnum.HIVE, ProductTypeEnum.ORACLE, true));
            assertFalse(products.supports(ProductTypeEnum.MYSQL, ProductTypeEnum.HIVE, false));
            assertTrue(products.supports(ProductTypeEnum.MYSQL, ProductTypeEnum.STARROCKS, false));
            assertFalse(products.supports(ProductTypeEnum.MYSQL, ProductTypeEnum.STARROCKS, true));
            assertEquals(List.of("CLICKHOUSE", "DORIS", "STARROCKS"), products.autoCreateTargetProducts().stream().sorted().toList());
            assertFalse(products.supports(ProductTypeEnum.MONGODB, ProductTypeEnum.MYSQL, false));
            assertEquals(Set.copyOf(products.sourceProducts()), products.targetsBySource().keySet());
            assertTrue(products.supports(ProductTypeEnum.MARIADB, ProductTypeEnum.POSTGRESQL, false));
            assertTrue(products.supports(ProductTypeEnum.POSTGRESQL, ProductTypeEnum.MYSQL, true));
            assertTrue(products.supports(ProductTypeEnum.MYSQL, ProductTypeEnum.MYSQL, true));
            assertTrue(products.supports(ProductTypeEnum.POSTGRESQL, ProductTypeEnum.DORIS, false));
            assertTrue(products.supports(ProductTypeEnum.MARIADB, ProductTypeEnum.DORIS, true));
            assertTrue(products.supports(ProductTypeEnum.DORIS, ProductTypeEnum.POSTGRESQL, false));
            assertTrue(products.supports(ProductTypeEnum.DORIS, ProductTypeEnum.DORIS, false));
            assertFalse(products.supports(ProductTypeEnum.POSTGRESQL, ProductTypeEnum.GBASE8C, false));
            assertFalse(products.supports(null, ProductTypeEnum.POSTGRESQL, false));

            // 实时同步只公开官方 CDC 来源连接器覆盖、且自动按主键写入已适配的方向。
            assertEquals(Set.of("MYSQL", "POSTGRESQL"), products.realtimeTargetsBySource().keySet());
            assertEquals(List.of("MYSQL", "POSTGRESQL"),
                    products.realtimeTargetsBySource().get("MYSQL").stream().sorted().toList());
            assertTrue(products.supportsRealtime(ProductTypeEnum.MYSQL, ProductTypeEnum.POSTGRESQL));
            assertTrue(products.supportsRealtime(ProductTypeEnum.POSTGRESQL, ProductTypeEnum.MYSQL));
            assertTrue(products.supportsRealtime(ProductTypeEnum.POSTGRESQL, ProductTypeEnum.POSTGRESQL));
            assertFalse(products.supportsRealtime(ProductTypeEnum.MARIADB, ProductTypeEnum.MYSQL));
            assertFalse(products.supportsRealtime(ProductTypeEnum.MYSQL, ProductTypeEnum.MARIADB));
            assertFalse(products.supportsRealtime(ProductTypeEnum.MYSQL, ProductTypeEnum.DORIS));
            assertFalse(products.supportsRealtime(null, ProductTypeEnum.MYSQL));

            properties.setDsProjectCode(123L);
            properties.setTenantCode("datahub");
            properties.setSeaTunnelWorkerGroups(Set.of("default"));
            properties.setSeaTunnelDatabaseIds(Set.of(10L, 11L));
            assertEquals(List.of(), catalog.seaTunnelWorkerGroups());
            properties.setEngineEnvironmentCodes(Map.of("SEATUNNEL", 99L));
            assertEquals(List.of("default"), catalog.seaTunnelWorkerGroups());

            // 实时同步的 Worker 分组须单独登记，且必须同时是 SeaTunnel 受管分组。
            assertEquals(List.of(), catalog.seaTunnelCdcWorkerGroups());
            properties.setSeaTunnelCdcWorkerGroups(Set.of("default", "unmanaged"));
            assertEquals(List.of("default"), catalog.seaTunnelCdcWorkerGroups());
        }
    }

    private static DatabaseTypeDO connector(String code, String category, String protocol) {
        var type = new DatabaseTypeDO();
        type.setTypeCode(code);
        type.setCategoryCode(category);
        type.setProtocolType(protocol);
        return type;
    }
}
