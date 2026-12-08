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

    @Schema(description = "周期调度是否启用，或实时同步是否启动；调度和实时启停操作必填")
    private Boolean enabled;

    @Schema(description = "启动实时同步时是否放弃已有断点、按启动方式重新同步；仅实时同步启动时有效")
    private Boolean reset;

    @Schema(description = "手动任务上一次执行没有成功时，确认已处理目标表中的数据并重新执行；仅人工执行时有效")
    private Boolean rerun;
}
