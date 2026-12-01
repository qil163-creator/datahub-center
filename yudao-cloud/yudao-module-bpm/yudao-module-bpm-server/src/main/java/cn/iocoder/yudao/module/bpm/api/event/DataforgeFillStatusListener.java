package cn.iocoder.yudao.module.bpm.api.event;

import cn.iocoder.yudao.module.dataforge.api.fill.FillBpmStatusApi;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.transaction.event.TransactionalEventListener;

/** 流程提交后通知填报服务从 BPM 历史记录核对最终结果。 */
@Slf4j
public class DataforgeFillStatusListener {

    public static final String PROCESS_KEY = "dataforge_fill_approval";

    @Resource
    private FillBpmStatusApi statusApi;

    @TransactionalEventListener(fallbackExecution = true)
    public void onEvent(BpmProcessInstanceStatusEvent event) {
        if (!PROCESS_KEY.equals(event.getProcessDefinitionKey())) {
            return;
        }
        try {
            Boolean synced = statusApi.syncStatus(Long.valueOf(event.getBusinessKey()), event.getId()).getCheckedData();
            if (!Boolean.TRUE.equals(synced)) {
                log.warn("填报审批终态尚未同步，等待对账，instanceId={}", event.getId());
            }
        } catch (RuntimeException failure) {
            log.warn("填报审批结果通知失败，等待对账，instanceId={}, reason={}", event.getId(), failure.getMessage());
        }
    }
}
