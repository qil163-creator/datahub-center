package cn.iocoder.yudao.module.governance.service.quality;

import cn.iocoder.yudao.module.governance.dal.dataobject.quality.QualityAuditLogDO;
import cn.iocoder.yudao.module.governance.dal.dataobject.quality.QualityRuleSetItemDO;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import static cn.iocoder.yudao.framework.common.exception.util.ServiceExceptionUtil.invalidParamException;

/** 规则集在一个实例或统计周期的实测规则及权重。每条规则只占一份权重。 */
record QualityRuleSetScore(Map<Long, BigDecimal> measuredWeights, Set<Long> failed, BigDecimal totalWeight) {

    static Map<Long, BigDecimal> weights(List<QualityRuleSetItemDO> items) {
        Map<Long, BigDecimal> weights = new LinkedHashMap<>();
        for (QualityRuleSetItemDO item : items) {
            BigDecimal weight = Objects.requireNonNullElse(item.getWeight(), BigDecimal.ONE);
            BigDecimal previous = weights.putIfAbsent(item.getRuleId(), weight);
            if (weight.signum() < 0 || previous != null && weight.compareTo(previous) != 0) {
                throw invalidParamException("规则 " + item.getRuleId() + " 的权重为负或存在冲突，请先修正规则集");
            }
        }
        return weights;
    }

    static QualityRuleSetScore measure(Map<Long, BigDecimal> weights, List<QualityAuditLogDO> logs) {
        Map<Long, BigDecimal> measured = new HashMap<>();
        Set<Long> failed = new HashSet<>();
        for (QualityAuditLogDO log : logs) {
            Long id = log.getRuleId();
            BigDecimal weight = weights.get(id);
            if (weight == null) {
                continue;
            }
            if (QualityAuditLogDO.RESULT_FAIL.equals(log.getResultType())) {
                failed.add(id);
            } else if (!QualityAuditLogDO.RESULT_PASS.equals(log.getResultType())) {
                continue;
            }
            measured.put(id, weight);
        }
        BigDecimal total = measured.values().stream().reduce(BigDecimal.ZERO, BigDecimal::add);
        return new QualityRuleSetScore(measured, failed, total);
    }

    BigDecimal score(Set<Long> failedRuleIds) {
        if (totalWeight.signum() == 0) {
            return null;
        }
        BigDecimal failedWeight = failedRuleIds.stream().map(measuredWeights::get).reduce(BigDecimal.ZERO, BigDecimal::add);
        return totalWeight.subtract(failedWeight).movePointRight(2).divide(totalWeight, 2, RoundingMode.HALF_UP);
    }

}
