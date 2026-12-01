package cn.iocoder.yudao.module.dataforge.service.fullsync;

import cn.iocoder.yudao.framework.common.exception.ServiceException;
import cn.iocoder.yudao.framework.etl.core.connection.EtlTableReference;
import cn.iocoder.yudao.module.dataforge.controller.admin.database.vo.DatabaseTableColumnRespVO;
import cn.iocoder.yudao.module.dataforge.service.integration.IntegrationRuntimeProperties;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.CLICKHOUSE;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.DORIS;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.MYSQL;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.ORACLE;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.POSTGRESQL;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.SQLSERVER;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FullSyncDataxAdapterTest {

    @Test
    void compilesStockCrossDatabaseTaskWithDatasourceIdsAndExactDialects() {
        var task = FullSyncDataxAdapter.parameters(22, 23, SQLSERVER, MYSQL,
                new EtlTableReference("dbo", "source", null), new EtlTableReference("test", "target", null),
                List.of("order"), List.of(), 500, false);

        assertEquals("SQLSERVER", task.get("dsType"));
        assertEquals("MYSQL", task.get("dtType"));
        assertEquals(22, task.get("dataSource"));
        assertEquals(23, task.get("dataTarget"));
        assertEquals("SELECT [order] AS \"order\" FROM [dbo].[source]", task.get("sql"));
        assertEquals("`test`.`target`", task.get("targetTable"));
        assertEquals(500, task.get("batchSize"));
        assertEquals(0, task.get("customConfig"));
        assertFalse(task.containsKey("json"));
    }

    @Test
    void periodicTaskUsesPostgresqlUpsertAndRetainsNativeReaderType() {
        var task = FullSyncDataxAdapter.parameters(22, 23, ORACLE, POSTGRESQL,
                new EtlTableReference("APP", "SOURCE", null), new EtlTableReference("public", "target", null),
                List.of("ID"), List.of("ID"), 1000, true);

        assertEquals("SELECT \"ID\" FROM \"APP\".\"SOURCE\"", task.get("sql"));
        assertEquals("ORACLE", task.get("dsType"));
        assertEquals("POSTGRESQL_UPSERT_V1", task.get("writeContract"));
        assertEquals(List.of("ID"), task.get("upsertKeys"));
        assertFalse(FullSyncDataxAdapter.supportsPair(POSTGRESQL, MYSQL, true));
        assertFalse(FullSyncDataxAdapter.supportsPair(DORIS, POSTGRESQL, false));
    }

    @Test
    void rejectsMismatchedBindingAndIdentifiersRewrittenByDs() {
        var properties = new IntegrationRuntimeProperties();
        var binding = new IntegrationRuntimeProperties.DatabaseBinding();
        binding.setDsType("ORACLE");
        binding.setDsDatasourceId(22);
        properties.setDatabaseBindings(Map.of(9L, binding));
        assertEquals(22, FullSyncDataxAdapter.datasourceBinding(properties, 9L, ORACLE));
        assertThrows(ServiceException.class, () -> FullSyncDataxAdapter.datasourceBinding(properties, 9L, MYSQL));
        assertTrue(FullSyncDataxAdapter.products().contains(ORACLE));

        var table = new EtlTableReference("public", "table", null);
        assertThrows(ServiceException.class, () -> FullSyncDataxAdapter.parameters(
                22, 23, POSTGRESQL, POSTGRESQL, table, table, List.of("has`quote"), List.of(), 500, false));
    }

    @Test
    void compilesClickHouseAsAnAppendTargetWithoutFallback() {
        var task = FullSyncDataxAdapter.parameters(22, 23, MYSQL, CLICKHOUSE,
                new EtlTableReference("source_db", "source", null), new EtlTableReference("target_db", "target", null),
                List.of("id"), List.of(), 500, false);

        assertEquals("CLICKHOUSE", task.get("dtType"));
        assertEquals("`target_db`.`target`", task.get("targetTable"));
        assertEquals(0, task.get("customConfig"));
        assertFalse(FullSyncDataxAdapter.supportsPair(MYSQL, CLICKHOUSE, true));
    }

    @Test
    void checksSignedWidthsAndScalarSemanticsAcrossProducts() {
        assertTrue(FullSyncDataxAdapter.compatibleColumn(column("INT"), column("Nullable(Int32)"), MYSQL, CLICKHOUSE));
        assertFalse(FullSyncDataxAdapter.compatibleColumn(column("INT8"), column("Int8"), POSTGRESQL, CLICKHOUSE));
        assertFalse(FullSyncDataxAdapter.compatibleColumn(column("INT UNSIGNED"), column("INT"), MYSQL, MYSQL));
        assertFalse(FullSyncDataxAdapter.compatibleColumn(column("DATE"), column("DATE"), ORACLE, POSTGRESQL));
        assertTrue(FullSyncDataxAdapter.compatibleColumn(column("BIT"), column("bool"), SQLSERVER, POSTGRESQL));
        assertTrue(FullSyncDataxAdapter.compatibleColumn(column("NUMBER", 16, 4),
                column("NUMERIC", 19, 5), ORACLE, POSTGRESQL));
        assertFalse(FullSyncDataxAdapter.compatibleColumn(column("NUMBER", 16, 4),
                column("NUMERIC", 16, 5), ORACLE, POSTGRESQL));
    }

    private static DatabaseTableColumnRespVO column(String type) {
        var column = new DatabaseTableColumnRespVO();
        column.setFieldTypeName(type);
        column.setNullable(false);
        return column;
    }

    private static DatabaseTableColumnRespVO column(String type, int precision, int scale) {
        var column = column(type);
        column.setPrecision(precision);
        column.setScale(scale);
        return column;
    }
}
