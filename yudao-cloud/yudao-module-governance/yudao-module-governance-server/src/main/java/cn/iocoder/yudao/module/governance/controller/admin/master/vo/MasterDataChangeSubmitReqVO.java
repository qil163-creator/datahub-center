package cn.iocoder.yudao.module.governance.controller.admin.master.vo;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.util.List;

@Data
@EqualsAndHashCode(callSuper = true)
public class MasterDataChangeSubmitReqVO extends MasterDataRowsReqVO {

    @NotBlank
    @Pattern(regexp = "CREATE|UPDATE|DELETE")
    private String operation;

    @Schema(description = "编辑或删除时用户读到的行指纹，与 rows 顺序一致")
    @Size(min = 1, max = 200)
    private List<@NotNull @Pattern(regexp = "[0-9a-f]{64}") String> expectedRowVersions;
}
