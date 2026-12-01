package cn.iocoder.yudao.module.governance.dal.mysql.statictask;

import cn.iocoder.yudao.framework.common.pojo.PageResult;
import cn.iocoder.yudao.framework.mybatis.core.mapper.BaseMapperX;
import cn.iocoder.yudao.framework.mybatis.core.query.LambdaQueryWrapperX;
import cn.iocoder.yudao.module.governance.controller.admin.statictask.vo.SafetyStaticTaskLogPageReqVO;
import cn.iocoder.yudao.module.governance.dal.dataobject.statictask.SafetyStaticTaskLogDO;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Update;

/**
 * 静态脱敏任务执行记录 Mapper
 *
 * @author Li
 */
@Mapper
public interface SafetyStaticTaskLogMapper extends BaseMapperX<SafetyStaticTaskLogDO> {

    /** 仅由取得跨实例执行锁的调度器标记上次异常退出的任务。 */
    @Update("UPDATE dh_governance_safety_static_task_log SET run_status = 4, "
            + "end_time = LOCALTIMESTAMP, error_info = '执行器中断，目标写入结果待核实，该时点不会自动重放' "
            + "WHERE task_id = #{taskId} AND scheduled_for IS NOT NULL AND run_status = 2 AND deleted = 0")
    int finishInterruptedSchedules(long taskId);

    /**
     * 查询静态脱敏任务日志分页。
     */
    default PageResult<SafetyStaticTaskLogDO> selectPage(SafetyStaticTaskLogPageReqVO reqVO) {
        return selectPage(reqVO, new LambdaQueryWrapperX<SafetyStaticTaskLogDO>()
                .eqIfPresent(SafetyStaticTaskLogDO::getTaskId, reqVO.getTaskId())
                .eqIfPresent(SafetyStaticTaskLogDO::getRunStatus, reqVO.getRunStatus())
                .orderByDesc(SafetyStaticTaskLogDO::getId));
    }

}
