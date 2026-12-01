package cn.iocoder.yudao.module.asset.controller.admin.market.vo;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import lombok.Data;

import java.util.List;

@Schema(description = "管理后台 - 确认需求匹配")
@Data
public class MarketDemandMatchConfirmReqVO {

    @NotNull
    private Long id;

    @NotNull
    @Schema(description = "1-接受 2-拒绝")
    private Integer status;

    @Size(max = 500)
    private String confirmNote;

    @Schema(description = "接受后是否自动生成共享申请")
    private Boolean createApply;

    @Positive
    @Schema(description = "显式选择的本人已有授权申请编号，仅在接受匹配且不创建申请时传入")
    private Long existingApplyId;

    @Schema(description = "需求方选择由该授权交付的物理列名，精确匹配冻结批准范围")
    private List<String> requiredColumns;

}
