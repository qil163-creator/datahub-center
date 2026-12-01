package cn.iocoder.yudao.module.governance.service.security;

import cn.iocoder.yudao.module.governance.controller.admin.security.vo.SafetyMaskPreviewReqVO;
import cn.iocoder.yudao.module.governance.dal.dataobject.metadata.MetaColumnDO;
import cn.iocoder.yudao.module.governance.dal.mysql.metadata.MetaColumnMapper;
import cn.iocoder.yudao.module.governance.enums.security.SafetyMaskSceneEnum;
import cn.iocoder.yudao.module.governance.service.metadata.MetaTableKeyResolver;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SafetyMaskScenePreviewTest {

    @Test
    void disabledSceneShowsOriginalSampleAndNoMaskReason() {
        var service = new SafetyMaskSceneService();
        var tables = mock(MetaTableKeyResolver.class);
        var fields = mock(MetaColumnMapper.class);
        var masking = mock(SafetyDynamicMaskService.class);
        ReflectionTestUtils.setField(service, "tableKeyResolver", tables);
        ReflectionTestUtils.setField(service, "columnMapper", fields);
        ReflectionTestUtils.setField(service, "dynamicMaskService", masking);
        when(tables.getTable(1L)).thenReturn(new MetaTableKeyResolver.TableMatch(1L, 2L, 3L, "public",
                "test", "sample", null));
        var field = new MetaColumnDO();
        field.setColumnName("phone");
        when(fields.selectListByTableId(1L)).thenReturn(List.of(field));
        when(masking.enabled(SafetyMaskSceneEnum.DATA_QUERY)).thenReturn(false);
        var input = new SafetyMaskPreviewReqVO();
        input.setSceneCode("DATA_QUERY");
        input.setMetaTableId(1L);
        input.setSampleValue("QA1201");

        var preview = service.preview(input);

        assertThat(preview.getSceneEnabled()).isFalse();
        assertThat(preview.getColumns()).singleElement().satisfies(column -> {
            assertThat(column.getMasked()).isFalse();
            assertThat(column.getReason()).isNull();
            assertThat(column.getSampleResult()).isEqualTo("QA1201");
        });
    }
}
