package cn.iocoder.yudao.module.supply.service.dataapi;

import cn.iocoder.yudao.module.supply.controller.admin.dataapi.vo.DataApiPublishPreviewRespVO.Change;
import cn.iocoder.yudao.module.supply.dal.dataobject.dataapi.DataApiDO;
import cn.iocoder.yudao.module.supply.dal.mysql.appapi.AppApiMapper.ReleaseImpact;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class DataApiReleaseDiffTest {

    @Test
    void comparesFrozenRequestAndResponseWithoutExposingSql() {
        var active = DataApiDO.builder().method("GET").path("/orders").version("v1")
                .sqlText("SELECT protected_data FROM internal_orders")
                .requestParamsJson("[{\"name\":\"limit\",\"paramType\":\"INTEGER\",\"nullable\":0}]")
                .responseFieldsJson("[{\"name\":\"old_value\",\"dataType\":\"BIGINT\"}]").build();
        var draft = DataApiDO.builder().method("GET").path("/orders").version("v1")
                .sqlText("SELECT changed_data FROM internal_orders")
                .requestParamsJson("[{\"name\":\"limit\",\"paramType\":\"STRING\",\"nullable\":0}]")
                .responseFieldsJson("[{\"name\":\"new_value\",\"outputName\":\"value\",\"dataType\":\"STRING\"}]").build();
        var result = DataApiReleaseDiff.compare(active, draft);
        assertThat(result).extracting(Change::name).containsExactly("limit", "old_value", "value", "合同摘要");
        assertThat(result).extracting(Change::action).containsExactly("MODIFIED", "REMOVED", "ADDED", "MODIFIED");
        assertThat(result.toString()).doesNotContain("internal_orders", "protected_data");
    }

    @Test
    void onlyAnExactLegacyGrantKeepsItsCurrentContract() {
        var same = new ReleaseImpact(1L, "应用", 0, "same-contract");
        var pinned = new ReleaseImpact(2L, "集市应用", 2, "same-contract");
        assertThat(DataApiServiceImpl.reviewDecision(same, "same-contract", false)).isEqualTo("CONTINUES");
        assertThat(DataApiServiceImpl.reviewDecision(same, "same-contract", true)).isEqualTo("VERIFY_CALLER");
        assertThat(DataApiServiceImpl.reviewDecision(same, "new-contract", false)).isEqualTo("REAUTHORIZE");
        assertThat(DataApiServiceImpl.reviewDecision(pinned, "same-contract", false)).isEqualTo("REAUTHORIZE");
    }
}
