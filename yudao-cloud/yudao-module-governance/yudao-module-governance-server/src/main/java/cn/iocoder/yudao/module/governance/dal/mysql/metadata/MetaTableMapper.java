package cn.iocoder.yudao.module.governance.dal.mysql.metadata;

import cn.hutool.core.util.StrUtil;
import cn.iocoder.yudao.framework.common.pojo.PageResult;
import cn.iocoder.yudao.framework.mybatis.core.mapper.BaseMapperX;
import cn.iocoder.yudao.framework.mybatis.core.query.LambdaQueryWrapperX;
import cn.iocoder.yudao.module.governance.controller.admin.metadata.vo.object.MetaSearchHitVO;
import cn.iocoder.yudao.module.governance.controller.admin.metadata.vo.object.MetaSearchReqVO;
import cn.iocoder.yudao.module.governance.controller.admin.metadata.vo.object.MetaTablePageReqVO;
import cn.iocoder.yudao.module.governance.dal.dataobject.metadata.MetaDbDO;
import cn.iocoder.yudao.module.governance.dal.dataobject.metadata.MetaTableDO;
import com.baomidou.mybatisplus.core.metadata.IPage;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/**
 * 数据治理-元数据-表 Mapper
 *
 * @author Li
 */
@Mapper
public interface MetaTableMapper extends BaseMapperX<MetaTableDO> {

    /** 在真实事务内锁定元数据对象，复用现有逻辑删除和数据范围条件。 */
    default MetaTableDO selectByIdForUpdate(Long id) {
        return selectOne(new LambdaQueryWrapperX<MetaTableDO>()
                .eq(MetaTableDO::getId, id).last("FOR UPDATE"));
    }

    /**
     * 查询元数据表分页。
     */
    default PageResult<MetaTableDO> selectPage(MetaTablePageReqVO reqVO) {
        LambdaQueryWrapperX<MetaTableDO> wrapper = new LambdaQueryWrapperX<MetaTableDO>()
                .eqIfPresent(MetaTableDO::getDbId, reqVO.getDbId())
                .eqIfPresent(MetaTableDO::getDatasourceId, reqVO.getDatasourceId())
                .eqIfPresent(MetaTableDO::getPublishStatus, reqVO.getPublishStatus())
                .eqIfPresent(MetaTableDO::getObjectStatus, reqVO.getObjectStatus())
                .eqIfPresent(MetaTableDO::getSubjectDomainId, reqVO.getSubjectDomainId());
        wrapper.like(!Boolean.TRUE.equals(reqVO.getFinalized()) && StrUtil.isNotBlank(reqVO.getTableName()),
                MetaTableDO::getTableName, reqVO.getTableName());
        if (Boolean.TRUE.equals(reqVO.getFinalized())) {
            wrapper.isNotNull(MetaTableDO::getPublishedSnapshotId).isNotNull(MetaTableDO::getFinalizedSnapshot);
            if (StrUtil.isNotBlank(reqVO.getTableName())) {
                wrapper.apply("finalized_snapshot->'table'->>'tableName' ILIKE {0}", "%" + reqVO.getTableName() + "%");
            }
            if (StrUtil.isNotBlank(reqVO.getComment())) {
                wrapper.apply("(finalized_snapshot->'table'->>'sourceComment' ILIKE {0} "
                        + "OR finalized_snapshot->'table'->>'customComment' ILIKE {0} "
                        + "OR finalized_snapshot->'table'->>'businessName' ILIKE {0})", "%" + reqVO.getComment() + "%");
            }
        } else if (Boolean.FALSE.equals(reqVO.getFinalized())) {
            wrapper.isNull(MetaTableDO::getPublishedSnapshotId);
        }
        if (Long.valueOf(MetaTablePageReqVO.UNASSIGNED_SOURCE_SYSTEM_ID).equals(reqVO.getSourceSystemId())) {
            wrapper.apply("db_id IN (SELECT id FROM dh_governance_meta_db "
                    + "WHERE source_system_id IS NULL AND deleted = 0)");
        } else if (reqVO.getSourceSystemId() != null) {
            wrapper.apply(
                    "db_id IN (SELECT id FROM dh_governance_meta_db WHERE source_system_id = {0} AND deleted = 0)",
                    reqVO.getSourceSystemId());
        }
        // 默认不展示已删除对象（可显式按状态查询追溯）
        if (reqVO.getObjectStatus() == null) {
            wrapper.ne(MetaTableDO::getObjectStatus, MetaDbDO.OBJECT_STATUS_DELETED);
        }
        // 注释关键字同时匹配源注释/平台注释/业务名称
        if (!Boolean.TRUE.equals(reqVO.getFinalized()) && StrUtil.isNotBlank(reqVO.getComment())) {
            wrapper.and(inner -> inner.like(MetaTableDO::getSourceComment, reqVO.getComment())
                    .or().like(MetaTableDO::getCustomComment, reqVO.getComment())
                    .or().like(MetaTableDO::getBusinessName, reqVO.getComment()));
        }
        wrapper.orderByDesc(MetaTableDO::getId);
        return selectPage(reqVO, wrapper);
    }

    /**
     * 按数据库编号与名称查询元数据表。
     */
    default MetaTableDO selectByDbIdAndName(Long dbId, String tableName) {
        return selectOne(new LambdaQueryWrapperX<MetaTableDO>()
                .eq(MetaTableDO::getDbId, dbId)
                .eq(MetaTableDO::getTableName, tableName)
                .ne(MetaTableDO::getObjectStatus, MetaDbDO.OBJECT_STATUS_DELETED)
                .last("LIMIT 1"));
    }

    /**
     * 按数据源编号与名称查询元数据表。
     */
    default MetaTableDO selectByDatasourceIdAndName(Long datasourceId, String tableName) {
        return selectOne(new LambdaQueryWrapperX<MetaTableDO>()
                .eq(MetaTableDO::getDatasourceId, datasourceId)
                .eq(MetaTableDO::getTableName, tableName)
                .ne(MetaTableDO::getObjectStatus, MetaDbDO.OBJECT_STATUS_DELETED)
                .last("LIMIT 1"));
    }

    /**
     * 按数据源返回全部有效同名表，由调用方核对对象作用域。
     */
    default List<MetaTableDO> selectListByDatasourceIdAndName(Long datasourceId, String tableName) {
        return selectList(new LambdaQueryWrapperX<MetaTableDO>()
                .eq(MetaTableDO::getDatasourceId, datasourceId)
                .eq(MetaTableDO::getTableName, tableName)
                .ne(MetaTableDO::getObjectStatus, MetaDbDO.OBJECT_STATUS_DELETED));
    }

    /**
     * 按数据源编号查询元数据表列表。
     */
    default List<MetaTableDO> selectListByDatasourceId(Long datasourceId) {
        return selectList(new LambdaQueryWrapperX<MetaTableDO>()
                .eq(MetaTableDO::getDatasourceId, datasourceId));
    }

    /**
     * 按数据库编号查询元数据表列表。
     */
    default List<MetaTableDO> selectListByDbId(Long dbId) {
        return selectList(new LambdaQueryWrapperX<MetaTableDO>()
                .eq(MetaTableDO::getDbId, dbId));
    }

    /**
     * 按数据库编号查询元数据表数量。
     */
    default Long selectCountByDbId(Long dbId, Integer objectStatus) {
        return selectCount(new LambdaQueryWrapperX<MetaTableDO>()
                .eq(MetaTableDO::getDbId, dbId)
                .eqIfPresent(MetaTableDO::getObjectStatus, objectStatus));
    }

    /** 按命中对象分页，同一张表的表命中和字段命中均计入总数。 */
    @Select("""
            <script>
            WITH scoped_tables AS (
                SELECT id, db_id, table_name, business_name, source_comment, custom_comment, struct_version, publish_status
                FROM dh_governance_meta_table
                WHERE deleted = 0
                <choose>
                    <when test="req.objectStatus != null">AND object_status = #{req.objectStatus}</when>
                    <otherwise>AND object_status != 3</otherwise>
                </choose>
                <if test="req.dbId != null">AND db_id = #{req.dbId}</if>
                <if test="req.datasourceId != null">AND datasource_id = #{req.datasourceId}</if>
                <if test='req.layer != null and req.layer != ""'>AND layer = #{req.layer}</if>
                <if test="req.subjectDomainId != null">AND subject_domain_id = #{req.subjectDomainId}</if>
                <if test="req.publishStatus != null">AND publish_status = #{req.publishStatus}</if>
                <if test="req.ownerMissing == true">AND (business_leader_user_id IS NULL OR business_leader_user_id = 0)</if>
            ), objects AS (
                SELECT t.id AS table_id, 2 AS object_type, t.id AS object_id, t.table_name AS object_name,
                       t.business_name, t.source_comment, t.custom_comment
                FROM scoped_tables t
                <if test="keyword != null">
                    UNION ALL
                    SELECT c.table_id, 3, c.id, c.column_name, c.business_name, c.source_comment, c.custom_comment
                    FROM dh_governance_meta_column c JOIN scoped_tables t ON t.id = c.table_id
                    WHERE c.deleted = 0 AND c.object_status != 3
                </if>
            ), hits AS (
                SELECT o.*,
                <choose>
                    <when test="keyword != null">
                        CASE
                            WHEN strpos(lower(o.object_name), lower(#{keyword})) > 0 THEN '名称'
                            WHEN strpos(lower(o.business_name), lower(#{keyword})) > 0 THEN '业务名称'
                            WHEN strpos(lower(o.custom_comment), lower(#{keyword})) > 0 THEN '平台注释'
                            WHEN strpos(lower(o.source_comment), lower(#{keyword})) > 0 THEN '源注释'
                        END
                    </when>
                    <otherwise>'表'</otherwise>
                </choose> AS hit_field
                FROM objects o
            )
            SELECT h.object_type, h.object_id, h.table_id, d.db_name, t.table_name,
                   CASE WHEN h.object_type = 3 THEN h.object_name END AS column_name,
                   h.business_name, COALESCE(NULLIF(TRIM(h.custom_comment), ''), h.source_comment) AS comment,
                   h.hit_field, t.struct_version, t.publish_status, d.source_system_name
            FROM hits h JOIN scoped_tables t ON t.id = h.table_id
            LEFT JOIN dh_governance_meta_db d ON d.id = t.db_id AND d.deleted = 0
            WHERE h.hit_field IS NOT NULL
            ORDER BY h.table_id DESC, h.object_type, h.object_id DESC
            </script>
            """)
    IPage<MetaSearchHitVO> selectSearchHits(IPage<MetaSearchHitVO> page, @Param("req") MetaSearchReqVO req,
                                            @Param("keyword") String keyword);

}
