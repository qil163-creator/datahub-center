package cn.iocoder.yudao.module.supply.service.app;

import cn.iocoder.yudao.framework.common.pojo.PageResult;
import cn.iocoder.yudao.framework.security.core.service.SecurityFrameworkService;
import cn.iocoder.yudao.module.supply.controller.admin.app.SupplyAppController;
import cn.iocoder.yudao.module.supply.controller.admin.app.vo.SupplyAppPageReqVO;
import cn.iocoder.yudao.module.supply.dal.dataobject.app.SupplyAppDO;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SupplyAppCredentialVisibilityTest {

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void listAndDetailRequireCredentialManagementToReturnAppKey(boolean canUpdate) {
        var controller = new SupplyAppController();
        var security = mock(SecurityFrameworkService.class);
        var appService = mock(SupplyAppService.class);
        ReflectionTestUtils.setField(controller, "securityFrameworkService", security);
        ReflectionTestUtils.setField(controller, "appService", appService);
        var app = SupplyAppDO.builder().id(27L).appKey("test-key").secret("stored-secret").build();
        var pageRequest = new SupplyAppPageReqVO();
        when(security.hasPermission("supply:app:update")).thenReturn(canUpdate);
        when(appService.getApp(27L)).thenReturn(app);
        when(appService.getAppPage(pageRequest)).thenReturn(new PageResult<>(List.of(app), 1L));

        var detail = controller.getApp(27L).getData();
        var page = controller.getAppPage(pageRequest).getData();
        assertThat(page.getTotal()).isEqualTo(1);
        assertThat(List.of(detail, page.getList().getFirst())).allSatisfy(result -> {
            assertThat(result.getId()).isEqualTo(27L);
            assertThat(result.getAppKey()).isEqualTo(canUpdate ? "test-key" : null);
            assertThat(result.getSecret()).isNull();
        });
        assertThat(app.getAppKey()).isEqualTo("test-key");
    }
}
