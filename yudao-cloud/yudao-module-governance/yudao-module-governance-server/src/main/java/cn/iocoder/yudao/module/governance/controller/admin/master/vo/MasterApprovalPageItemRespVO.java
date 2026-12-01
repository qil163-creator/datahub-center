package cn.iocoder.yudao.module.governance.controller.admin.master.vo;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.time.LocalDateTime;

@Schema(description = "管理后台 - 主数据审批列表项")
@Data
public class MasterApprovalPageItemRespVO {

    private Long id;
    private String dataId;
    private String modelName;
    private String operation;
    private String status;
    private String applicantName;
    private LocalDateTime createTime;
    private String reviewerName;
    private LocalDateTime reviewTime;
}
