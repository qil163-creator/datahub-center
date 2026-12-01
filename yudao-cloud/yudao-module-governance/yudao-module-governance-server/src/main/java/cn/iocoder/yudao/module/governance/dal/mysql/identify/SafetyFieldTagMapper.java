package cn.iocoder.yudao.module.governance.dal.mysql.identify;

import cn.iocoder.yudao.framework.common.pojo.PageResult;
import cn.iocoder.yudao.framework.mybatis.core.mapper.BaseMapperX;
import cn.iocoder.yudao.framework.mybatis.core.query.LambdaQueryWrapperX;
import cn.iocoder.yudao.module.governance.controller.admin.identify.vo.SafetyFieldTagPageReqVO;
import cn.iocoder.yudao.module.governance.dal.dataobject.identify.SafetyFieldTagDO;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;

import java.util.List;
import java.util.Map;

/**
 * 敏感字段打标 Mapper
 *
 * @author Li
 */
@Mapper
public interface SafetyFieldTagMapper extends BaseMapperX<SafetyFieldTagDO> {

    /**
     * 查询安全字段标签分页。
     */
    default PageResult<SafetyFieldTagDO> selectPage(SafetyFieldTagPageReqVO reqVO) {
        return selectPage(reqVO, new LambdaQueryWrapperX<SafetyFieldTagDO>()
                .eqIfPresent(SafetyFieldTagDO::getDatabaseId, reqVO.getDatabaseId())
                .likeIfPresent(SafetyFieldTagDO::getTableName, reqVO.getTableName())
                .likeIfPresent(SafetyFieldTagDO::getColumnName, reqVO.getColumnName())
                .eqIfPresent(SafetyFieldTagDO::getCategoryId, reqVO.getCategoryId())
                .eqIfPresent(SafetyFieldTagDO::getTagStatus, reqVO.getTagStatus())
                .eqIfPresent(SafetyFieldTagDO::getSource, reqVO.getSource())
                .eqIfPresent(SafetyFieldTagDO::getScanRunId, reqVO.getScanRunId())
                .orderByDesc(SafetyFieldTagDO::getId));
    }

    /** 锁住仍在执行的扫描记录后才能写命中，避免过期工作线程继续写入。 */
    @Insert("""
            INSERT INTO dh_governance_safety_field_tag(database_id, schema_name, table_name, column_name,
                category_id, level_id, identify_rule_id, scan_run_id, source, tag_status, hit_desc)
            SELECT #{databaseId}, #{schemaName}, #{tableName}, #{columnName}, #{categoryId}, #{levelId},
                #{identifyRuleId}, #{scanRunId}, #{source}, #{tagStatus}, #{hitDesc}
            FROM (SELECT id FROM dh_governance_safety_scan_run WHERE id=#{scanRunId}
                  AND run_status=2 AND deleted=0 FOR SHARE) AS active
            ON CONFLICT DO NOTHING
            """)
    int insertScanHit(SafetyFieldTagDO hit);

    /** 事务内依次锁定标签，避免并发确认与驳回覆盖彼此。 */
    default SafetyFieldTagDO lockById(Long id) {
        return selectOne(new LambdaQueryWrapperX<SafetyFieldTagDO>().eq(SafetyFieldTagDO::getId, id).last("FOR UPDATE"));
    }

    /**
     * 按字段查询安全字段标签。
     */
    default SafetyFieldTagDO selectByColumn(Long databaseId, String schema, String tableName, String columnName) {
        return selectOne(new LambdaQueryWrapperX<SafetyFieldTagDO>()
                .eq(SafetyFieldTagDO::getDatabaseId, databaseId)
                .and(q -> q.isNull(SafetyFieldTagDO::getSchemaName)
                        .or(schema != null).eq(schema != null, SafetyFieldTagDO::getSchemaName, schema))
                .eq(SafetyFieldTagDO::getTableName, tableName)
                .eq(SafetyFieldTagDO::getColumnName, columnName)
                .last("LIMIT 1"));
    }

    /**
     * 按状态查询安全字段标签数量。
     */
    default Long selectCountByStatus(String tagStatus) {
        return selectCount(SafetyFieldTagDO::getTagStatus, tagStatus);
    }

    /**
     * 已确认打标按分级分组统计
     */
    default List<Map<String, Object>> selectConfirmedGroupByLevel() {
        return selectMaps(new QueryWrapper<SafetyFieldTagDO>()
                .select("level_id AS levelId", "COUNT(*) AS cnt")
                .eq("tag_status", SafetyFieldTagDO.TAG_STATUS_CONFIRMED)
                .groupBy("level_id"));
    }

}
