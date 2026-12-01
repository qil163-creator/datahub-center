package cn.iocoder.yudao.module.governance.service.statictask;

import cn.iocoder.yudao.framework.common.exception.ServiceException;
import cn.iocoder.yudao.module.governance.controller.admin.statictask.vo.SafetyStaticTaskFieldRuleVO;
import cn.iocoder.yudao.module.governance.controller.admin.statictask.vo.SafetyStaticTaskSaveReqVO;
import cn.iocoder.yudao.module.governance.dal.dataobject.statictask.SafetyStaticTaskDO;
import cn.iocoder.yudao.module.governance.dal.mysql.statictask.SafetyStaticTaskMapper;
import jakarta.validation.Validation;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Collections;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class SafetyStaticTaskValidationTest {

    @Test
    void rejectsWholeDeletionWhenSelectionContainsOnlineTask() {
        var service = new SafetyStaticTaskServiceImpl();
        var mapper = mock(SafetyStaticTaskMapper.class);
        ReflectionTestUtils.setField(service, "taskMapper", mapper);
        ReflectionTestUtils.setField(service, "taskExecutor", mock(SafetyStaticTaskExecutor.class));
        when(mapper.selectOneForUpdate(any(), eq(1L))).thenReturn(
                SafetyStaticTaskDO.builder().id(1L).status(SafetyStaticTaskDO.STATUS_DISABLE).build());
        when(mapper.selectOneForUpdate(any(), eq(2L))).thenReturn(
                SafetyStaticTaskDO.builder().id(2L).status(SafetyStaticTaskDO.STATUS_ENABLE).build());

        assertThatThrownBy(() -> service.deleteTaskListByIds(List.of(1L, 2L)))
                .isInstanceOf(ServiceException.class).hasMessageContaining("上线的任务不能删除");
        verify(mapper, never()).deleteByIds(anyCollection());
    }

    @Test
    void rejectsNullAndIncompleteFieldRules() {
        var req = new SafetyStaticTaskSaveReqVO();
        req.setTaskName("测试");
        req.setSourceDatabaseId(1L);
        req.setSourceTableName("source");
        req.setTargetDatabaseId(2L);
        req.setTargetTableName("target");
        req.setWriteMode("APPEND");
        req.setStatus(0);
        try (var factory = Validation.buildDefaultValidatorFactory()) {
            var validator = factory.getValidator();
            req.setFieldRules(Collections.singletonList(null));
            assertThat(validator.validate(req)).anyMatch(v -> v.getMessage().equals("脱敏字段配置不能为空"));
            var fieldRule = new SafetyStaticTaskFieldRuleVO();
            req.setFieldRules(List.of(fieldRule));
            assertThat(validator.validate(req)).extracting(v -> v.getMessage())
                    .contains("脱敏字段名不能为空", "脱敏规则不能为空");
            fieldRule.setColumnName("phone");
            fieldRule.setRuleId(1L);
            assertThat(validator.validate(req)).isEmpty();
        }
    }
}
