package cn.iocoder.yudao.module.governance.service.quality;

import cn.hutool.core.util.StrUtil;
import cn.iocoder.yudao.framework.common.pojo.PageResult;
import cn.iocoder.yudao.framework.common.util.object.BeanUtils;
import cn.iocoder.yudao.framework.mybatis.core.query.LambdaQueryWrapperX;
import cn.iocoder.yudao.module.governance.controller.admin.quality.vo.orgscore.QualityOrgScorePageReqVO;
import cn.iocoder.yudao.module.governance.controller.admin.quality.vo.orgscore.QualityOrgScoreRespVO;
import cn.iocoder.yudao.module.governance.dal.dataobject.quality.*;
import cn.iocoder.yudao.module.governance.dal.mysql.quality.*;
import jakarta.annotation.Resource;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.validation.annotation.Validated;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.YearMonth;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.*;
import java.util.stream.Collectors;

import static cn.iocoder.yudao.framework.common.exception.util.ServiceExceptionUtil.exception;
import static cn.iocoder.yudao.framework.common.exception.util.ServiceExceptionUtil.invalidParamException;
import static cn.iocoder.yudao.module.governance.enums.ErrorCodeConstants.QUALITY_RULE_SET_NOT_EXISTS;

/**
 * 数据治理-数据质量-机构评分 Service 实现
 *
 * <p>评分口径：周期内该规则集下检测任务的规则执行结果，按机构（问题数据的 org_id，
 * 无机构维度时归入「全部机构」）聚合——规则在该机构下无未通过记录即视为达标，
 * 得分率 = 达标规则数 / 总规则数 × 100，按得分率排名
 *
 * @author Li
 */
@Service
@Validated
public class QualityOrgScoreServiceImpl implements QualityOrgScoreService {

    private static final DateTimeFormatter PERIOD_FORMAT = DateTimeFormatter.ofPattern("uuuuMM");

    /** 无机构维度时的合计行 */
    private static final long ORG_ALL = 0L;

    @Resource
    private QualityOrgScoreMapper orgScoreMapper;

    @Resource
    private QualityRuleSetMapper ruleSetMapper;

    @Resource
    private QualityRuleSetItemMapper ruleSetItemMapper;

    @Resource
    private QualityTaskMapper taskMapper;

    @Resource
    private QualityAuditLogMapper auditLogMapper;

    @Resource
    private QualityIssueDataMapper issueDataMapper;

    /**
     * 获得机构评分分页。
     */
    @Override
    public PageResult<QualityOrgScoreRespVO> getOrgScorePage(QualityOrgScorePageReqVO pageReqVO) {
        PageResult<QualityOrgScoreDO> pageResult = orgScoreMapper.selectPage(pageReqVO);
        PageResult<QualityOrgScoreRespVO> result = BeanUtils.toBean(pageResult, QualityOrgScoreRespVO.class);
        List<Long> ruleSetIds = result.getList().stream()
                .map(QualityOrgScoreRespVO::getRuleSetId).filter(Objects::nonNull).distinct().toList();
        if (!ruleSetIds.isEmpty()) {
            Map<Long, String> nameMap = ruleSetMapper.selectBatchIds(ruleSetIds).stream()
                    .collect(Collectors.toMap(QualityRuleSetDO::getId, QualityRuleSetDO::getSetName));
            result.getList().forEach(vo -> vo.setRuleSetName(nameMap.get(vo.getRuleSetId())));
        }
        return result;
    }

    /**
     * 计算评分：依赖所选日期范围内该规则集下检测任务的已执行结果记录，
     *  按机构聚合达标率并排名（先删后插，同规则集同周期可重复计算）
     *
     *  @return 生成的评分记录数
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public int calculateScore(Long ruleSetId, String periodStart, String periodEnd) {
        LocalDateTime rangeStart;
        LocalDateTime rangeEnd;
        try {
            rangeStart = YearMonth.parse(periodStart, PERIOD_FORMAT).atDay(1).atStartOfDay();
            rangeEnd = YearMonth.parse(periodEnd, PERIOD_FORMAT).plusMonths(1).atDay(1).atStartOfDay();
        } catch (DateTimeParseException invalid) {
            throw invalidParamException("评分周期须为有效的六位年月，例如 202612");
        }
        if (!rangeStart.isBefore(rangeEnd)) {
            throw invalidParamException("开始周期不能晚于结束周期");
        }
        // 同一规则集的并发重算串行替换结果，空样本也必须清除旧评分。
        if (ruleSetMapper.selectForUpdate(ruleSetId) == null) {
            throw exception(QUALITY_RULE_SET_NOT_EXISTS);
        }
        orgScoreMapper.deleteByRuleSetAndPeriod(ruleSetId, periodStart, periodEnd);
        Set<Long> ruleIds = ruleSetItemMapper.selectListByRuleSetId(ruleSetId).stream()
                .map(QualityRuleSetItemDO::getRuleId).collect(Collectors.toSet());
        // 该规则集下任务在周期内的检测结果
        List<Long> taskIds = taskMapper.selectList(new LambdaQueryWrapperX<QualityTaskDO>()
                        .eq(QualityTaskDO::getRuleSetId, ruleSetId)).stream()
                .map(QualityTaskDO::getId).toList();
        if (taskIds.isEmpty() || ruleIds.isEmpty()) {
            return 0;
        }
        List<QualityAuditLogDO> auditLogs = auditLogMapper.selectList(
                new LambdaQueryWrapperX<QualityAuditLogDO>()
                        .in(QualityAuditLogDO::getTaskId, taskIds)
                        .ge(QualityAuditLogDO::getCheckTime, rangeStart)
                        .lt(QualityAuditLogDO::getCheckTime, rangeEnd));
        if (auditLogs.isEmpty()) {
            return 0;
        }
        // 机构维度来自问题数据留存；未按机构拆分的检测结果归入「全部机构」合计行
        List<QualityIssueDataDO> issues = issueDataMapper.selectList(
                new LambdaQueryWrapperX<QualityIssueDataDO>()
                        .in(QualityIssueDataDO::getTaskId, taskIds)
                        .ge(QualityIssueDataDO::getCheckTime, rangeStart)
                        .lt(QualityIssueDataDO::getCheckTime, rangeEnd));
        Set<Long> executed = auditLogs.stream()
                .filter(log -> QualityAuditLogDO.RESULT_PASS.equals(log.getResultType())
                        || QualityAuditLogDO.RESULT_FAIL.equals(log.getResultType()))
                .map(QualityAuditLogDO::getRuleId).filter(ruleIds::contains).collect(Collectors.toSet());
        if (executed.isEmpty()) {
            return 0;
        }
        record Organization(Long id, String code) {}
        Organization aggregate = new Organization(ORG_ALL, "ALL");
        Map<Organization, Set<Long>> failedByOrg = new LinkedHashMap<>();
        failedByOrg.put(aggregate, auditLogs.stream()
                .filter(log -> QualityAuditLogDO.RESULT_FAIL.equals(log.getResultType()))
                .map(QualityAuditLogDO::getRuleId).filter(executed::contains).collect(Collectors.toSet()));
        for (QualityIssueDataDO issue : issues) {
            if (!executed.contains(issue.getRuleId()) || !QualityIssueDataDO.SCOPE_ORG.equals(issue.getStatScope())) {
                continue;
            }
            String code = StrUtil.trimToNull(issue.getRegionCode());
            if (code == null && issue.getOrgId() == null) {
                continue;
            }
            Organization organization = new Organization(issue.getOrgId(),
                    code != null ? code : issue.getOrgId().toString());
            failedByOrg.computeIfAbsent(organization, ignored -> new HashSet<>()).add(issue.getRuleId());
        }
        List<QualityOrgScoreDO> scores = new ArrayList<>();
        long executedCount = executed.size();
        failedByOrg.forEach((org, failed) -> {
            long passCount = executedCount - failed.size();
            BigDecimal scoreRate = BigDecimal.valueOf(passCount * 100)
                    .divide(BigDecimal.valueOf(executedCount), 2, RoundingMode.HALF_UP);
            scores.add(QualityOrgScoreDO.builder()
                    .ruleSetId(ruleSetId)
                    .periodStart(periodStart).periodEnd(periodEnd)
                    .orgId(Objects.requireNonNullElse(org.id(), ORG_ALL))
                    .orgName(org.equals(aggregate) ? "全部机构" : "机构-" + org.code())
                    .orgCode(org.code())
                    .scoreRate(scoreRate)
                    .passRuleCount(passCount)
                    .totalRuleCount(executedCount)
                    .build());
        });
        // 按得分率排名
        scores.sort(Comparator.comparing(QualityOrgScoreDO::getScoreRate).reversed());
        for (int i = 0; i < scores.size(); i++) {
            scores.get(i).setRegionRank(i + 1);
        }
        orgScoreMapper.insertBatch(scores);
        return scores.size();
    }

}
