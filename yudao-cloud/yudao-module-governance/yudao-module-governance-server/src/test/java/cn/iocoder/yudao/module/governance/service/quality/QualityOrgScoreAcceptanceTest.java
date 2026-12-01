package cn.iocoder.yudao.module.governance.service.quality;

import cn.iocoder.yudao.module.governance.dal.dataobject.quality.QualityAuditLogDO;
import cn.iocoder.yudao.module.governance.dal.dataobject.quality.QualityIssueDataDO;
import cn.iocoder.yudao.module.governance.dal.dataobject.quality.QualityOrgScoreDO;
import cn.iocoder.yudao.module.governance.dal.dataobject.quality.QualityRuleSetDO;
import cn.iocoder.yudao.module.governance.dal.dataobject.quality.QualityRuleSetItemDO;
import cn.iocoder.yudao.module.governance.dal.dataobject.quality.QualityTaskDO;
import cn.iocoder.yudao.module.governance.dal.mysql.quality.QualityAuditLogMapper;
import cn.iocoder.yudao.module.governance.dal.mysql.quality.QualityIssueDataMapper;
import cn.iocoder.yudao.module.governance.dal.mysql.quality.QualityOrgScoreMapper;
import cn.iocoder.yudao.module.governance.dal.mysql.quality.QualityRuleSetItemMapper;
import cn.iocoder.yudao.module.governance.dal.mysql.quality.QualityRuleSetMapper;
import cn.iocoder.yudao.module.governance.dal.mysql.quality.QualityTaskMapper;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.groups.Tuple.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class QualityOrgScoreAcceptanceTest {

    @Mock private QualityOrgScoreMapper orgScoreMapper;
    @Mock private QualityRuleSetMapper ruleSetMapper;
    @Mock private QualityRuleSetItemMapper ruleSetItemMapper;
    @Mock private QualityTaskMapper taskMapper;
    @Mock private QualityAuditLogMapper auditLogMapper;
    @Mock private QualityIssueDataMapper issueDataMapper;
    @InjectMocks private QualityOrgScoreServiceImpl service;

    @BeforeEach
    void initTableInfo() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), "org-score"),
                QualityAuditLogDO.class);
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), "org-task"),
                QualityTaskDO.class);
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), "org-issue"),
                cn.iocoder.yudao.module.governance.dal.dataobject.quality.QualityIssueDataDO.class);
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), "org-score-do"),
                cn.iocoder.yudao.module.governance.dal.dataobject.quality.QualityOrgScoreDO.class);
    }

    @Test
    void t30UnrunAndErrorAreNotDefaultFullScore() {
        when(ruleSetMapper.selectForUpdate(1L)).thenReturn(QualityRuleSetDO.builder().id(1L).build());
        when(ruleSetItemMapper.selectListByRuleSetId(1L)).thenReturn(List.of(
                QualityRuleSetItemDO.builder().ruleId(10L).build(),
                QualityRuleSetItemDO.builder().ruleId(11L).build()));
        when(taskMapper.selectList(any())).thenReturn(List.of(QualityTaskDO.builder().id(2L).build()));
        when(auditLogMapper.selectList(any())).thenReturn(List.of(
                QualityAuditLogDO.builder().ruleId(10L).resultType(QualityAuditLogDO.RESULT_ERROR).build()));
        when(issueDataMapper.selectList(any())).thenReturn(List.of());

        int written = service.calculateScore(1L, "202601", "202601");
        assertThat(written).isEqualTo(0);
        verify(orgScoreMapper).deleteByRuleSetAndPeriod(1L, "202601", "202601");
        verify(orgScoreMapper, org.mockito.Mockito.never()).insertBatch(any());
    }

    @Test
    void recalculatingAnEmptySetClearsPreviousScores() {
        when(ruleSetMapper.selectForUpdate(1L)).thenReturn(QualityRuleSetDO.builder().id(1L).build());
        assertThat(service.calculateScore(1L, "202601", "202601")).isZero();
        verify(orgScoreMapper).deleteByRuleSetAndPeriod(1L, "202601", "202601");
    }

    @Test
    void t30PassRateUsesExecutedPassFailDenominator() {
        when(ruleSetMapper.selectForUpdate(1L)).thenReturn(QualityRuleSetDO.builder().id(1L).build());
        when(ruleSetItemMapper.selectListByRuleSetId(1L)).thenReturn(List.of(
                QualityRuleSetItemDO.builder().ruleId(10L).build(),
                QualityRuleSetItemDO.builder().ruleId(11L).build()));
        when(taskMapper.selectList(any())).thenReturn(List.of(QualityTaskDO.builder().id(2L).build()));
        when(auditLogMapper.selectList(any())).thenReturn(List.of(
                QualityAuditLogDO.builder().ruleId(10L).resultType(QualityAuditLogDO.RESULT_PASS).build(),
                QualityAuditLogDO.builder().ruleId(11L).resultType(QualityAuditLogDO.RESULT_FAIL).build()));
        when(issueDataMapper.selectList(any())).thenReturn(List.of(
                cn.iocoder.yudao.module.governance.dal.dataobject.quality.QualityIssueDataDO.builder()
                        .regionCode("999999999999999999999").statScope("ORG").ruleId(11L).build()));

        service.calculateScore(1L, "202601", "202601");
        ArgumentCaptor<java.util.List> captor = ArgumentCaptor.forClass(java.util.List.class);
        verify(orgScoreMapper).insertBatch(captor.capture());
        assertThat(captor.getValue()).hasSize(2);
        assertThat(captor.getValue().get(1)).extracting("orgCode").isEqualTo("999999999999999999999");
        Object first = captor.getValue().getFirst();
        assertThat(first).extracting("scoreRate").isEqualTo(new BigDecimal("50.00"));
        assertThat(first).extracting("totalRuleCount").isEqualTo(2L);
    }

    @Test
    void usesDecimalWeightsOncePerExecutedRuleForTheAggregateAndEachOrganization() {
        when(ruleSetMapper.selectForUpdate(1L)).thenReturn(QualityRuleSetDO.builder().id(1L).build());
        when(ruleSetItemMapper.selectListByRuleSetId(1L)).thenReturn(List.of(
                item(10, "0.01"), item(11, "0.02"), item(12, "0.00"), item(13, "900.00")));
        when(taskMapper.selectList(any())).thenReturn(List.of(QualityTaskDO.builder().id(2L).build()));
        when(auditLogMapper.selectList(any())).thenReturn(List.of(
                result(10, "PASS"), result(10, "FAIL"), result(11, "FAIL"), result(11, "FAIL"),
                result(12, "PASS"), result(13, "ERROR")));
        when(issueDataMapper.selectList(any())).thenReturn(List.of(
                QualityIssueDataDO.builder().statScope("ORG").orgId(101L).ruleId(11L).build(),
                QualityIssueDataDO.builder().statScope("ORG").orgId(102L).ruleId(10L).build()));

        assertThat(service.calculateScore(1L, "202601", "202601")).isEqualTo(3);
        ArgumentCaptor<List<QualityOrgScoreDO>> scores = ArgumentCaptor.captor();
        verify(orgScoreMapper).insertBatch(scores.capture());
        assertThat(scores.getValue()).extracting(QualityOrgScoreDO::getOrgCode,
                QualityOrgScoreDO::getScoreRate, QualityOrgScoreDO::getPassRuleCount, QualityOrgScoreDO::getTotalRuleCount)
                .containsExactly(tuple("102", new BigDecimal("66.67"), 2L, 3L),
                        tuple("101", new BigDecimal("33.33"), 2L, 3L),
                        tuple("ALL", new BigDecimal("0.00"), 1L, 3L));
    }

    @Test
    void clearsPreviousScoresWhenOnlyZeroWeightRulesHaveBeenMeasured() {
        when(ruleSetMapper.selectForUpdate(1L)).thenReturn(QualityRuleSetDO.builder().id(1L).build());
        when(ruleSetItemMapper.selectListByRuleSetId(1L)).thenReturn(List.of(item(10, "0.00"), item(11, "1.00")));
        when(taskMapper.selectList(any())).thenReturn(List.of(QualityTaskDO.builder().id(2L).build()));
        when(auditLogMapper.selectList(any())).thenReturn(List.of(result(10, "PASS"), result(11, "ERROR")));

        assertThat(service.calculateScore(1L, "202601", "202601")).isZero();
        verify(orgScoreMapper).deleteByRuleSetAndPeriod(1L, "202601", "202601");
        verify(orgScoreMapper, org.mockito.Mockito.never()).insertBatch(any());
    }

    private static QualityAuditLogDO result(long ruleId, String outcome) {
        return QualityAuditLogDO.builder().ruleId(ruleId).resultType(outcome).build();
    }

    private static QualityRuleSetItemDO item(long ruleId, String weight) {
        return QualityRuleSetItemDO.builder().ruleId(ruleId).weight(new BigDecimal(weight)).build();
    }
}
