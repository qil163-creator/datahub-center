package cn.iocoder.yudao.module.governance.dal.mysql.metadata;

import cn.iocoder.yudao.framework.common.pojo.PageResult;
import cn.iocoder.yudao.framework.mybatis.core.mapper.BaseMapperX;
import cn.iocoder.yudao.framework.mybatis.core.query.LambdaQueryWrapperX;
import cn.iocoder.yudao.module.governance.controller.admin.metadata.vo.collect.MetaCollectInstancePageReqVO;
import cn.iocoder.yudao.module.governance.dal.dataobject.metadata.MetaCollectInstanceDO;
import org.apache.ibatis.annotations.Mapper;

/**
 * 数据治理-元数据采集实例 Mapper
 *
 * @author Li
 */
@Mapper
public interface MetaCollectInstanceMapper extends BaseMapperX<MetaCollectInstanceDO> {

    /**
     * 锁定队列。
     */
    @org.apache.ibatis.annotations.Select("SELECT 1 FROM pg_advisory_xact_lock(1900002102)")
    Integer lockQueue();

    /** 按实例已提交的版本快照结算表与字段差异，表级待删除事件没有新快照。 */
    @org.apache.ibatis.annotations.Select("""
            WITH changes AS (
                SELECT table_id, version_to, object_type, change_type
                FROM dh_governance_meta_change WHERE instance_id = #{id} AND deleted = 0
            ), versions AS (
                SELECT table_id, version_to, bool_or(object_type = 2 AND change_type = 1) AS added
                FROM changes
                WHERE table_id IS NOT NULL AND version_to IS NOT NULL
                  AND NOT (object_type = 2 AND change_type = 3)
                GROUP BY table_id, version_to
            )
            SELECT count(*) FILTER (WHERE v.added) AS table_add,
                   count(*) FILTER (WHERE NOT v.added) AS table_update,
                   (SELECT count(*) FROM changes WHERE object_type = 2 AND change_type = 3) AS table_delete,
                   coalesce(sum((s.change_summary->>'colAdd')::integer), 0) AS column_add,
                   coalesce(sum((s.change_summary->>'colUpdate')::integer), 0) AS column_update,
                   coalesce(sum((s.change_summary->>'colDelete')::integer), 0) AS column_delete
            FROM versions v JOIN dh_governance_meta_table_snapshot s
              ON s.table_id = v.table_id AND s.struct_version = v.version_to
             AND s.instance_id = #{id} AND s.deleted = 0
            """)
    MetaCollectInstanceDO selectStructureStatistics(@org.apache.ibatis.annotations.Param("id") Long id);

    /**
     * 按指定条件读取并锁定元数据采集实例记录，供事务内一致性校验或修改使用。
     */
    @org.apache.ibatis.annotations.Select("SELECT * FROM dh_governance_meta_collect_instance WHERE id=#{id} AND deleted=0 FOR UPDATE")
    MetaCollectInstanceDO lockInstance(@org.apache.ibatis.annotations.Param("id") Long id);

    /**
     * 按业务条件更新元数据采集实例的续期状态或数据，返回受影响行数。
     */
    @org.apache.ibatis.annotations.Update("UPDATE dh_governance_meta_collect_instance SET lease_until=CURRENT_TIMESTAMP + INTERVAL '5 minutes' WHERE id=#{id} AND execution_token=#{token} AND status=1 AND deleted=0 AND lease_until>CURRENT_TIMESTAMP")
    int renew(@org.apache.ibatis.annotations.Param("id") Long id,
            @org.apache.ibatis.annotations.Param("token") String token);

    /**
     * 查询元数据采集实例分页。
     */
    default PageResult<MetaCollectInstanceDO> selectPage(MetaCollectInstancePageReqVO reqVO) {
        var query = new LambdaQueryWrapperX<MetaCollectInstanceDO>()
                .eqIfPresent(MetaCollectInstanceDO::getTaskId, reqVO.getTaskId())
                .likeIfPresent(MetaCollectInstanceDO::getTaskName, reqVO.getName())
                .eqIfPresent(MetaCollectInstanceDO::getDatasourceId, reqVO.getDatasourceId())
                .eqIfPresent(MetaCollectInstanceDO::getSourceSystemId, reqVO.getSourceSystemId())
                .eqIfPresent(MetaCollectInstanceDO::getCollectType, reqVO.getCollectType())
                .betweenIfPresent(MetaCollectInstanceDO::getStartTime, reqVO.getStartTime())
                .eqIfPresent(MetaCollectInstanceDO::getStatus, reqVO.getStatus())
                .eqIfPresent(MetaCollectInstanceDO::getTriggerType, reqVO.getTriggerType())
                .orderByDesc(MetaCollectInstanceDO::getId);
        MetaCollectCreateTimeFilter.apply(query, MetaCollectInstanceDO::getCreateTime, reqVO.getCreateTime(), reqVO.getCreateTimeByDay());
        return selectPage(reqVO, query);
    }

    /**
     * 查询任务是否存在运行中的实例（进程内防并发之外的数据库级兜底）
     */
    default MetaCollectInstanceDO selectRunningByTaskId(Long taskId) {
        return selectOne(new LambdaQueryWrapperX<MetaCollectInstanceDO>()
                .eq(MetaCollectInstanceDO::getTaskId, taskId)
                .eq(MetaCollectInstanceDO::getStatus, MetaCollectInstanceDO.STATUS_RUNNING)
                .last("LIMIT 1"));
    }

}
