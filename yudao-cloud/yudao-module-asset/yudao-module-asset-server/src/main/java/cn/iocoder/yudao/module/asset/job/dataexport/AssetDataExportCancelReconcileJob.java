package cn.iocoder.yudao.module.asset.job.dataexport;

import cn.iocoder.yudao.module.asset.service.dataexport.DataExportService;
import com.xxl.job.core.handler.annotation.XxlJob;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/** 按业务键对账导出撤回；流程未确认时保留本地撤回意图并在到期后重试。 */
@Component
@RequiredArgsConstructor
public class AssetDataExportCancelReconcileJob {

    private final DataExportService exportService;

    @XxlJob("assetDataExportCancelReconcileJob")
    public void execute() {
        if (!exportService.reconcileDueCancellations()) {
            throw new IllegalStateException("导出撤回对账存在待确认的流程，稍后重试");
        }
    }
}
