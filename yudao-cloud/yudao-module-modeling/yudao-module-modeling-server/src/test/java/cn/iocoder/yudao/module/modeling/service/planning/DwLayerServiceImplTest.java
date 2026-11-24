package cn.iocoder.yudao.module.modeling.service.planning;

import cn.iocoder.yudao.framework.common.biz.system.dict.dto.DictDataRespDTO;
import cn.iocoder.yudao.framework.common.exception.ServiceException;
import cn.iocoder.yudao.framework.common.pojo.CommonResult;
import cn.iocoder.yudao.module.modeling.controller.admin.planning.vo.dwlayer.DwLayerSaveReqVO;
import cn.iocoder.yudao.module.modeling.dal.dataobject.planning.DwLayerDO;
import cn.iocoder.yudao.module.modeling.dal.mysql.model.LogicModelMapper;
import cn.iocoder.yudao.module.modeling.dal.mysql.planning.DwLayerMapper;
import cn.iocoder.yudao.module.modeling.service.model.ModelPlanningReferenceGuard;
import cn.iocoder.yudao.module.modeling.service.model.ModelTableNameResolver;
import cn.iocoder.yudao.module.system.api.dict.DictDataApi;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static cn.iocoder.yudao.module.modeling.enums.ErrorCodeConstants.DW_LAYER_CATEGORY_INVALID;
import static cn.iocoder.yudao.module.modeling.enums.ErrorCodeConstants.DW_LAYER_LAYER_NAME_DUPLICATE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** 分层分类改为字典后的校验：分类取启用字典项，名称全局唯一，未改分类时可沿用已停用字典项。 */
@ExtendWith(MockitoExtension.class)
class DwLayerServiceImplTest {

    @Mock private DwLayerMapper dwLayerMapper;
    @Mock private ModelPlanningReferenceGuard references;
    @Mock private LogicModelMapper logicModelMapper;
    @Mock private ModelTableNameResolver tableNameResolver;
    @Mock private DictDataApi dictDataApi;
    @InjectMocks private DwLayerServiceImpl service;

    @Test
    void createStoresEnabledDictionaryCategory() {
        dictionary(dict("COMMON", 0));
        doAnswer(invocation -> {
            invocation.<DwLayerDO>getArgument(0).setId(7L);
            return 1;
        }).when(dwLayerMapper).insert(any(DwLayerDO.class));

        assertThat(service.createDwLayer(request("COMMON"))).isEqualTo(7L);

        var saved = ArgumentCaptor.forClass(DwLayerDO.class);
        verify(dwLayerMapper).insert(saved.capture());
        assertThat(saved.getValue().getCategory()).isEqualTo("COMMON");
    }

    @Test
    void createRejectsUnknownOrDisabledCategory() {
        dictionary(dict("COMMON", 0), dict("RETIRED", 1));

        assertThatThrownBy(() -> service.createDwLayer(request("MISSING")))
                .isInstanceOf(ServiceException.class).extracting("code").isEqualTo(DW_LAYER_CATEGORY_INVALID.getCode());
        assertThatThrownBy(() -> service.createDwLayer(request("RETIRED")))
                .isInstanceOf(ServiceException.class).extracting("code").isEqualTo(DW_LAYER_CATEGORY_INVALID.getCode());
        verify(dwLayerMapper, never()).insert(any(DwLayerDO.class));
    }

    @Test
    void layerNameIsUniqueAcrossCategories() {
        dictionary(dict("COMMON", 0));
        when(dwLayerMapper.selectByLayerName("明细层")).thenReturn(DwLayerDO.builder().id(3L).category("SOURCE").build());

        assertThatThrownBy(() -> service.createDwLayer(request("COMMON")))
                .isInstanceOf(ServiceException.class).extracting("code").isEqualTo(DW_LAYER_LAYER_NAME_DUPLICATE.getCode());
    }

    @Test
    void updateKeepsDisabledCategoryWhenUnchangedButValidatesNewOne() {
        var existing = DwLayerDO.builder().id(5L).layerName("明细层").layerCode("DWD").category("RETIRED")
                .tablePrefix("dwd_").defaultTableType("DETAIL").status((short) 0).sortOrder(1).isBuiltin((short) 0).build();
        when(dwLayerMapper.selectById(5L)).thenReturn(existing);
        var unchanged = new DwLayerSaveReqVO();
        unchanged.setId(5L);
        unchanged.setDescription("仅修改说明");

        service.updateDwLayer(unchanged);

        verifyNoInteractions(dictDataApi);
        verify(dwLayerMapper).updateById(any(DwLayerDO.class));

        dictionary(dict("RETIRED", 1));
        var moved = new DwLayerSaveReqVO();
        moved.setId(5L);
        moved.setCategory("APPLICATION");
        assertThatThrownBy(() -> service.updateDwLayer(moved))
                .isInstanceOf(ServiceException.class).extracting("code").isEqualTo(DW_LAYER_CATEGORY_INVALID.getCode());
    }

    private void dictionary(DictDataRespDTO... rows) {
        when(dictDataApi.getDictDataList("modeling_dw_layer_category")).thenReturn(CommonResult.success(List.of(rows)));
    }

    private static DictDataRespDTO dict(String value, int status) {
        var row = new DictDataRespDTO();
        row.setValue(value);
        row.setLabel(value);
        row.setStatus(status);
        return row;
    }

    private static DwLayerSaveReqVO request(String category) {
        var request = new DwLayerSaveReqVO();
        request.setLayerName("明细层");
        request.setLayerCode("DWD");
        request.setCategory(category);
        request.setTablePrefix("dwd_");
        request.setDefaultTableType("DETAIL");
        request.setSortOrder(1);
        request.setIsBuiltin((short) 0);
        request.setStatus((short) 0);
        return request;
    }
}
