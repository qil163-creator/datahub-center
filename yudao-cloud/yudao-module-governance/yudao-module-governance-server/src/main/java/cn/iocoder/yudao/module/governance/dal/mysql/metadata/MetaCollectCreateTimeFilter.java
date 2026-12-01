package cn.iocoder.yudao.module.governance.dal.mysql.metadata;

import cn.iocoder.yudao.framework.common.util.collection.ArrayUtils;
import cn.iocoder.yudao.framework.mybatis.core.query.LambdaQueryWrapperX;
import com.baomidou.mybatisplus.core.toolkit.support.SFunction;

import java.time.LocalDateTime;
import java.time.LocalTime;

/** 采集任务和实例的日期选择器沿用创建时间参数，以两个零点表示首尾自然日。 */
final class MetaCollectCreateTimeFilter {

    private MetaCollectCreateTimeFilter() {
    }

    static <T> void apply(LambdaQueryWrapperX<T> query, SFunction<T, LocalDateTime> column,
            LocalDateTime[] range, Boolean byDay) {
        LocalDateTime start = ArrayUtils.get(range, 0);
        LocalDateTime end = ArrayUtils.get(range, 1);
        boolean legacyDays = byDay == null && start != null && end != null
                && start.toLocalTime().equals(LocalTime.MIDNIGHT) && end.toLocalTime().equals(LocalTime.MIDNIGHT);
        if (Boolean.TRUE.equals(byDay) || legacyDays) {
            if (start != null) {
                query.ge(column, start.toLocalDate().atStartOfDay());
            }
            if (end != null) {
                query.lt(column, end.toLocalDate().plusDays(1).atStartOfDay());
            }
        } else {
            query.betweenIfPresent(column, start, end);
        }
    }

}
