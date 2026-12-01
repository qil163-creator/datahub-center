package cn.iocoder.yudao.module.governance.dal.mysql.master;

import lombok.Data;

import java.time.LocalDateTime;

/** 审批列表投影；单条申请携带主键分量，批量申请只携带条数。 */
@Data
public class MasterApprovalPageRow {

    private Long id;
    private String modelName;
    private String operation;
    private String status;
    private Long applicantId;
    private LocalDateTime createTime;
    private Long reviewerId;
    private LocalDateTime reviewTime;
    private int rowCount;
    private String primaryKeyJson;
}
