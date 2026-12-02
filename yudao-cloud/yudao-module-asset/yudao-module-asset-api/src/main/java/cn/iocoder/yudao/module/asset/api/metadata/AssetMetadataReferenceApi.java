package cn.iocoder.yudao.module.asset.api.metadata;

import cn.iocoder.yudao.framework.common.pojo.CommonResult;
import cn.iocoder.yudao.module.asset.enums.ApiConstants;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;

import java.util.List;

@FeignClient(name = ApiConstants.NAME, contextId = "assetMetadataReferenceApi")
public interface AssetMetadataReferenceApi {

    int LIMIT = 100;

    /** 复用资产地图的对象可见范围，按元数据登记身份查找受影响资产。 */
    @GetMapping(ApiConstants.PREFIX + "/metadata/references")
    CommonResult<List<Reference>> getTableReferences(
            @RequestParam("metaTableIds") @NotEmpty @Size(max = LIMIT) List<@Positive Long> metaTableIds);

    record Reference(Long assetId, Long metaTableId, String assetName) {
    }
}
