package cn.iocoder.yudao.module.governance.service.identify;

import cn.iocoder.yudao.framework.common.exception.ServiceException;
import cn.iocoder.yudao.framework.test.core.ut.BaseMockitoUnitTest;
import cn.iocoder.yudao.module.governance.dal.dataobject.identify.SafetyFieldTagDO;
import cn.iocoder.yudao.module.governance.dal.dataobject.metadata.MetaColumnDO;
import cn.iocoder.yudao.module.governance.dal.dataobject.metadata.MetaTableDO;
import cn.iocoder.yudao.module.governance.dal.mysql.identify.SafetyFieldTagMapper;
import cn.iocoder.yudao.module.governance.dal.mysql.metadata.MetaColumnMapper;
import cn.iocoder.yudao.module.governance.dal.mysql.metadata.MetaTableMapper;
import cn.iocoder.yudao.module.governance.service.metadata.MetaTableKeyResolver;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.*;

class SafetyTagRecoveryTest extends BaseMockitoUnitTest {

    @InjectMocks private SafetyIdentifyServiceImpl service;
    @Mock private SafetyFieldTagMapper tags;
    @Mock private MetaTableMapper tables;
    @Mock private MetaColumnMapper columns;
    @Mock private SafetyTagMetadata metadata;

    @Test
    void confirmationCanRetryAfterMetadataCollection() {
        var tag = SafetyFieldTagDO.builder().id(1L).databaseId(7L).schemaName("A").tableName("people")
                .columnName("phone").levelId(3L).tagStatus("PENDING").build();
        when(tags.lockById(1L)).thenReturn(tag);
        when(metadata.tableId(7L, "A", "people")).thenReturn(null);
        service.confirmTags(List.of(1L));
        verifyNoInteractions(columns, tables);
        tag.setTagStatus("CONFIRMED");
        when(metadata.tableId(7L, "A", "people")).thenReturn(2L);
        when(tables.selectByIdForUpdate(2L)).thenReturn(new MetaTableDO());
        when(columns.selectByTableIdAndName(2L, "phone")).thenReturn(MetaColumnDO.builder().id(5L).build());
        when(columns.update(isNull(), any())).thenReturn(1);
        var config = new MapperBuilderAssistant(new MybatisConfiguration(), "");
        TableInfoHelper.initTableInfo(config, MetaColumnDO.class);
        TableInfoHelper.initTableInfo(config, MetaTableDO.class);
        service.confirmTags(List.of(1L));
        var writes = ArgumentCaptor.forClass(SafetyFieldTagDO.class);
        verify(tags, times(2)).updateById(writes.capture());
        assertThat(writes.getAllValues().getFirst().getMetadataWrittenAt()).isNull();
        assertThat(writes.getAllValues().getLast().getMetadataWrittenAt()).isNotNull();
    }

    @Test
    void mixedBatchRefusesBeforeAnyStatusChange() {
        when(tags.lockById(1L)).thenReturn(SafetyFieldTagDO.builder().id(1L).tagStatus("PENDING").build());
        when(tags.lockById(2L)).thenReturn(SafetyFieldTagDO.builder().id(2L).tagStatus("CONFIRMED").build());
        assertThrows(ServiceException.class, () -> service.rejectTags(List.of(1L, 2L)));
        verify(tags, never()).updateById(any(SafetyFieldTagDO.class));
    }

    @Test
    void differentCaseNamespaceCannotBeWritten() {
        var resolver = mock(MetaTableKeyResolver.class);
        var exact = new SafetyTagMetadata();
        org.springframework.test.util.ReflectionTestUtils.setField(exact, "resolver", resolver);
        var key = new MetaTableKeyResolver.TableKey(7L, "A", "sample");
        when(resolver.resolve(List.of(key))).thenReturn(Map.of(key, new MetaTableKeyResolver.TableMatch(
                3L, 4L, 7L, "a", "db", "sample", null)));
        assertNull(exact.tableId(7L, "A", "sample"));
    }
}
