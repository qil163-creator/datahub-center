package cn.iocoder.yudao.module.governance.dal.dataobject.metadata;

import lombok.Data;

import java.time.LocalDateTime;

/** 结构变更站内通知的持久投递记录。 */
@Data
public class MetaChangeAlertDO {
    private Long id;
    private Long instanceId;
    private Long tableId;
    private Long receiverId;
    private Integer changeCount;
    private String status;
    private Integer attempts;
    private Long messageId;
    private LocalDateTime createTime;
}
