package cn.iocoder.yudao.module.supply.api.dataapi;

import cn.iocoder.yudao.framework.common.pojo.CommonResult;
import cn.iocoder.yudao.framework.common.pojo.PageResult;
import cn.iocoder.yudao.module.supply.api.dataapi.dto.SupplyApiCandidateRespDTO;
import cn.iocoder.yudao.module.supply.api.dataapi.dto.SupplyTableReferencesRespDTO;
import cn.iocoder.yudao.module.supply.api.dataapi.dto.SupplyApiBindingRespDTO;
import cn.iocoder.yudao.module.supply.api.dataapi.dto.SupplyApiCallStatReqDTO;
import cn.iocoder.yudao.module.supply.api.dataapi.dto.SupplyApiCallStatRespDTO;
import cn.iocoder.yudao.module.supply.api.dataapi.dto.SupplyPublishedApiDocumentRespDTO;
import cn.iocoder.yudao.module.supply.enums.ApiConstants;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.cloud.openfeign.FeignClient;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;

import java.util.List;

/**
 * 数据 API 绑定查询：供资产申请核验服务与库表的可证明关联。
 */
@FeignClient(name = ApiConstants.NAME)
@Tag(name = "RPC 服务 - 数据 API 绑定")
public interface SupplyDataApiApi {

    String PREFIX = ApiConstants.PREFIX + "/data-api";

    /**
     * 分页读取当前已发布 API 注册摘要。
     *
     * @param pageNo 页码
     * @param pageSize 每页行数
     * @param keyword 关键字
     * @return 分页读取当前已发布 API 注册摘要结果
     */
    @GetMapping(PREFIX + "/published-candidate-page")
    @Operation(summary = "分页读取当前已发布 API 注册摘要")
    CommonResult<PageResult<SupplyApiCandidateRespDTO>> getPublishedCandidatePage(
            @RequestParam("pageNo") Integer pageNo, @RequestParam("pageSize") Integer pageSize,
            @RequestParam(value = "keyword", required = false) String keyword);

    /**
     * 按编号读取 API 绑定摘要。
     *
     * @param id 记录编号
     * @return 供应API绑定响应数据
     */
    @GetMapping(PREFIX + "/get-binding")
    @Operation(summary = "按编号读取 API 绑定摘要")
    CommonResult<SupplyApiBindingRespDTO> getApiBinding(@RequestParam("id") Long id);

    /**
     * 读取当前已发布 API 的公开文档投影。
     *
     * @param id 记录编号
     * @return 供应已发布API文档响应数据
     */
    @GetMapping(PREFIX + "/get-published-document")
    @Operation(summary = "读取当前已发布 API 的公开文档投影")
    CommonResult<SupplyPublishedApiDocumentRespDTO> getPublishedApiDocument(@RequestParam("id") Long id);

    /**
     * 列出发布了任一指定指标的 INDICATOR 接口（供指标口径变更影响分析）。
     *
     * @param indicatorIds 指标编号，最多 200 个
     * @return 引用这些指标的接口
     */
    @org.springframework.web.bind.annotation.PostMapping(PREFIX + "/indicator-references")
    @Operation(summary = "列出发布了指定指标的数据服务接口")
    CommonResult<java.util.List<cn.iocoder.yudao.module.supply.api.dataapi.dto.SupplyIndicatorApiRefRespDTO>>
            getIndicatorReferences(@org.springframework.web.bind.annotation.RequestBody java.util.List<Long> indicatorIds);

    /**
     * 列出已上线、单表向导、查询类 API 绑定。
     *
     * @param databaseId 数据源编号
     * @return 已上线、单表向导、查询类 API 绑定结果集合
     */
    @GetMapping(PREFIX + "/list-table-query-bindings")
    @Operation(summary = "列出已上线、单表向导、查询类 API 绑定")
    CommonResult<List<SupplyApiBindingRespDTO>> listTableQueryBindings(
            @RequestParam("databaseId") Long databaseId);

    int MAX_TABLE_REFERENCES = 200;

    /** 按发布快照查询直接绑定数据源默认命名空间内指定表的在线单表 API。 */
    @GetMapping(PREFIX + "/published-table-references")
    @Operation(summary = "列出直接绑定目标表的在线单表 API")
    CommonResult<SupplyTableReferencesRespDTO> getPublishedTableReferences(
            @RequestParam("databaseId") @jakarta.validation.constraints.Positive Long databaseId,
            @RequestParam("schemaName") @jakarta.validation.constraints.Size(max = 128) String schemaName,
            @RequestParam("tableName") @jakarta.validation.constraints.NotBlank
            @jakarta.validation.constraints.Size(max = 255) String tableName);

    /**
     * 按 API 统计开放网关真实调用（应用经网关调用，不含预览、管理端执行与测试运行），供资产运营分析。
     * 没有调用记录的 API 不出现在结果中。
     *
     * @param reqVO API 编号（最多 500 个）与统计起始时间
     * @return 每个 API 的调用次数、成功次数、调用应用数与最近调用时间
     */
    @PostMapping(PREFIX + "/list-call-statistics")
    @Operation(summary = "按 API 统计开放网关调用")
    CommonResult<List<SupplyApiCallStatRespDTO>> listApiCallStatistics(@Valid @RequestBody SupplyApiCallStatReqDTO reqVO);

}
