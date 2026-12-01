package cn.iocoder.yudao.module.governance.dal.mysql.master;

import cn.iocoder.yudao.framework.mybatis.core.mapper.BaseMapperX;
import cn.iocoder.yudao.framework.mybatis.core.query.LambdaQueryWrapperX;
import cn.iocoder.yudao.framework.common.pojo.PageResult;
import cn.iocoder.yudao.module.governance.dal.dataobject.master.MasterDataChangeDO;
import cn.iocoder.yudao.module.governance.controller.admin.master.vo.*;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

@Mapper
public interface MasterDataChangeMapper extends BaseMapperX<MasterDataChangeDO> {

    /** 只从成功生效的持久变更聚合维护时间，忽略审批中、失败、删除及其他模型。 */
    default List<MasterDataChangeDO> selectLatestAppliedByModels(List<Long> modelIds) {
        if (modelIds.isEmpty()) {
            return List.of();
        }
        return selectList(new com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<MasterDataChangeDO>()
                .select("model_id", "MAX(applied_at) AS applied_at")
                .in("model_id", modelIds).eq("status", "APPLIED").groupBy("model_id"));
    }

    /**
     * 按请求查询主数据变更。
     */
    default MasterDataChangeDO selectByRequest(String requestId) {
        return selectOne(MasterDataChangeDO::getRequestId, requestId);
    }

    /**
     * 按指定条件读取并锁定主数据变更记录，供事务内一致性校验或修改使用。
     */
    default MasterDataChangeDO selectForUpdate(Long id) {
        return selectOne(new LambdaQueryWrapperX<MasterDataChangeDO>()
                .eq(MasterDataChangeDO::getId, id).last("FOR UPDATE"));
    }

    /**
     * 查询有效。
     */
    default List<MasterDataChangeDO> selectActive(Long modelId) {
        return selectList(new LambdaQueryWrapperX<MasterDataChangeDO>()
                .eq(MasterDataChangeDO::getModelId, modelId)
                .notIn(MasterDataChangeDO::getStatus, List.of("APPLIED", "REJECTED", "CANCELLED")));
    }

    String APPROVAL_FILTER = """
            WHERE c.deleted = 0 AND (c.approval_required OR c.status IN ('UNKNOWN', 'APPLYING', 'APPROVED'))
            <if test="req.modelId != null">AND c.model_id = #{req.modelId}</if>
            <if test="req.status != null and req.status != ''">AND c.status = #{req.status}</if>
            <if test="req.operation != null and req.operation != ''">AND c.operation = #{req.operation}</if>
            """;

    @Select("<script>SELECT COUNT(*) FROM dh_governance_master_data_change c " + APPROVAL_FILTER + "</script>")
    long countApprovalRows(@Param("req") MasterApprovalPageReqVO req);

    /** 先分页再提取数据标识。行键数组与快照同序；历史空行键数组回退到实际行数。 */
    @Select("""
            <script>
            SELECT c.id, c.operation, c.status, c.applicant_id, c.create_time, c.reviewer_id, c.review_time,
                   COALESCE(m.table_cn, '已删除模型') AS model_name, n.row_count,
                   CASE WHEN n.row_count = 1 THEN (
                       SELECT json_object_agg(k.name, jsonb_extract_path(CAST(c.rows_json AS jsonb), '0', k.name))::text
                       FROM dh_governance_master_column k
                       WHERE k.master_model_id = c.model_id AND k.pk = 1 AND k.deleted = 0
                   ) END AS primary_key_json
            FROM (
                SELECT c.id, c.model_id, c.operation, c.status, c.applicant_id, c.create_time, c.reviewer_id,
                       c.review_time, c.rows_json, c.row_keys_json
                FROM dh_governance_master_data_change c
            """ + APPROVAL_FILTER + """
                ORDER BY c.id DESC
                <if test="req.pageSize > 0">LIMIT #{req.pageSize} OFFSET #{offset}</if>
            ) c
            CROSS JOIN LATERAL (
                SELECT COALESCE(NULLIF(json_array_length(c.row_keys_json::json), 0),
                                json_array_length(c.rows_json::json)) AS row_count
            ) n
            LEFT JOIN dh_governance_master_model m ON m.id = c.model_id AND m.deleted = 0
            ORDER BY c.id DESC
            </script>
            """)
    List<MasterApprovalPageRow> selectApprovalRows(@Param("req") MasterApprovalPageReqVO req,
            @Param("offset") long offset);

    default PageResult<MasterApprovalPageRow> selectApprovalPage(MasterApprovalPageReqVO req) {
        long total = countApprovalRows(req);
        long offset = (long) (req.getPageNo() - 1) * Math.max(req.getPageSize(), 0);
        return offset >= total ? PageResult.empty(total) : new PageResult<>(selectApprovalRows(req, offset), total);
    }
}
