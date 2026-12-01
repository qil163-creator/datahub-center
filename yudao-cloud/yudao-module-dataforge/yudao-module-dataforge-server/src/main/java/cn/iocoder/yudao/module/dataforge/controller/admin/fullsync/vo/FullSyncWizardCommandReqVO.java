package cn.iocoder.yudao.module.dataforge.controller.admin.fullsync.vo;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import lombok.Data;

@Data
@Schema(description = "整库同步运行控制请求")
public class FullSyncWizardCommandReqVO {

    @NotNull
    @Positive
    private Long expectedRevision;

    @Schema(description = "周期调度是否启用；仅调度操作必填")
    private Boolean enabled;
}
