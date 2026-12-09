package cn.iocoder.yudao.module.dataforge.controller.admin.fullsync;

import com.mzt.logapi.starter.annotation.LogRecord;
import org.junit.jupiter.api.Test;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;

import java.lang.reflect.Method;
import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;

class FullSyncWizardControllerAuditTest {

    @Test
    void everyOperationThatChangesATaskOrItsRunStateIsRecordedInTheOperationLog() {
        var unrecorded = Arrays.stream(FullSyncWizardController.class.getDeclaredMethods())
                .filter(method -> method.isAnnotationPresent(PostMapping.class)
                        || method.isAnnotationPresent(PutMapping.class)
                        || method.isAnnotationPresent(DeleteMapping.class))
                // 校验只读取配置和元数据，不改变任务。
                .filter(method -> !method.getName().equals("validate"))
                .filter(method -> !method.isAnnotationPresent(LogRecord.class))
                .map(Method::getName).toList();

        assertThat(unrecorded).isEmpty();
    }
}
