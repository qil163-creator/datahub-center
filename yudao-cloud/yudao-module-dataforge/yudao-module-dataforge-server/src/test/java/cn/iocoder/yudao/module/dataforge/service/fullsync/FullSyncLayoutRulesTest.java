package cn.iocoder.yudao.module.dataforge.service.fullsync;

import cn.iocoder.yudao.framework.common.exception.ServiceException;
import cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum;
import cn.iocoder.yudao.module.dataforge.controller.admin.database.vo.DatabaseTableColumnRespVO;
import cn.iocoder.yudao.module.dataforge.controller.admin.database.vo.DatabaseTableMetaRespVO;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.*;
import static org.junit.jupiter.api.Assertions.*;

class FullSyncLayoutRulesTest {
    private static Map<String, String> range(String name, String upper) {
        return Map.of("name", name, "lessThan", upper);
    }

    private static DatabaseTableColumnRespVO column(String name, String type) {
        var col = new DatabaseTableColumnRespVO();
        col.setFieldName(name);
        col.setFieldTypeName(type);
        col.setNullable(false);
        return col;
    }

    private static FullSyncCreateTable plan(ProductTypeEnum target, Map<?, ?> rules) {
        var source = new DatabaseTableMetaRespVO();
        boolean clickhouse = target == CLICKHOUSE;
        source.setColumns(List.of(column("id", clickhouse ? "Int64" : "bigint"),
                column("created_at", clickhouse ? "Date32" : "DATE")));
        return FullSyncCreateTable.plan(source, clickhouse ? CLICKHOUSE : POSTGRESQL, target, rules, List.of());
    }

    @Test
    void compilesOrderedRangesAndDistributionKeysForBothOlapTargets() {
        var ranges = List.of(range("p2024", "2024-02-29"), range("pmax", "MAXVALUE"));
        var keys = List.of("id", "created_at");
        for (var product : List.of(DORIS, STARROCKS)) {
            var layout = plan(product, Map.of("partitionColumn", "created_at", "partitionRanges", ranges,
                    "bucketColumns", keys, "bucketCount", 3));
            assertEquals(List.of(new FullSyncCreateTable.PartitionRange("p2024", "2024-02-29"),
                    new FullSyncCreateTable.PartitionRange("pmax", "MAXVALUE")), layout.partitionRanges());
            assertEquals(keys, layout.bucketColumns());
            assertEquals(3, layout.bucketCount());
            assertNull(layout.bucketColumn());
            assertTrue(FullSyncCreateTable.hasRules(Map.of("partitionRanges", ranges)));
            assertTrue(FullSyncCreateTable.hasRules(Map.of("bucketColumns", keys)));
        }
    }

    @Test
    void rejectsAmbiguousRangesInvalidDatesAndUnknownKeys() {
        var lists = List.of(
                List.of(range("p1", "2025-02-29")),
                List.of(range("illegal name", "2025-02-28")),
                List.of(range("p1", "2025-04-01"), range("p2", "2025-03-01")),
                List.of(range("p1", "2025-04-01"), range("P1", "MAXVALUE")),
                List.of(range("p1", "MAXVALUE"), range("p2", "2025-04-01")),
                List.of(range("p1", "0000-01-01")));
        for (var ranges : lists) {
            assertThrows(ServiceException.class, () -> plan(DORIS,
                    Map.of("partitionColumn", "created_at", "partitionRanges", ranges)));
        }
        for (var keys : List.of(List.of("id", "id"), List.of("id", "unknown"), List.of("id"))) {
            assertThrows(ServiceException.class, () -> plan(STARROCKS, Map.of("bucketColumns", keys, "bucketCount", 3)));
        }
        assertThrows(ServiceException.class, () -> plan(DORIS, Map.of(
                "bucketColumn", "id", "bucketColumns", List.of("id", "created_at"), "bucketCount", 3)));
    }

    @Test
    void recognizesClickHouseCalendarFunctionsAndLegacyMonthPlan() {
        assertEquals("day", plan(CLICKHOUSE, Map.of("partitionColumn", "created_at", "partitionUnit", "day")).partitionUnit());
        assertEquals("year", plan(CLICKHOUSE, Map.of("partitionColumn", "created_at", "partitionUnit", "year")).partitionUnit());
        assertNull(plan(CLICKHOUSE, Map.of("partitionColumn", "created_at", "partitionUnit", "month")).partitionUnit());
        assertThrows(ServiceException.class, () -> plan(CLICKHOUSE, Map.of("partitionColumn", "created_at",
                "partitionRanges", List.of(range("p1", "MAXVALUE")))));
        assertThrows(ServiceException.class, () -> plan(CLICKHOUSE, Map.of("partitionUnit", "day")));
        assertThrows(ServiceException.class, () -> plan(DORIS, Map.of("partitionColumn", "created_at", "partitionUnit", "year")));
    }
}
