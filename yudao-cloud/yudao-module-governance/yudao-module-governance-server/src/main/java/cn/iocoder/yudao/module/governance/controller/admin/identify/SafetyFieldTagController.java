package cn.iocoder.yudao.module.governance.controller.admin.identify;

import com.mzt.logapi.starter.annotation.LogRecord;
import cn.hutool.core.collection.CollUtil;
import cn.iocoder.yudao.framework.common.pojo.CommonResult;
import cn.iocoder.yudao.framework.common.pojo.PageResult;
import cn.iocoder.yudao.framework.common.util.object.BeanUtils;
import cn.iocoder.yudao.module.governance.controller.admin.identify.vo.*;
import cn.iocoder.yudao.module.governance.dal.dataobject.category.SafetyCategoryDO;
import cn.iocoder.yudao.module.governance.dal.dataobject.identify.SafetyFieldTagDO;
import cn.iocoder.yudao.module.governance.dal.dataobject.level.SafetyLevelDO;
import cn.iocoder.yudao.module.governance.service.category.SafetyClassificationReferenceService;
import cn.iocoder.yudao.module.governance.service.identify.SafetyIdentifyService;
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
import cn.iocoder.yudao.framework.common.core.KeyValue;
import cn.iocoder.yudao.module.dataforge.api.database.dto.DatabaseColumnRespDTO;
import cn.iocoder.yudao.module.governance.service.identify.SafetyTagMetadata;

import static cn.iocoder.yudao.framework.common.pojo.CommonResult.success;
import static cn.iocoder.yudao.framework.common.util.collection.CollectionUtils.convertList;

/**
 * 管理后台 - 敏感字段打标（含扫描触发）
 *
 * @author Li
 */
@Tag(name = "管理后台 - 敏感字段打标")
@RestController
@RequestMapping("/governance/safety-field-tag")
@Validated
public class SafetyFieldTagController {

    @Resource
    private SafetyIdentifyService identifyService;

    @Resource
    private SafetyClassificationReferenceService classificationService;

    @Resource
    private SafetyTagMetadata tagMetadata;

    @GetMapping("/source-options")
    @Operation(summary = "获得打标或扫描可选择的数据源名称")
    @PreAuthorize("@ss.hasAnyPermissions('governance:safety-identify:query','governance:safety-identify:confirm','governance:safety-identify:scan')")
    public CommonResult<List<KeyValue<Long, String>>> sources() {
        return success(tagMetadata.sources());
    }

    @GetMapping("/table-options")
    @Operation(summary = "获得打标或扫描可选择的表名")
    @PreAuthorize("@ss.hasAnyPermissions('governance:safety-identify:confirm','governance:safety-identify:scan')")
    public CommonResult<List<String>> tables(@RequestParam Long databaseId) {
        return success(tagMetadata.tables(databaseId));
    }

    @GetMapping("/column-options")
    @Operation(summary = "获得打标可选择的字段名及类型")
    @PreAuthorize("@ss.hasPermission('governance:safety-identify:confirm')")
    public CommonResult<List<DatabaseColumnRespDTO>> columns(@RequestParam Long databaseId, @RequestParam String tableName) {
        return success(tagMetadata.columns(databaseId, tableName));
    }

    @GetMapping("/classification-options")
    @Operation(summary = "获得打标可引用的分类与分级名称")
    @PreAuthorize("@ss.hasPermission('governance:safety-identify:confirm')")
    public CommonResult<Map<String, List<KeyValue<Long, String>>>> classifications() {
        var categories = classificationService.list().stream().filter(item -> item.getCategoryId() != null)
                .map(item -> new KeyValue<>(item.getCategoryId(), item.getName())).toList();
        var levels = classificationService.getLevelMap().values().stream()
                .map(item -> new KeyValue<>(item.getId(), item.getSafetyName())).toList();
        return success(Map.of("categories", categories, "levels", levels));
    }

    // ==================== 扫描执行 ====================

    /**
     * 触发一次敏感数据扫描（异步）。
     */
    @PostMapping("/scan")
    @LogRecord(type = "数据治理-敏感字段打标", subType = "触发一次敏感数据扫描（异步）",
            bizNo = "{{(#_ret.data) ?: 0}}", success = "发起了数据源【{getDataforgeDatabaseName{#reqVO.databaseId}}】的敏感数据扫描",
            extra = "BUSINESS_OPERATION", successCondition = "{{#_ret.code == 0 && #_ret.data != false}}")
    @Operation(summary = "触发一次敏感数据扫描（异步）")
    @PreAuthorize("@ss.hasPermission('governance:safety-identify:scan')")
    public CommonResult<Long> triggerScan(@Valid @RequestBody SafetyScanReqVO reqVO) {
        return success(identifyService.triggerScan(reqVO));
    }

    /**
     * 获得扫描记录分页。
     */
    @GetMapping("/scan-run/page")
    @Operation(summary = "获得扫描记录分页")
    @PreAuthorize("@ss.hasPermission('governance:safety-identify:query')")
    public CommonResult<PageResult<SafetyScanRunRespVO>> getScanRunPage(
            @Valid SafetyScanRunPageReqVO pageReqVO) {
        return success(BeanUtils.toBean(identifyService.getScanRunPage(pageReqVO), SafetyScanRunRespVO.class));
    }

    // ==================== 字段打标 ====================

    /**
     * 人工添加打标（直接确认并回写元数据）。
     */
    @PostMapping("/create")
    @LogRecord(type = "数据治理-敏感字段打标", subType = "人工添加打标（直接确认并回写元数据）",
            bizNo = "{{(#_ret.data) ?: 0}}", success = "为数据源【{getDataforgeDatabaseName{#createReqVO.databaseId}}】表【{{(#createReqVO.tableName) ?: '未设置'}}】字段【{{(#createReqVO.columnName) ?: '未设置'}}】添加了敏感标记",
            extra = "BUSINESS_OPERATION", successCondition = "{{#_ret.code == 0 && #_ret.data != false}}")
    @Operation(summary = "人工添加打标（直接确认并回写元数据）")
    @PreAuthorize("@ss.hasPermission('governance:safety-identify:confirm')")
    public CommonResult<Long> createTag(@Valid @RequestBody SafetyFieldTagSaveReqVO createReqVO) {
        return success(identifyService.createTag(createReqVO));
    }

    /**
     * 批量确认打标（回写元数据分级与敏感标记）。
     */
    @PutMapping("/confirm")
    @LogRecord(type = "数据治理-敏感字段打标", subType = "批量确认打标（回写元数据分级与敏感标记）",
            bizNo = "{{(#ids) ?: 0}}", success = "确认了敏感字段标记【{getSafetyFieldTagName{#ids}}】，可在列表查看元数据回写结果",
            extra = "BUSINESS_OPERATION", successCondition = "{{#_ret.code == 0 && #_ret.data != false}}")
    @Operation(summary = "批量确认打标（回写元数据分级与敏感标记）")
    @PreAuthorize("@ss.hasPermission('governance:safety-identify:confirm')")
    public CommonResult<Boolean> confirmTags(@RequestBody List<Long> ids) {
        identifyService.confirmTags(ids);
        return success(true);
    }

    /**
     * 批量驳回打标。
     */
    @PutMapping("/reject")
    @LogRecord(type = "数据治理-敏感字段打标", subType = "批量驳回打标",
            bizNo = "{{(#ids) ?: 0}}", success = "驳回了敏感字段标记【{getSafetyFieldTagName{#ids}}】",
            extra = "BUSINESS_OPERATION", successCondition = "{{#_ret.code == 0 && #_ret.data != false}}")
    @Operation(summary = "批量驳回打标")
    @PreAuthorize("@ss.hasPermission('governance:safety-identify:confirm')")
    public CommonResult<Boolean> rejectTags(@RequestBody List<Long> ids) {
        identifyService.rejectTags(ids);
        return success(true);
    }

    /**
     * 删除打标记录。
     */
    @DeleteMapping("/delete")
    @LogRecord(type = "数据治理-敏感字段打标", subType = "删除打标记录",
            bizNo = "{{(#id) ?: 0}}", success = "删除了敏感字段标记【{getSafetyFieldTagName{#id}}】",
            extra = "BUSINESS_OPERATION", successCondition = "{{#_ret.code == 0 && #_ret.data != false}}")
    @Operation(summary = "删除打标记录")
    @Parameter(name = "id", description = "编号", required = true)
    @PreAuthorize("@ss.hasPermission('governance:safety-identify:delete')")
    public CommonResult<Boolean> deleteTag(@RequestParam("id") Long id) {
        identifyService.deleteTag(id);
        return success(true);
    }

    /**
     * 获得字段打标分页。
     */
    @GetMapping("/page")
    @Operation(summary = "获得字段打标分页")
    @PreAuthorize("@ss.hasPermission('governance:safety-identify:query')")
    public CommonResult<PageResult<SafetyFieldTagRespVO>> getTagPage(@Valid SafetyFieldTagPageReqVO pageReqVO) {
        PageResult<SafetyFieldTagDO> pageResult = identifyService.getTagPage(pageReqVO);
        PageResult<SafetyFieldTagRespVO> result = BeanUtils.toBean(pageResult, SafetyFieldTagRespVO.class);
        fillNames(result.getList());
        return success(result);
    }

    /**
     * 补充安全字段标签的名称。
     */
    private void fillNames(List<SafetyFieldTagRespVO> list) {
        if (CollUtil.isEmpty(list)) {
            return;
        }
        List<Long> categoryIds = convertList(list, SafetyFieldTagRespVO::getCategoryId);
        Map<Long, SafetyCategoryDO> categoryMap = classificationService.getCategoryMap(categoryIds);
        Map<Long, SafetyLevelDO> levelMap = classificationService.getLevelMap();
        list.forEach(vo -> {
            SafetyCategoryDO category = categoryMap.get(vo.getCategoryId());
            if (category != null) {
                vo.setCategoryName(category.getName());
            }
            SafetyLevelDO level = levelMap.get(vo.getLevelId());
            if (level != null) {
                vo.setLevelName(level.getSafetyName());
                vo.setLevelColor(level.getColor());
            }
        });
    }

}
