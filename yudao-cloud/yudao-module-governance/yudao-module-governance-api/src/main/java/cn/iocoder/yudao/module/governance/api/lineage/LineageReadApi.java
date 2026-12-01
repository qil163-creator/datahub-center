package cn.iocoder.yudao.module.governance.api.lineage;

import cn.iocoder.yudao.framework.common.pojo.CommonResult;
import cn.iocoder.yudao.module.governance.api.lineage.dto.TableLineageReferencesRespDTO;
import cn.iocoder.yudao.module.governance.enums.ApiConstants;
import io.swagger.v3.oas.annotations.Operation;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;

@FeignClient(name = ApiConstants.NAME, contextId = "lineageReadApi")
public interface LineageReadApi {

    @GetMapping(ApiConstants.PREFIX + "/lineage/table-references")
    @Operation(summary = "读取指定目标表在已上报血缘中的直接下游表和读写任务")
    CommonResult<TableLineageReferencesRespDTO> getTableReferences(
            @RequestParam("datasourceId") @Positive Long datasourceId,
            @RequestParam("schemaName") @Size(max = 128) String schemaName,
            @RequestParam("tableName") @NotBlank @Size(max = 255) String tableName);
}
