package cn.iocoder.yudao.module.governance.api.lineage;

import cn.iocoder.yudao.framework.common.pojo.CommonResult;
import cn.iocoder.yudao.module.governance.api.lineage.dto.TableLineageReferencesRespDTO;
import cn.iocoder.yudao.module.governance.service.lineage.LineageQueryService;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.RestController;

import static cn.iocoder.yudao.framework.common.pojo.CommonResult.success;

@RestController
@Validated
@RequiredArgsConstructor
public class LineageReadApiImpl implements LineageReadApi {

    private final LineageQueryService queryService;

    @Override
    @PreAuthorize("@ss.hasPermission('governance:lineage:query')")
    public CommonResult<TableLineageReferencesRespDTO> getTableReferences(Long datasourceId,
            String schemaName, String tableName) {
        return success(queryService.getTableReferences(datasourceId, schemaName, tableName));
    }
}
