package cn.iocoder.yudao.module.dataforge.service.fill;

import cn.iocoder.yudao.framework.common.exception.ServiceException;
import cn.iocoder.yudao.framework.dbswitch.common.config.BatchLimits;
import cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum;
import cn.iocoder.yudao.framework.dbswitch.data.runtime.DbSwitchRuntime;
import cn.iocoder.yudao.framework.dbswitch.product.doris.DorisJdbcSupport;
import cn.iocoder.yudao.framework.dbswitch.product.doris.DorisNativeSchema;
import cn.iocoder.yudao.framework.dbswitch.spi.WriteMode;
import cn.iocoder.yudao.module.dataforge.service.access.AccessDatabaseResolver;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.sql.Connection;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;

class FillDorisMergeTest {

    @Test
    void duplicateModelReplaysBoundBusinessKeysAndRejectsInvalidBatchesBeforeDeleting() throws Exception {
        var merge = new FillMergeServiceImpl();
        var runtime = mock(DbSwitchRuntime.class, RETURNS_DEEP_STUBS);
        ReflectionTestUtils.setField(merge, "dbSwitchRuntime", runtime);
        var info = new AccessDatabaseResolver.ConnectionInfo();
        info.setProductType(ProductTypeEnum.DORIS);
        info.setSchema("ods");
        var pool = mock(HikariDataSource.class);
        var connection = mock(Connection.class);
        when(pool.getConnection()).thenReturn(connection);
        var writer = runtime.writer(pool, ProductTypeEnum.DORIS, WriteMode.INSERT);
        var dialect = runtime.products().metadata(ProductTypeEnum.DORIS);
        var shape = mock(DorisNativeSchema.Table.class);
        when(shape.model()).thenReturn("DUPLICATE");
        List<String> fields = List.of("name", "source_org_id", "period_key", "source_submission_id");
        List<String> keys = fields.subList(0, 3);
        List<Object[]> valid = List.<Object[]>of(new Object[]{"O'Brien", 8L, "2026-12", 31L});
        List<Object[]> duplicates = List.of(valid.getFirst(), valid.getFirst());
        try (var nativeTarget = mockStatic(DorisJdbcSupport.class)) {
            nativeTarget.when(() -> DorisJdbcSupport.inspect(connection, "ods", "reports", 0))
                    .thenReturn(new DorisJdbcSupport.Evidence(shape, "generation", "shape"));
            nativeTarget.when(() -> DorisJdbcSupport.convert(valid, fields, shape, BatchLimits.defaults()))
                    .thenReturn(valid);
            nativeTarget.when(() -> DorisJdbcSupport.convert(duplicates, fields, shape, BatchLimits.defaults()))
                    .thenReturn(duplicates);
            when(writer.write(fields, valid)).thenReturn(1L);
            assertThrows(ServiceException.class, () -> ReflectionTestUtils.invokeMethod(merge, "upsertDoris",
                    pool, info, "reports", fields, duplicates, keys));
            verify(dialect, never()).executeSql(any(), anyString(), anyList());
            Number written = ReflectionTestUtils.invokeMethod(merge, "upsertDoris", pool, info, "reports", fields, valid, keys);
            assertEquals(1, written.intValue());
            verify(dialect).executeSql(connection,
                    "DELETE FROM `ods`.`reports` WHERE `name` = ? AND `source_org_id` = ? AND `period_key` = ?",
                    List.of("O'Brien", 8L, "2026-12"));
            verify(writer).write(fields, valid);
        }
    }
}
