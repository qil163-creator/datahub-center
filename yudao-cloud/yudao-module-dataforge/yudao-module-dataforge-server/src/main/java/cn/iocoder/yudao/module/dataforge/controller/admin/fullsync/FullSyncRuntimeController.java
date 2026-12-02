package cn.iocoder.yudao.module.dataforge.controller.admin.fullsync;

import cn.iocoder.yudao.framework.apilog.core.annotation.ApiAccessLog;
import cn.iocoder.yudao.framework.common.pojo.CommonResult;
import cn.iocoder.yudao.framework.common.pojo.PageParam;
import cn.iocoder.yudao.framework.common.pojo.PageResult;
import cn.iocoder.yudao.module.dataforge.service.operations.FullSyncInstanceService;
import cn.iocoder.yudao.module.dataforge.service.operations.FullSyncInstanceService.Instance;
import cn.iocoder.yudao.module.dataforge.service.operations.FullSyncInstanceService.Log;
import com.mzt.logapi.starter.annotation.LogRecord;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.annotation.Resource;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Positive;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import static cn.iocoder.yudao.framework.common.pojo.CommonResult.success;

@Tag(name = "管理后台 - 整库同步实例")
@RestController
@RequestMapping("/dataforge/full-sync/wizard/{id}/instances")
@Validated
public class FullSyncRuntimeController {

    @Resource
    private FullSyncInstanceService instances;

    @GetMapping
    @Operation(summary = "分页查询整库同步工作流的真实调度实例")
    @PreAuthorize("@ss.hasPermission('dataforge:full-sync:query')")
    public CommonResult<PageResult<Instance>> page(@PathVariable("id") @Positive Long id, @Valid PageParam req) {
        return success(instances.page(id, req));
    }

    @GetMapping("/{instanceId}")
    @Operation(summary = "读取归属于指定整库同步任务的真实实例")
    @PreAuthorize("@ss.hasPermission('dataforge:full-sync:query')")
    public CommonResult<Instance> get(@PathVariable("id") @Positive Long id,
            @PathVariable("instanceId") @Positive Integer instanceId) {
        return success(instances.get(id, instanceId));
    }

    @GetMapping("/{instanceId}/log")
    @Operation(summary = "读取整库同步实例的有界脱敏节点日志")
    @ApiAccessLog(responseEnable = false)
    @PreAuthorize("@ss.hasPermission('dataforge:full-sync:query')")
    public CommonResult<Log> log(@PathVariable("id") @Positive Long id,
            @PathVariable("instanceId") @Positive Integer instanceId) {
        return success(instances.log(id, instanceId));
    }

    @PostMapping("/{instanceId}/stop")
    @Operation(summary = "请求停止指定整库同步实例")
    @PreAuthorize("@ss.hasPermission('dataforge:full-sync:run')")
    @LogRecord(type = "数据开发-整库同步", subType = "请求停止整库同步实例", bizNo = "{{(#id) ?: 0}}",
            success = "请求停止整库同步【{getFullSyncWizardName{#id}}】的实例【{{#instanceId}}】",
            extra = "BUSINESS_OPERATION", successCondition = "{{#_ret.code == 0 && #_ret.data == true}}")
    public CommonResult<Boolean> stop(@PathVariable("id") @Positive Long id,
            @PathVariable("instanceId") @Positive Integer instanceId) {
        instances.stop(id, instanceId);
        return success(true);
    }
}
