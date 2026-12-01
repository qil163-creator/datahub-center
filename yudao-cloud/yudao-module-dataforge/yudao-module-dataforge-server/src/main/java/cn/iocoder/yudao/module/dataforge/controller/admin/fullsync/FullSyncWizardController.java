package cn.iocoder.yudao.module.dataforge.controller.admin.fullsync;

import com.mzt.logapi.starter.annotation.LogRecord;
import com.mzt.logapi.context.LogRecordContext;
import cn.iocoder.yudao.framework.common.pojo.CommonResult;
import cn.iocoder.yudao.framework.common.pojo.PageResult;
import cn.iocoder.yudao.module.dataforge.controller.admin.fullsync.vo.*;
import cn.iocoder.yudao.module.dataforge.service.fullsync.FullSyncWizardService;
import cn.iocoder.yudao.module.dataforge.service.fullsync.FullSyncProductCatalog;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.annotation.Resource;
import jakarta.validation.Valid;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

import static cn.iocoder.yudao.framework.common.pojo.CommonResult.success;

/**
 * 管理后台 - 整库同步四步向导。
 */
@Tag(name = "管理后台 - 整库同步")
@RestController
@RequestMapping("/dataforge/full-sync/wizard")
@Validated
public class FullSyncWizardController {

    @Resource
    private FullSyncWizardService wizardService;

    @Resource
    private FullSyncProductCatalog catalog;

    @GetMapping("/page")
    @Operation(summary = "查询平台范围内的整库同步配置分页")
    @PreAuthorize("@ss.hasPermission('dataforge:full-sync:query')")
    public CommonResult<PageResult<FullSyncWizardRespVO>> page(@Valid FullSyncWizardPageReqVO req) {
        return success(wizardService.page(req));
    }

    @GetMapping("/capabilities")
    @Operation(summary = "查询整库同步任务类型与执行边界")
    @PreAuthorize("@ss.hasPermission('dataforge:full-sync:query')")
    public CommonResult<List<EngineCapability>> capabilities() {
        var workerGroups = wizardService.dbSwitchWorkerGroups();
        var datax = catalog.products("DATAX");
        var dbSwitch = catalog.products("DBSWITCH");
        var dorisGroups = catalog.dataxDorisWorkerGroups();
        var seaTunnel = catalog.products("SEATUNNEL");
        var seaTunnelGroups = catalog.seaTunnelWorkerGroups();
        return success(List.of(
                new EngineCapability("DATAX", !datax.sourceProducts().isEmpty(),
                        "由 DolphinScheduler 调度 DataX，执行能力以来源、目标及写入模式为准", null,
                        datax.sourceProducts(), datax.targetProducts(), datax.periodicTargetProducts(), datax.targetsBySource(),
                        dorisGroups.isEmpty() ? Map.of() : Map.of("DORIS", dorisGroups),
                        dorisGroups.isEmpty() ? Map.of("DORIS", "需配置 DataX Doris 运行程序和受管 Worker 分组") : Map.of()),
                new EngineCapability("DBSWITCH", !workerGroups.isEmpty() && !dbSwitch.sourceProducts().isEmpty(), workerGroups.isEmpty()
                        ? "请在受管 Worker 分组安装 DBSWITCH 任务插件、运行程序并登记数据连接"
                        : "由 DolphinScheduler 的 DBSWITCH 任务节点执行，支持具备读写能力的结构型连接器", workerGroups,
                        dbSwitch.sourceProducts(), dbSwitch.targetProducts(), dbSwitch.periodicTargetProducts(),
                        dbSwitch.targetsBySource(), Map.of(), Map.of()),
                new EngineCapability("SEATUNNEL", !seaTunnelGroups.isEmpty() && !seaTunnel.sourceProducts().isEmpty(),
                        seaTunnelGroups.isEmpty() ? "请配置 SeaTunnel 运行程序、专用 DS 环境、受管 Worker 分组和数据连接"
                                : "由 DolphinScheduler 原生 SeaTunnel 节点执行，向已有目标表追加",
                        seaTunnelGroups, seaTunnel.sourceProducts(), seaTunnel.targetProducts(),
                        seaTunnel.periodicTargetProducts(), seaTunnel.targetsBySource(), Map.of(), Map.of())));
    }

    public record EngineCapability(String code, boolean available, String description, List<String> workerGroups,
                                   List<String> sourceProducts, List<String> targetProducts,
                                   List<String> periodicTargetProducts, Map<String, List<String>> targetsBySource,
                                   Map<String, List<String>> targetWorkerGroups,
                                   Map<String, String> targetUnavailableReasons) {
    }

    @DeleteMapping("/{id}")
    @LogRecord(type = "数据开发-整库同步", subType = "删除未提交执行的整库同步配置", bizNo = "{{(#id) ?: 0}}",
            success = "删除了尚未提交执行的整库同步草稿【{{(#operateName) ?: '未设置'}}】", extra = "BUSINESS_OPERATION",
            successCondition = "{{#_ret.code == 0 && #_ret.data != false}}")
    @Operation(summary = "删除未提交执行的整库同步配置")
    @PreAuthorize("@ss.hasPermission('dataforge:full-sync:delete')")
    public CommonResult<Boolean> delete(@PathVariable("id") Long id,
            @RequestParam("expectedRevision") Long expectedRevision) {
        String operateName = "编号" + id;
        try {
            var operateObject = wizardService.get(id).getConfig();
            if (operateObject != null) {
                operateName = java.util.Objects.toString(operateObject.getTaskName(), operateName);
            }
        } catch (RuntimeException ignored) {
            // 审计名称读取失败时保留编号，不改变原有业务权限、校验和写入结果。
        }
        LogRecordContext.putVariable("operateName", operateName);

        wizardService.delete(id, expectedRevision);
        return success(true);
    }

    @PostMapping
    @LogRecord(type = "数据开发-整库同步", subType = "创建整库同步向导草稿", bizNo = "{{(#_ret.data.id) ?: 0}}",
            success = "创建了整库同步草稿【{{(#_ret.data.config?.taskName) ?: '未设置'}}】，当前步骤【{{(#_ret.data.currentStep) ?: '未设置'}}】", extra = "BUSINESS_OPERATION",
            successCondition = "{{#_ret.code == 0 && #_ret.data != false}}")
    @Operation(summary = "创建整库同步向导草稿")
    @PreAuthorize("@ss.hasPermission('dataforge:full-sync:create')")
    public CommonResult<FullSyncWizardRespVO> create(@Valid @RequestBody FullSyncWizardSaveReqVO req) {
        return success(wizardService.create(req));
    }

    @PutMapping("/{id}/step")
    @LogRecord(type = "数据开发-整库同步", subType = "保存整库同步向导步骤", bizNo = "{{(#id) ?: 0}}",
            success = "保存了整库同步向导【{getFullSyncWizardName{#id}}】的第【{{(#req.step) ?: '未设置'}}】步，任务名称【{{(#_ret.data.config?.taskName) ?: '未设置'}}】", extra = "BUSINESS_OPERATION",
            successCondition = "{{#_ret.code == 0 && #_ret.data != false}}")
    @Operation(summary = "保存整库同步向导步骤")
    @Parameter(name = "id", description = "向导编号", required = true)
    @PreAuthorize("@ss.hasPermission('dataforge:full-sync:update')")
    public CommonResult<FullSyncWizardRespVO> saveStep(@PathVariable("id") Long id,
            @Valid @RequestBody FullSyncWizardSaveReqVO req) {
        return success(wizardService.saveStep(id, req));
    }

    @GetMapping("/{id}")
    @Operation(summary = "查询整库同步向导")
    @PreAuthorize("@ss.hasPermission('dataforge:full-sync:query')")
    public CommonResult<FullSyncWizardRespVO> get(@PathVariable("id") Long id) {
        return success(wizardService.get(id));
    }

    @PostMapping("/{id}/validate")
    @Operation(summary = "校验整库同步向导四步配置")
    @PreAuthorize("@ss.hasPermission('dataforge:full-sync:query')")
    public CommonResult<FullSyncWizardValidateRespVO> validate(@PathVariable("id") Long id) {
        return success(wizardService.validate(id));
    }

    @PostMapping("/{id}/submit")
    @LogRecord(type = "数据开发-整库同步", subType = "发布并提交整库同步", bizNo = "{{(#id) ?: 0}}",
            success = "发起了整库同步向导【{getFullSyncWizardName{#id}}】的发布和执行提交，任务名称【{{(#_ret.data.config?.taskName) ?: '未设置'}}】，返回状态【{getStateLabel{#_ret.data.status}}】", extra = "BUSINESS_OPERATION",
            successCondition = "{{#_ret.code == 0 && #_ret.data != false}}")
    @Operation(summary = "发布并提交整库同步")
    @PreAuthorize("@ss.hasPermission('dataforge:full-sync:release')")
    public CommonResult<FullSyncWizardRespVO> submit(@PathVariable("id") Long id,
            @Valid @RequestBody(required = false) FullSyncWizardSubmitReqVO req) {
        return success(wizardService.submit(id, req));
    }

    @PostMapping("/{id}/schedule")
    @LogRecord(type = "数据开发-整库同步", subType = "切换周期调度", bizNo = "{{#id}}",
            success = "将整库同步【{getFullSyncWizardName{#id}}】的周期调度设置为【{{#req.enabled}}】",
            extra = "BUSINESS_OPERATION", successCondition = "{{#_ret.code == 0}}")
    @Operation(summary = "启用或停用实际周期调度")
    @PreAuthorize("@ss.hasPermission('dataforge:full-sync:schedule')")
    public CommonResult<FullSyncWizardRespVO> schedule(@PathVariable("id") Long id,
            @Valid @RequestBody FullSyncWizardCommandReqVO req) {
        return success(wizardService.schedule(id, req));
    }

    @PostMapping("/{id}/run")
    @LogRecord(type = "数据开发-整库同步", subType = "人工触发", bizNo = "{{#id}}",
            success = "提交了整库同步【{getFullSyncWizardName{#id}}】的人工运行",
            extra = "BUSINESS_OPERATION", successCondition = "{{#_ret.code == 0}}")
    @Operation(summary = "提交一次整库同步运行")
    @PreAuthorize("@ss.hasPermission('dataforge:full-sync:run')")
    public CommonResult<FullSyncWizardRespVO> run(@PathVariable("id") Long id,
            @Valid @RequestBody FullSyncWizardCommandReqVO req) {
        return success(wizardService.run(id, req));
    }

    @PostMapping("/{id}/offline")
    @LogRecord(type = "数据开发-整库同步", subType = "下线", bizNo = "{{#id}}",
            success = "下线了整库同步【{getFullSyncWizardName{#id}}】",
            extra = "BUSINESS_OPERATION", successCondition = "{{#_ret.code == 0}}")
    @Operation(summary = "下线整库同步工作流")
    @PreAuthorize("@ss.hasPermission('dataforge:full-sync:release')")
    public CommonResult<FullSyncWizardRespVO> offline(@PathVariable("id") Long id,
            @Valid @RequestBody FullSyncWizardCommandReqVO req) {
        return success(wizardService.offline(id, req));
    }

    @PostMapping("/{id}/reconcile")
    @Operation(summary = "核对整库同步工作流、调度或人工实例的未知回执")
    @PreAuthorize("@ss.hasPermission('dataforge:full-sync:release')")
    public CommonResult<FullSyncWizardRespVO> reconcile(@PathVariable("id") Long id,
            @Valid @RequestBody FullSyncWizardCommandReqVO req) {
        return success(wizardService.reconcile(id, req));
    }
}

