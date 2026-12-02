package cn.iocoder.yudao.module.modeling.controller.admin.planning;

import com.mzt.logapi.context.LogRecordContext;
import com.mzt.logapi.starter.annotation.LogRecord;
import cn.iocoder.yudao.framework.common.pojo.CommonResult;
import cn.iocoder.yudao.module.modeling.controller.admin.planning.vo.bizcategory.*;
import cn.iocoder.yudao.module.modeling.service.planning.BizCategoryService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.annotation.Resource;
import jakarta.validation.Valid;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

import java.util.List;

import static cn.iocoder.yudao.framework.common.pojo.CommonResult.success;

@Tag(name = "管理后台 - 业务分类")
@RestController
@RequestMapping("/modeling/biz-category")
@Validated
public class BizCategoryController {

    @Resource
    private BizCategoryService bizCategoryService;

    /**
     * 创建业务分类。
     *
     * @param createReqVO 创建参数
     * @return 业务分类
     */
    @LogRecord(type = "数据建模-业务分类", subType = "创建业务分类", bizNo = "{{(#_ret.data) ?: 0}}",
            success = "创建了业务分类【{{#createReqVO.name}}】", extra = "BUSINESS_OPERATION",
            successCondition = "{{#_ret.code == 0 && #_ret.data != false}}")
    @PostMapping("/create")
    @Operation(summary = "创建业务分类")
    @PreAuthorize("@ss.hasPermission('modeling:biz-category:create')")
    public CommonResult<Long> createBizCategory(@Valid @RequestBody BizCategorySaveReqVO createReqVO) {
        return success(bizCategoryService.createBizCategory(createReqVO));
    }

    /**
     * 更新业务分类。
     *
     * @param updateReqVO 更新参数
     * @return 业务分类
     */
    @LogRecord(type = "数据建模-业务分类", subType = "更新业务分类", bizNo = "{{(#updateReqVO.id) ?: 0}}",
            success = "修改了业务分类【{{#auditObjectName}}】，名称由【{{#auditObjectName}}】改为【{{#updateReqVO.name}}】", extra = "BUSINESS_OPERATION",
            successCondition = "{{#_ret.code == 0 && #_ret.data != false}}")
    @PutMapping("/update")
    @Operation(summary = "更新业务分类")
    @PreAuthorize("@ss.hasPermission('modeling:biz-category:update')")
    public CommonResult<Boolean> updateBizCategory(@Valid @RequestBody BizCategorySaveReqVO updateReqVO) {
        var auditBefore = bizCategoryService.getBizCategory(updateReqVO.getId());
        LogRecordContext.putVariable("auditObjectName",
                auditBefore == null || auditBefore.getName() == null || auditBefore.getName().isBlank()
                        ? "编号" + updateReqVO.getId() : auditBefore.getName());

        bizCategoryService.updateBizCategory(updateReqVO);
        return success(true);
    }

    /**
     * 更新业务分类状态。
     *
     * @param reqVO 请求参数
     * @return 业务分类
     */
    @LogRecord(type = "数据建模-业务分类", subType = "更新业务分类状态", bizNo = "{{(#reqVO.id) ?: 0}}",
            success = "将业务分类【{{#auditObjectName}}】状态由【{getCommonStatus{#auditBeforeStatus}}】改为【{getCommonStatus{#reqVO.status}}】", extra = "BUSINESS_OPERATION",
            successCondition = "{{#_ret.code == 0 && #_ret.data != false}}")
    @PutMapping("/update-status")
    @Operation(summary = "更新业务分类状态")
    @PreAuthorize("@ss.hasPermission('modeling:biz-category:update')")
    public CommonResult<Boolean> updateBizCategoryStatus(
            @Valid @RequestBody BizCategoryUpdateStatusReqVO reqVO) {
        var auditBefore = bizCategoryService.getBizCategory(reqVO.getId());
        LogRecordContext.putVariable("auditObjectName",
                auditBefore == null || auditBefore.getName() == null || auditBefore.getName().isBlank()
                        ? "编号" + reqVO.getId() : auditBefore.getName());
        LogRecordContext.putVariable("auditBeforeStatus", auditBefore == null ? "未知" : String.valueOf(auditBefore.getStatus()));

        bizCategoryService.updateBizCategoryStatus(reqVO.getId(), reqVO.getStatus());
        return success(true);
    }

    /**
     * 删除业务分类。
     *
     * @param id 记录编号
     * @return 业务分类
     */
    @LogRecord(type = "数据建模-业务分类", subType = "删除业务分类", bizNo = "{{(#id) ?: 0}}",
            success = "删除了业务分类【{{#auditObjectName}}】", extra = "BUSINESS_OPERATION",
            successCondition = "{{#_ret.code == 0 && #_ret.data != false}}")
    @DeleteMapping("/delete")
    @Operation(summary = "删除业务分类")
    @Parameter(name = "id", description = "编号", required = true)
    @PreAuthorize("@ss.hasPermission('modeling:biz-category:delete')")
    public CommonResult<Boolean> deleteBizCategory(@RequestParam("id") Long id) {
        var auditBefore = bizCategoryService.getBizCategory(id);
        LogRecordContext.putVariable("auditObjectName",
                auditBefore == null || auditBefore.getName() == null || auditBefore.getName().isBlank()
                        ? "编号" + id : auditBefore.getName());

        bizCategoryService.deleteBizCategory(id);
        return success(true);
    }

    /**
     * 获得业务分类。
     *
     * @param id 记录编号
     * @return 业务分类响应数据
     */
    @GetMapping("/get")
    @Operation(summary = "获得业务分类")
    @Parameter(name = "id", description = "编号", required = true, example = "1024")
    @PreAuthorize("@ss.hasPermission('modeling:biz-category:query')")
    public CommonResult<BizCategoryRespVO> getBizCategory(@RequestParam("id") Long id) {
        return success(bizCategoryService.getBizCategory(id));
    }

    /**
     * 获得业务分类列表（树形数据平铺返回）。
     *
     * @param listReqVO 列表请求参数
     * @return 业务分类列表（树形数据平铺返回）结果集合
     */
    @GetMapping("/list")
    @Operation(summary = "获得业务分类列表（树形数据平铺返回）")
    @PreAuthorize("@ss.hasPermission('modeling:biz-category:query')")
    public CommonResult<List<BizCategoryRespVO>> getBizCategoryList(@Valid BizCategoryListReqVO listReqVO) {
        return success(bizCategoryService.getBizCategoryList(listReqVO));
    }

    @GetMapping("/model-options")
    @Operation(summary = "获得逻辑模型可选的启用业务分类")
    @PreAuthorize("@ss.hasPermission('modeling:model:save')")
    public CommonResult<List<BizCategoryModelOptionRespVO>> getModelOptions() {
        BizCategoryListReqVO reqVO = new BizCategoryListReqVO();
        reqVO.setStatus(0);
        return success(bizCategoryService.getBizCategoryList(reqVO).stream()
                .map(category -> new BizCategoryModelOptionRespVO(category.getId(), category.getName(),
                        category.getCode(), category.getDataDomainIds()))
                .toList());
    }

}
