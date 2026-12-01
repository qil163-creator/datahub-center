package cn.iocoder.yudao.module.supply.controller.admin.apilog;

import cn.iocoder.yudao.module.supply.controller.admin.apilog.vo.ApiLogPageReqVO;
import jakarta.validation.Validation;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ApiLogPageReqVOTest {

    @Test
    void filtersByConcurrencyAndQuotaRejections() {
        try (var factory = Validation.buildDefaultValidatorFactory()) {
            var validator = factory.getValidator();
            assertThat(validator.validateValue(ApiLogPageReqVO.class, "rejectStage", "CONCURRENCY")).isEmpty();
            assertThat(validator.validateValue(ApiLogPageReqVO.class, "rejectStage", "QUOTA")).isEmpty();
            assertThat(validator.validateValue(ApiLogPageReqVO.class, "rejectStage", "UNKNOWN")).isNotEmpty();
        }
    }
}
