package cn.iocoder.yudao.module.governance.service.quality;

import cn.iocoder.yudao.module.governance.controller.admin.quality.vo.brief.QualityBriefGenerateReqVO;
import cn.iocoder.yudao.module.governance.dal.dataobject.quality.QualityBriefDO;
import cn.iocoder.yudao.module.governance.dal.dataobject.quality.QualityBriefParagraphDO;
import cn.iocoder.yudao.module.governance.dal.dataobject.quality.QualityBriefTemplateDO;
import cn.iocoder.yudao.module.governance.dal.dataobject.quality.QualityOrgScoreDO;
import cn.iocoder.yudao.module.governance.dal.mysql.quality.QualityBriefMapper;
import cn.iocoder.yudao.module.governance.dal.mysql.quality.QualityBriefParagraphMapper;
import cn.iocoder.yudao.module.governance.dal.mysql.quality.QualityBriefTemplateMapper;
import cn.iocoder.yudao.module.governance.dal.mysql.quality.QualityOrgScoreMapper;
import cn.iocoder.yudao.module.governance.dal.mysql.quality.QualityReportLogMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class QualityBriefGenerationTest {

    @Mock private QualityBriefMapper briefs;
    @Mock private QualityBriefTemplateMapper templates;
    @Mock private QualityBriefParagraphMapper paragraphs;
    @Mock private QualityOrgScoreMapper scores;
    @Mock private QualityReportLogMapper logs;
    @Mock private TransactionTemplate transaction;
    @InjectMocks private QualityBriefServiceImpl service;

    @Test
    void missingPreviousPeriodIsReportedAsUnavailable() {
        List<QualityOrgScoreDO> current = List.of(score("ALL", 50));
        assertThat(generate(current, List.of())).contains("暂无可比评分");
    }

    @Test
    void trendUsesInstitutionRowsFromBothPeriods() {
        List<QualityOrgScoreDO> current = List.of(score("ALL", 20), score("A", 70));
        List<QualityOrgScoreDO> previous = List.of(score("ALL", 10), score("A", 70));
        assertThat(generate(current, previous)).contains("与上期持平");
    }

    private String generate(List<QualityOrgScoreDO> current, List<QualityOrgScoreDO> previous) {
        var request = new QualityBriefGenerateReqVO();
        request.setTemplateId(1L);
        request.setAssessStart("202612");
        request.setAssessEnd("202612");
        request.setBriefTitle("简报趋势测试");
        when(templates.selectById(1L)).thenReturn(QualityBriefTemplateDO.builder().id(1L).status(0).build());
        when(paragraphs.selectListByTemplateId(1L)).thenReturn(List.of(
                QualityBriefParagraphDO.builder().paraType("TEXT").contentText("${trend}").build()));
        when(scores.selectList(any())).thenReturn(current).thenReturn(previous);
        when(transaction.execute(any())).thenAnswer(call -> call.<TransactionCallback<?>>getArgument(0)
                .doInTransaction(null));
        service.generateBrief(request);
        var written = ArgumentCaptor.forClass(QualityBriefDO.class);
        verify(briefs).insert(written.capture());
        return written.getValue().getBriefContent();
    }

    private QualityOrgScoreDO score(String code, int rate) {
        return QualityOrgScoreDO.builder().ruleSetId(1L).orgCode(code).orgName(code)
                .scoreRate(BigDecimal.valueOf(rate)).build();
    }
}
