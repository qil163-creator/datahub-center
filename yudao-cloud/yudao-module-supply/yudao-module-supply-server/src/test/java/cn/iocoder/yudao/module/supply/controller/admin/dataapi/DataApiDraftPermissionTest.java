package cn.iocoder.yudao.module.supply.controller.admin.dataapi;

import cn.iocoder.yudao.framework.security.core.service.SecurityFrameworkService;
import cn.iocoder.yudao.module.supply.controller.admin.dataapi.vo.DataApiPublishReqVO;
import cn.iocoder.yudao.module.supply.controller.admin.dataapi.vo.DataApiRollbackReqVO;
import cn.iocoder.yudao.module.supply.controller.admin.dataapi.vo.DataApiSaveReqVO;
import cn.iocoder.yudao.module.supply.controller.admin.dataapi.vo.DataApiUpdateStatusReqVO;
import cn.iocoder.yudao.module.supply.service.dataapi.DataApiService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContextHolder;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

class DataApiDraftPermissionTest {

    @EnableMethodSecurity
    static class MethodSecurityConfig {}

    private final DataApiService service = mock(DataApiService.class);
    private final AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
    private DataApiController controller;

    @BeforeEach
    void setUp() {
        SecurityFrameworkService permissions = mock(SecurityFrameworkService.class);
        when(permissions.hasPermission(anyString())).thenAnswer(call -> SecurityContextHolder.getContext()
                .getAuthentication().getAuthorities().stream()
                .anyMatch(granted -> granted.getAuthority().equals(call.getArgument(0))));
        context.getBeanFactory().registerSingleton("ss", permissions);
        context.getBeanFactory().registerSingleton("dataApiService", service);
        context.register(MethodSecurityConfig.class, DataApiController.class);
        context.refresh();
        controller = context.getBean(DataApiController.class);
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        context.close();
    }

    @Test
    void viewerCanReadDraftAndHistoryButCannotChangeEither() {
        login("查看账号", "supply:data-api:query");
        controller.getDataApi(32L);
        controller.listReleases(32L);
        verify(service).getDataApi(32L);
        verify(service).listReleases(32L);

        DataApiSaveReqVO save = new DataApiSaveReqVO();
        save.setId(32L);
        assertThatThrownBy(() -> controller.createDataApi(save)).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> controller.updateDataApi(save)).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> controller.deleteDataApi(32L)).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> controller.publishDataApi(new DataApiPublishReqVO())).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> controller.updateDataApiStatus(new DataApiUpdateStatusReqVO())).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> controller.rollbackDataApi(new DataApiRollbackReqVO())).isInstanceOf(AccessDeniedException.class);
        verifyNoMoreInteractions(service);
    }

    @Test
    void editorMaySaveWithoutReceivingPublishPermission() {
        login("编辑账号", "supply:data-api:query", "supply:data-api:update");
        DataApiSaveReqVO save = new DataApiSaveReqVO();
        save.setId(32L);
        controller.updateDataApi(save);
        verify(service).getDataApiEntity(32L);
        verify(service).updateDataApi(save);
        assertThatThrownBy(() -> controller.publishDataApi(new DataApiPublishReqVO())).isInstanceOf(AccessDeniedException.class);
        verifyNoMoreInteractions(service);
    }

    private void login(String name, String... permissions) {
        SecurityContextHolder.getContext().setAuthentication(UsernamePasswordAuthenticationToken.authenticated(
                name, null, AuthorityUtils.createAuthorityList(permissions)));
    }
}
