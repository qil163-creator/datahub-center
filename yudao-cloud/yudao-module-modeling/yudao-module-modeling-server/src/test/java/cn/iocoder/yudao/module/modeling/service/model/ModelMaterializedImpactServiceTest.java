package cn.iocoder.yudao.module.modeling.service.model;

import cn.iocoder.yudao.framework.common.pojo.CommonResult;
import cn.iocoder.yudao.framework.security.core.service.SecurityFrameworkService;
import cn.iocoder.yudao.module.governance.api.lineage.LineageReadApi;
import cn.iocoder.yudao.module.governance.api.lineage.dto.TableLineageReferencesRespDTO;
import cn.iocoder.yudao.module.modeling.controller.admin.model.vo.materialized.ModelMaterializedImpactRespVO.Item;
import cn.iocoder.yudao.module.supply.api.dataapi.SupplyDataApiApi;
import cn.iocoder.yudao.module.supply.api.dataapi.dto.SupplyApiCandidateRespDTO;
import cn.iocoder.yudao.module.supply.api.dataapi.dto.SupplyTableReferencesRespDTO;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class ModelMaterializedImpactServiceTest {

    private final LineageReadApi lineage = mock(LineageReadApi.class);
    private final SupplyDataApiApi supply = mock(SupplyDataApiApi.class);
    private final SecurityFrameworkService security = mock(SecurityFrameworkService.class);
    private final ModelMaterializedImpactService service = new ModelMaterializedImpactService(lineage, supply, security);

    @Test
    void unauthorizedCategoriesRevealNoDetails() {
        var impact = service.inspect(1L, "ods", "target");
        assertThat(impact.getWarnings()).hasSize(2).allMatch(warning -> warning.contains("权限"));
        assertThat(impact.isLineageAvailable()).isFalse();
        assertThat(impact.isApisAvailable()).isFalse();
        verifyNoInteractions(lineage, supply);
    }

    @Test
    void collectsDirectReferencesAndMarksTruncation() {
        when(security.hasPermission(anyString())).thenReturn(true);
        var graph = new TableLineageReferencesRespDTO();
        graph.setLocated(true);
        graph.setTruncated(true);
        graph.setTables(List.of(new TableLineageReferencesRespDTO.Table(20L, 2L, "dwd", "daily")));
        graph.setTasks(List.of(new TableLineageReferencesRespDTO.Task(32L, "DATA_ACCESS", "装载任务")));
        when(lineage.getTableReferences(1L, "ods", "target")).thenReturn(CommonResult.success(graph));
        var api = new SupplyApiCandidateRespDTO();
        api.setId(42L);
        api.setName("订单查询");
        api.setPath("/orders");
        var published = new SupplyTableReferencesRespDTO();
        published.setApis(List.of(api));
        when(supply.getPublishedTableReferences(1L, "ods", "target")).thenReturn(CommonResult.success(published));

        var impact = service.inspect(1L, "ods", "target");
        assertThat(impact.isLineageAvailable()).isTrue();
        assertThat(impact.isApisAvailable()).isTrue();
        assertThat(impact.getTables()).containsExactly(new Item(20L, "dwd.daily", "数据源 #2"));
        assertThat(impact.getTasks()).containsExactly(new Item(32L, "装载任务", "数据同步"));
        assertThat(impact.getApis()).containsExactly(new Item(42L, "订单查询", "/orders"));
        assertThat(impact.getWarnings()).anyMatch(it -> it.contains("返回上限"));
    }

    @Test
    void unresolvedLineageAndUnavailableApiAreDistinctFromCheckedEmpty() {
        when(security.hasPermission(anyString())).thenReturn(true);
        when(lineage.getTableReferences(1L, "ods", "target"))
                .thenReturn(CommonResult.success(new TableLineageReferencesRespDTO()));
        when(supply.getPublishedTableReferences(1L, "ods", "target")).thenThrow(new IllegalStateException());
        var impact = service.inspect(1L, "ods", "target");
        assertThat(impact.getWarnings()).anyMatch(it -> it.contains("未定位"))
                .anyMatch(it -> it.contains("API 查询暂不可用"));
    }
}
