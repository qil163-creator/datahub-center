package cn.iocoder.yudao.module.governance.dal.mysql.identify;

import cn.iocoder.yudao.framework.common.pojo.PageResult;
import cn.iocoder.yudao.framework.mybatis.core.mapper.BaseMapperX;
import cn.iocoder.yudao.framework.mybatis.core.query.LambdaQueryWrapperX;
import cn.iocoder.yudao.module.governance.controller.admin.identify.vo.SafetyScanRunPageReqVO;
import cn.iocoder.yudao.module.governance.dal.dataobject.identify.SafetyScanRunDO;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Update;

/**
 * 敏感数据扫描执行记录 Mapper
 *
 * @author Li
 */
@Mapper
public interface SafetyScanRunMapper extends BaseMapperX<SafetyScanRunDO> {

    /**
     * 查询安全扫描运行分页。
     */
    default PageResult<SafetyScanRunDO> selectPage(SafetyScanRunPageReqVO reqVO) {
        return selectPage(reqVO, new LambdaQueryWrapperX<SafetyScanRunDO>()
                .eqIfPresent(SafetyScanRunDO::getDatabaseId, reqVO.getDatabaseId())
                .eqIfPresent(SafetyScanRunDO::getRunStatus, reqVO.getRunStatus())
                .orderByDesc(SafetyScanRunDO::getId));
    }

    /** 时钟判断与续租都使用数据库时间；服务重启后可接管已过期扫描。 */
    @Update("UPDATE dh_governance_safety_scan_run SET run_status=4, end_time=CURRENT_TIMESTAMP, "
            + "update_time=CURRENT_TIMESTAMP, error_info='执行心跳中断，请重新提交扫描' "
            + "WHERE deleted=0 AND run_status=2 AND update_time < CURRENT_TIMESTAMP - INTERVAL '5 minutes'")
    int expireInterrupted();

    @Update("UPDATE dh_governance_safety_scan_run SET update_time=CURRENT_TIMESTAMP WHERE deleted=0 AND run_status=2 AND id=#{id}")
    int heartbeat(Long id);

    default int finish(SafetyScanRunDO result) {
        return update(result, new LambdaQueryWrapperX<SafetyScanRunDO>().eq(SafetyScanRunDO::getId, result.getId())
                .eq(SafetyScanRunDO::getRunStatus, SafetyScanRunDO.RUN_STATUS_RUNNING));
    }
}
