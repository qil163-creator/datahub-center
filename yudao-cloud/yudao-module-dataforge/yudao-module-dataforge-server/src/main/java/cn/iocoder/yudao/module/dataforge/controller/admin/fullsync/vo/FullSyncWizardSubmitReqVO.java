package cn.iocoder.yudao.module.dataforge.controller.admin.fullsync.vo;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Min;
import lombok.Data;

/**
 * 整库同步向导提交请求。
 */
@Schema(description = "管理后台 - 整库同步向导提交 Request VO")
@Data
public class FullSyncWizardSubmitReqVO {

    @Schema(description = "待发布草稿的并发版本", example = "4")
    @jakarta.validation.constraints.NotNull
    @Min(value = 0, message = "并发版本不能为负数")
    private Long expectedRevision;

    @Schema(description = "历史调用兼容字段，发布与人工运行现使用独立入口")
    private Boolean trigger = Boolean.FALSE;
}

