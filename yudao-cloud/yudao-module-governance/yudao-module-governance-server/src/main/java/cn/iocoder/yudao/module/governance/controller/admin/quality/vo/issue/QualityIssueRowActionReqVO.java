package cn.iocoder.yudao.module.governance.controller.admin.quality.vo.issue;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import lombok.Data;

import java.util.List;

@Data
@Schema(description = "管理后台 - 问题行处置；不修改源数据")
public class QualityIssueRowActionReqVO {

    @NotNull
    @Positive
    private Long auditLogId;

    @Schema(description = "问题数据清单所选记录，未指定时查询检测结果合计")
    @Positive
    private Long issueId;

    @NotBlank
    @Pattern(regexp = "IGNORE|REMARK|DEFER|RETRY_REPAIR|UNDO_IGNORE|UNDO_DEFER|RETURN")
    private String action;

    @NotEmpty
    @Size(max = 100)
    @Valid
    private List<Row> rows;

    @Size(max = 500)
    private String remark;

    @Data
    public static class Row {

        @NotBlank
        @Pattern(regexp = "[a-f0-9]{64}")
        private String rowKey;

        @NotNull
        @Min(0)
        private Integer revision;
    }
}
