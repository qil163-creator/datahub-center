package cn.iocoder.yudao.module.dataforge.api.fill;

import cn.hutool.core.util.StrUtil;
import cn.iocoder.yudao.framework.common.pojo.CommonResult;
import cn.iocoder.yudao.module.bpm.api.event.BpmProcessInstanceStatusEvent;
import cn.iocoder.yudao.module.dataforge.service.fill.FillBpmEventService;
import jakarta.annotation.Resource;
import jakarta.validation.Valid;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import static cn.iocoder.yudao.framework.common.pojo.CommonResult.success;

/** 回调只携带回查线索。审批结果、原因和业务身份均由 BPM 的终态回执确认。 */
@RestController
@Validated
@PreAuthorize("isAuthenticated()")
public class FillBpmCallbackController implements FillBpmStatusApi {

    @Resource
    private FillBpmEventService bpmEventService;

    @Override
    public CommonResult<Boolean> syncStatus(Long submissionId, String processInstanceId) {
        return success(bpmEventService.syncStatus(submissionId, processInstanceId));
    }

    /** 兼容历史投递方的地址。 */
    @PostMapping("/rpc-api/dataforge/fill/bpm-status")
    public CommonResult<Boolean> handleBpmStatusEvent(@Valid @RequestBody BpmProcessInstanceStatusEvent event) {
        if (StrUtil.isBlank(event.getBusinessKey()) || !event.getBusinessKey().matches("[0-9]{1,19}")) {
            return success(false);
        }
        try {
            return syncStatus(Long.valueOf(event.getBusinessKey()), event.getId());
        } catch (NumberFormatException invalidId) {
            return success(false);
        }
    }
}
