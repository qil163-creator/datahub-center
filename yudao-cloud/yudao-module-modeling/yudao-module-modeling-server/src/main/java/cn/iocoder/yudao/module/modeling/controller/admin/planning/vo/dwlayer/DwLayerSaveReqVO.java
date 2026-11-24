package cn.iocoder.yudao.module.modeling.controller.admin.planning.vo.dwlayer;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import lombok.Data;

@Schema(description = "管理后台 - 数仓分层新增/修改 Request VO")
@Data
public class DwLayerSaveReqVO {

    @Schema(description = "主键", requiredMode = Schema.RequiredMode.REQUIRED, example = "20538")
    private Long id;

    @Schema(description = "分层名称", requiredMode = Schema.RequiredMode.REQUIRED, example = "芋艿")
    @NotEmpty(message = "分层名称不能为空")
    private String layerName;

    @Schema(description = "分层编码：ODS/DIM/DWD/DWS/ADS", requiredMode = Schema.RequiredMode.REQUIRED, example = "DWD")
    private String layerCode;

    @Schema(description = "分层分类，字典 modeling_dw_layer_category", requiredMode = Schema.RequiredMode.REQUIRED, example = "COMMON")
    @NotEmpty(message = "分层分类不能为空")
    private String category;

    @Schema(description = "默认表前缀，空串表示不加前缀")
    private String tablePrefix;

    @Schema(description = "默认表类型：SOURCE贴源/DETAIL明细/DIMENSION维度/SUMMARY汇总/APPLICATION应用", example = "2")
    private String defaultTableType;

    @Schema(description = "负责人ID", example = "13001")
    private Long ownerUserId;

    @Schema(description = "排序", requiredMode = Schema.RequiredMode.REQUIRED)
    @NotNull(message = "排序不能为空")
    private Integer sortOrder;

    @Schema(description = "是否内置：0否 1是，内置分层不允许删除", requiredMode = Schema.RequiredMode.REQUIRED)
    @NotNull(message = "是否内置不能为空")
    private Short isBuiltin;

    @Schema(description = "状态：0停用 1启用", requiredMode = Schema.RequiredMode.REQUIRED, example = "2")
    @NotNull(message = "状态：0停用 1启用不能为空")
    private Short status;

    @Schema(description = "说明", example = "随便")
    private String description;

    @Schema(description = "备注", example = "你说的对")
    private String remark;

}