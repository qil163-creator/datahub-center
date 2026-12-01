package cn.iocoder.yudao.module.asset.dal.mysql.dataexport;

import cn.iocoder.yudao.framework.common.pojo.PageParam;
import cn.iocoder.yudao.framework.common.pojo.PageResult;
import cn.iocoder.yudao.framework.mybatis.core.mapper.BaseMapperX;
import cn.iocoder.yudao.framework.mybatis.core.query.LambdaQueryWrapperX;
import cn.iocoder.yudao.module.asset.dal.dataobject.dataexport.DataExportRequestDO;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import org.apache.ibatis.annotations.Mapper;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 导出申请 Mapper。按当前状态、流程绑定或领取时间保护状态迁移。
 */
@Mapper
public interface DataExportRequestMapper extends BaseMapperX<DataExportRequestDO> {

    /**
     * 本人的申请分页。
     */
    default PageResult<DataExportRequestDO> selectMyPage(Long userId, PageParam page) {
        return selectPage(page, new LambdaQueryWrapperX<DataExportRequestDO>()
                .eq(DataExportRequestDO::getUserId, userId)
                .orderByDesc(DataExportRequestDO::getId));
    }

    /**
     * 记录流程实例编号（只在尚未记录时写入）。
     */
    default int bindProcess(Long id, String processInstanceId) {
        return update(null, new LambdaUpdateWrapper<DataExportRequestDO>()
                .set(DataExportRequestDO::getProcessInstanceId, processInstanceId)
                .setSql("revision = revision + 1")
                .eq(DataExportRequestDO::getId, id)
                .in(DataExportRequestDO::getStatus, DataExportRequestDO.STATUS_PENDING,
                        DataExportRequestDO.STATUS_CANCEL_PENDING)
                .isNull(DataExportRequestDO::getProcessInstanceId));
    }

    /**
     * BPM 明确拒绝发起；并发受理的撤回可以结束，但已有绑定由对账处理。
     */
    default int finishRejectedStart(Long id) {
        return update(null, new LambdaUpdateWrapper<DataExportRequestDO>()
                .setSql("status = CASE WHEN status = 'CANCEL_PENDING' THEN 'CANCELED' ELSE 'FAILED' END")
                .set(DataExportRequestDO::getResultReason, "审批流程未能发起")
                .set(DataExportRequestDO::getCancelRetryAt, null)
                .setSql("revision = revision + 1")
                .eq(DataExportRequestDO::getId, id)
                .in(DataExportRequestDO::getStatus, DataExportRequestDO.STATUS_PENDING,
                        DataExportRequestDO.STATUS_CANCEL_PENDING)
                .isNull(DataExportRequestDO::getProcessInstanceId));
    }

    /** 从仍绑定该流程的原状态迁移。 */
    default int transitConfirmed(Long id, String instanceId, String from, String to, String resultReason,
                                 LocalDateTime approvedTime, LocalDateTime expireTime) {
        LambdaUpdateWrapper<DataExportRequestDO> update = new LambdaUpdateWrapper<DataExportRequestDO>()
                .set(DataExportRequestDO::getStatus, to)
                .set(DataExportRequestDO::getCancelRetryAt, null)
                .setSql("revision = revision + 1")
                .eq(DataExportRequestDO::getId, id)
                .eq(DataExportRequestDO::getProcessInstanceId, instanceId)
                .eq(DataExportRequestDO::getStatus, from);
        if (resultReason != null) {
            update.set(DataExportRequestDO::getResultReason, resultReason);
        }
        if (approvedTime != null) {
            update.set(DataExportRequestDO::getApprovedTime, approvedTime);
            update.set(DataExportRequestDO::getExpireTime, expireTime);
        }
        return update(null, update);
    }

    default int requestCancellation(Long id, Long userId, LocalDateTime now) {
        return update(null, new LambdaUpdateWrapper<DataExportRequestDO>()
                .set(DataExportRequestDO::getStatus, DataExportRequestDO.STATUS_CANCEL_PENDING)
                .set(DataExportRequestDO::getResultReason, "申请人已提交撤回")
                .set(DataExportRequestDO::getCancelRetryAt, now)
                .setSql("revision = revision + 1")
                .eq(DataExportRequestDO::getId, id)
                .eq(DataExportRequestDO::getUserId, userId)
                .eq(DataExportRequestDO::getStatus, DataExportRequestDO.STATUS_PENDING));
    }

    default List<DataExportRequestDO> selectDueCancellations(LocalDateTime now) {
        return selectList(new LambdaQueryWrapperX<DataExportRequestDO>()
                .select(DataExportRequestDO::getId)
                .eq(DataExportRequestDO::getStatus, DataExportRequestDO.STATUS_CANCEL_PENDING)
                .le(DataExportRequestDO::getCancelRetryAt, now)
                .orderByAsc(DataExportRequestDO::getCancelRetryAt, DataExportRequestDO::getId)
                .last("LIMIT 10"));
    }

    default int claimCancellation(Long id, LocalDateTime now, LocalDateTime retryAt) {
        return update(null, new LambdaUpdateWrapper<DataExportRequestDO>()
                .set(DataExportRequestDO::getCancelRetryAt, retryAt)
                .eq(DataExportRequestDO::getId, id)
                .eq(DataExportRequestDO::getStatus, DataExportRequestDO.STATUS_CANCEL_PENDING)
                .le(DataExportRequestDO::getCancelRetryAt, now));
    }

    /**
     * 一次性下载：只有已批准、未过期、修订号未变的申请可以标记为已下载。
     */
    default int markDownloaded(Long id, Integer expectedRevision, LocalDateTime now, int rows) {
        return update(null, new LambdaUpdateWrapper<DataExportRequestDO>()
                .set(DataExportRequestDO::getStatus, DataExportRequestDO.STATUS_DOWNLOADED)
                .set(DataExportRequestDO::getDownloadTime, now)
                .set(DataExportRequestDO::getDownloadRows, rows)
                .setSql("revision = revision + 1")
                .eq(DataExportRequestDO::getId, id)
                .eq(DataExportRequestDO::getStatus, DataExportRequestDO.STATUS_APPROVED)
                .eq(DataExportRequestDO::getRevision, expectedRevision)
                .gt(DataExportRequestDO::getExpireTime, now));
    }
}
