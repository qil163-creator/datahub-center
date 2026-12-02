package cn.iocoder.yudao.module.governance.api.metadata;

import cn.iocoder.yudao.framework.common.pojo.CommonResult;
import cn.iocoder.yudao.module.governance.api.metadata.dto.MetadataCatalogLinkCommandDTO;
import cn.iocoder.yudao.module.governance.api.metadata.dto.MetadataCatalogLinkResultDTO;
import cn.iocoder.yudao.module.governance.framework.security.StandardTermRpcFilter;
import cn.iocoder.yudao.module.governance.service.metadata.MetaCatalogLinkService;
import jakarta.annotation.Resource;
import jakarta.annotation.security.PermitAll;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.RestController;

import static cn.iocoder.yudao.framework.common.pojo.CommonResult.success;

@RestController
@Validated
public class MetadataCatalogLinkApiImpl implements MetadataCatalogLinkApi {

    @Resource
    private MetaCatalogLinkService catalogLinkService;

    @Resource
    private HttpServletRequest servletRequest;

    @Override
    @PermitAll // 后台请求没有用户会话，仅接受已核验的资产服务证书。
    public CommonResult<MetadataCatalogLinkResultDTO> applyCatalogLink(MetadataCatalogLinkCommandDTO command) {
        StandardTermRpcFilter.requireVerified(servletRequest);
        return success(catalogLinkService.apply(command));
    }

    @Override
    @PermitAll
    public CommonResult<MetadataCatalogLinkResultDTO> queryCatalogLinkOperation(String operationId) {
        StandardTermRpcFilter.requireVerified(servletRequest);
        return success(catalogLinkService.query(operationId));
    }

}
