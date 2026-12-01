package cn.iocoder.yudao.module.modeling.controller.admin.model.vo.materialized;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import lombok.Data;

@Schema(description = "管理后台 - 模型物化预检 Request VO")
@Data
public class ModelMaterializedPreviewReqVO {

    @Schema(description = "再次发布的物化编号，与首次发布参数互斥")
    private Long id;

    @Schema(description = "首次发布的逻辑模型编号")
    private Long modelId;

    @Schema(description = "首次发布的目标数据源编号")
    private Long datasourceId;

    @NotBlank
    @Schema(description = "发布模式 REBUILD/INCREMENT", requiredMode = Schema.RequiredMode.REQUIRED)
    private String publishMode;
}
