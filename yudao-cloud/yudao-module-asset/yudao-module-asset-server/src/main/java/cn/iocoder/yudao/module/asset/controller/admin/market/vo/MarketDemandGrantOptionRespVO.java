package cn.iocoder.yudao.module.asset.controller.admin.market.vo;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.time.LocalDateTime;
import java.util.List;

@Schema(description = "管理后台 - 可关联到需求匹配的已有授权")
@Data
public class MarketDemandGrantOptionRespVO {

    private Long applyId;

    private String applyNo;

    private String title;

    @Schema(description = "本次批准快照冻结的物理字段")
    private List<String> approvedColumns;

    private LocalDateTime applyStartTime;

    private LocalDateTime applyEndTime;
}
