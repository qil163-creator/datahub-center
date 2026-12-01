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
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.MARIADB;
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
        assertTrue(FullSyncDataxAdapter.sourceProducts().contains(ORACLE));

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

    @Test
    void acceptsOnlyVerifiedScalarFamiliesAndSafeWidthsForDoris() {
        assertTrue(FullSyncDataxAdapter.compatibleColumn(column("INT4"), column("int"), POSTGRESQL, DORIS));
        assertTrue(FullSyncDataxAdapter.compatibleColumn(column("MEDIUMINT"), column("int"), MYSQL, DORIS));
        assertTrue(FullSyncDataxAdapter.compatibleColumn(column("BIGINT"), column("bigint"), MARIADB, DORIS));
        assertFalse(FullSyncDataxAdapter.compatibleColumn(column("INT8"), column("int"), POSTGRESQL, DORIS));
        assertFalse(FullSyncDataxAdapter.compatibleColumn(column("INT UNSIGNED"), column("bigint"), MYSQL, DORIS));
        assertFalse(FullSyncDataxAdapter.compatibleColumn(column("INT"), column("int"), SQLSERVER, DORIS));
        assertFalse(FullSyncDataxAdapter.compatibleColumn(column("DATE"), column("date"), MARIADB, DORIS));
        assertFalse(FullSyncDataxAdapter.compatibleColumn(column("FLOAT"), column("float"), MYSQL, DORIS));
    }

    @Test
    void validatesDorisExactDecimalPrecisionAndUtf8ByteLength() {
        assertTrue(FullSyncDataxAdapter.compatibleColumn(column("NUMERIC", 18, 5),
                column("decimalv3(20,7)", 20, 7), POSTGRESQL, DORIS));
        assertFalse(FullSyncDataxAdapter.compatibleColumn(column("DECIMAL", 18, 5),
                column("decimal(18,7)", 18, 7), MYSQL, DORIS));
        assertFalse(FullSyncDataxAdapter.compatibleColumn(column("DECIMAL", 18, 5),
                column("decimal(20,4)", 20, 4), MARIADB, DORIS));
        assertTrue(FullSyncDataxAdapter.compatibleColumn(columnWithLength("CHARACTER VARYING", 32),
                columnWithLength("varchar(128)", 128), POSTGRESQL, DORIS));
        assertTrue(FullSyncDataxAdapter.compatibleColumn(columnWithLength("VARCHAR", 32),
                columnWithLength("varchar(128)", 128), MARIADB, DORIS));
        assertFalse(FullSyncDataxAdapter.compatibleColumn(columnWithLength("VARCHAR", 32),
                columnWithLength("varchar(127)", 127), MYSQL, DORIS));
        assertFalse(FullSyncDataxAdapter.compatibleColumn(column("VARCHAR"),
                columnWithLength("varchar(128)", 128), POSTGRESQL, DORIS));
        assertFalse(FullSyncDataxAdapter.compatibleColumn(columnWithLength("TEXT", 32),
                columnWithLength("varchar(128)", 128), MYSQL, DORIS));
    }

    @Test
    void usesMysqlDatasourceTypeForMariaDbReadAndAppend() {
        var properties = new IntegrationRuntimeProperties();
        var binding = new IntegrationRuntimeProperties.DatabaseBinding();
        binding.setDsType("MYSQL");
        binding.setDsDatasourceId(22);
        properties.setDatabaseBindings(Map.of(9L, binding));
        assertEquals(22, FullSyncDataxAdapter.datasourceBinding(properties, 9L, MARIADB));
        assertTrue(FullSyncDataxAdapter.sourceProducts().contains(MARIADB));
        assertTrue(FullSyncDataxAdapter.targetProducts().contains(MARIADB));
        assertTrue(FullSyncDataxAdapter.supportsPair(POSTGRESQL, MARIADB, false));
        assertFalse(FullSyncDataxAdapter.supportsPair(POSTGRESQL, MARIADB, true));

        var task = FullSyncDataxAdapter.parameters(22, 23, MARIADB, POSTGRESQL,
                new EtlTableReference("source_db", "source", null), new EtlTableReference("public", "target", null),
                List.of("id"), List.of(), 500, false);
        assertEquals("MYSQL", task.get("dsType"));
        assertEquals("SELECT `id` FROM `source_db`.`source`", task.get("sql"));

        var append = FullSyncDataxAdapter.parameters(23, 22, POSTGRESQL, MARIADB,
                new EtlTableReference("public", "source", null), new EtlTableReference("target_db", "target", null),
                List.of("id"), List.of(), 500, false);
        assertEquals("MYSQL", append.get("dtType"));
        assertEquals("`target_db`.`target`", append.get("targetTable"));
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

    private static DatabaseTableColumnRespVO columnWithLength(String type, int length) {
        var column = column(type);
        column.setLength(length);
        return column;
    }
}
