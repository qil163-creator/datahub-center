package cn.iocoder.yudao.module.governance.service.metadata.core;

import cn.iocoder.yudao.module.governance.dal.mysql.metadata.MetaChangeAlertMapper;
import cn.iocoder.yudao.module.system.api.notify.NotifyMessageSendApi;
import cn.iocoder.yudao.module.system.api.notify.dto.NotifySendSingleToUserReqDTO;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

@Component
@Slf4j
public class MetaChangeAlertDelivery {

    @Resource
    private MetaChangeAlertMapper alerts;

    @Resource
    private NotifyMessageSendApi notifications;

    public int deliverDue() {
        alerts.expireExhausted();
        int delivered = 0;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        for (int index = 0; index < 25 && System.nanoTime() < deadline; index++) {
            String claim = UUID.randomUUID().toString();
            var alert = alerts.claim(claim);
            if (alert == null) break;
            Long messageId = null;
            try {
                var request = new NotifySendSingleToUserReqDTO();
                request.setUserId(alert.getReceiverId());
                request.setTemplateCode("governance_meta_structure_change");
                request.setIdempotencyKey("governance:meta-change-alert:" + alert.getId());
                request.setTemplateParams(Map.of("instanceId", alert.getInstanceId(),
                        "tableId", alert.getTableId(), "changeCount", alert.getChangeCount()));
                messageId = notifications.sendSingleMessageToAdmin(request).getCheckedData();
                if (messageId != null && messageId <= 0) messageId = null;
            } catch (RuntimeException ex) {
                log.warn("结构变更站内信投递未确认，记录={}，异常类型={}", alert.getId(), ex.getClass().getSimpleName());
            }
            if (alerts.finish(alert.getId(), claim, messageId) == 1 && messageId != null) delivered++;
        }
        return delivered;
    }
}
