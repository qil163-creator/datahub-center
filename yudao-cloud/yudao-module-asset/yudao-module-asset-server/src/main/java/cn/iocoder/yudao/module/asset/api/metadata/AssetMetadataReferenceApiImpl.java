package cn.iocoder.yudao.module.asset.api.metadata;

import cn.iocoder.yudao.framework.common.pojo.CommonResult;
import cn.iocoder.yudao.module.asset.service.dataasset.DataAssetService;
import jakarta.annotation.Resource;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@Validated
public class AssetMetadataReferenceApiImpl implements AssetMetadataReferenceApi {

    @Resource
    private DataAssetService assets;

    @Override
    @PreAuthorize("@ss.hasPermission('asset:data-asset:query')")
    public CommonResult<List<Reference>> getTableReferences(List<Long> metaTableIds) {
        return CommonResult.success(assets.getMetadataTableReferences(metaTableIds));
    }
}
