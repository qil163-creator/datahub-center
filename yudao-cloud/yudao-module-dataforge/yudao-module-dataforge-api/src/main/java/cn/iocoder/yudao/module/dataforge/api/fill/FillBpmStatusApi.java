package cn.iocoder.yudao.module.dataforge.api.fill;

import cn.iocoder.yudao.framework.common.pojo.CommonResult;
import cn.iocoder.yudao.module.dataforge.enums.ApiConstants;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;

/** 通知填报模块回查已绑定流程的终态。 */
@FeignClient(name = ApiConstants.NAME, contextId = "fillBpmStatusApi")
public interface FillBpmStatusApi {

    @PostMapping(ApiConstants.PREFIX + "/fill/sync-status")
    CommonResult<Boolean> syncStatus(@RequestParam("submissionId") Long submissionId,
                                     @RequestParam("processInstanceId") String processInstanceId);
}
