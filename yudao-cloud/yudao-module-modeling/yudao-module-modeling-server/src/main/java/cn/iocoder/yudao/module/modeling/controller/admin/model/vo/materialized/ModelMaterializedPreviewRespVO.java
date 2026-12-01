package cn.iocoder.yudao.module.modeling.controller.admin.model.vo.materialized;

import cn.iocoder.yudao.module.modeling.controller.admin.model.vo.version.ModelDiffRespVO;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.util.List;

@Schema(description = "管理后台 - 模型物化预检 Response VO")
@Data
public class ModelMaterializedPreviewRespVO {

    private Long modelId;
    private Long datasourceId;
    private String datasourceName;
    private String datasourceType;
    private String schemaName;
    private String tableName;
    private boolean tableExists;
    private boolean hasData;
    private String publishMode;
    private ModelDiffRespVO diff;
    private List<String> ddlStatements;
    private ModelMaterializedImpactRespVO impact;

    @Schema(description = "当前模式不可执行的原因")
    private String blockedReason;

    @Schema(description = "绑定部署输入、物理目标前态和实际 SQL 的校验值，仅可执行计划返回")
    private String planToken;
}
