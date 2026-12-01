package cn.iocoder.yudao.module.dataforge.support;

import cn.iocoder.yudao.framework.common.pojo.CommonResult;
import cn.iocoder.yudao.module.governance.api.permission.SafetyOperationApi;
import cn.iocoder.yudao.module.governance.api.permission.dto.SafetyOperation;
import org.springframework.test.util.ReflectionTestUtils;
import static org.mockito.Mockito.*;

/** 模拟合法服务通道对未配置规则的数据源的响应。 */
public final class UnconfiguredPolicy {
    private UnconfiguredPolicy() {}

    public static <T> T on(T component) {
        var api = mock(SafetyOperationApi.class, CALLS_REAL_METHODS);
        when(api.authorizeOperation(any())).thenAnswer(invocation -> {
            SafetyOperation request = invocation.getArgument(0);
            return CommonResult.success(new SafetyOperation.Plan(request.sql(), java.util.Map.of()));
        });
        when(api.configured(any())).thenReturn(CommonResult.success(false));
        ReflectionTestUtils.setField(component, "accessPolicy", api);
        return component;
    }
}
