package cn.iocoder.yudao.module.dataforge.service.fullsync;

import cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum;
import cn.iocoder.yudao.framework.dbswitch.data.runtime.DbSwitchRuntime;
import cn.iocoder.yudao.module.dataforge.dal.dataobject.databasetype.DatabaseTypeDO;
import cn.iocoder.yudao.module.dataforge.service.databasetype.DatabaseTypeService;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class FullSyncProductCatalogTest {

    @Test
    void derivesRealDirectionsFromEnabledConnectorCatalogAndRuntimeFactories() {
        var types = mock(DatabaseTypeService.class);
        when(types.getDatabaseTypeList(any())).thenReturn(List.of(
                connector("POSTGRESQL", "RELATIONAL", "JDBC"),
                connector("MYSQL", "RELATIONAL", "JDBC"),
                connector("DORIS", "ANALYTICAL", "JDBC"),
                connector("GBASE8C", "RELATIONAL", "JDBC"),
                connector("ODPS", "ANALYTICAL", "ODPS"),
                connector("MONGODB", "NOSQL_CACHE", "JDBC")));
        var catalog = new FullSyncProductCatalog();
        ReflectionTestUtils.setField(catalog, "databaseTypes", types);
        try (var runtime = DbSwitchRuntime.standalone()) {
            ReflectionTestUtils.setField(catalog, "dbSwitch", runtime);
            var dbSwitch = catalog.products("DBSWITCH");
            assertTrue(dbSwitch.supports(ProductTypeEnum.MYSQL, ProductTypeEnum.MYSQL, false));
            assertTrue(dbSwitch.supports(ProductTypeEnum.POSTGRESQL, ProductTypeEnum.DORIS, false));
            assertFalse(dbSwitch.sourceProducts().contains("GBASE8C"));
            assertFalse(dbSwitch.targetProducts().contains("ODPS"));
            assertFalse(dbSwitch.sourceProducts().contains("MONGODB"));

            var datax = catalog.products("DATAX");
            assertTrue(datax.supports(ProductTypeEnum.MYSQL, ProductTypeEnum.POSTGRESQL, true));
            assertTrue(datax.supports(ProductTypeEnum.POSTGRESQL, ProductTypeEnum.MYSQL, false));
            assertFalse(datax.supports(ProductTypeEnum.POSTGRESQL, ProductTypeEnum.DORIS, false));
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
