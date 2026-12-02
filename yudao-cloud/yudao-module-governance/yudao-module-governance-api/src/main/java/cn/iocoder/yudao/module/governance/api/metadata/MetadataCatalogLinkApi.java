package cn.iocoder.yudao.module.governance.api.metadata;

import cn.iocoder.yudao.framework.common.pojo.CommonResult;
import cn.iocoder.yudao.module.governance.api.metadata.dto.MetadataCatalogLinkCommandDTO;
import cn.iocoder.yudao.module.governance.api.metadata.dto.MetadataCatalogLinkResultDTO;
import cn.iocoder.yudao.module.governance.api.standardterm.StandardTermClientConfiguration;
import cn.iocoder.yudao.module.governance.enums.ApiConstants;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;

/** 通过资产服务双向 TLS 身份交付目录挂接版本并查询回执。 */
@FeignClient(name = ApiConstants.NAME, contextId = "metadataCatalogLinkApi",
        configuration = StandardTermClientConfiguration.class)
@Tag(name = "RPC 服务 - 元数据目录挂接")
public interface MetadataCatalogLinkApi {

    String PATH = MetadataApi.PREFIX + "/catalog-link-operation";

    @PostMapping(PATH)
    @Operation(summary = "幂等交付目录挂接来源版本")
    CommonResult<MetadataCatalogLinkResultDTO> applyCatalogLink(
            @Valid @RequestBody MetadataCatalogLinkCommandDTO command);

    @GetMapping(PATH)
    @Operation(summary = "查询目录挂接原始操作回执")
    CommonResult<MetadataCatalogLinkResultDTO> queryCatalogLinkOperation(
            @RequestParam("operationId") String operationId);

}
