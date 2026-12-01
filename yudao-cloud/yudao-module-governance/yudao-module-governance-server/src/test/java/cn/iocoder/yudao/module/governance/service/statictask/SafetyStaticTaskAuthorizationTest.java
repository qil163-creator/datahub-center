package cn.iocoder.yudao.module.governance.service.statictask;

import cn.iocoder.yudao.framework.common.exception.ServiceException;
import cn.iocoder.yudao.framework.common.pojo.CommonResult;
import cn.iocoder.yudao.framework.security.core.util.SecurityFrameworkUtils;
import cn.iocoder.yudao.module.governance.api.permission.dto.SafetyOperation;
import cn.iocoder.yudao.module.governance.dal.dataobject.statictask.SafetyStaticTaskDO;
import cn.iocoder.yudao.module.governance.service.permission.SafetyOperationService;
import cn.iocoder.yudao.module.system.api.permission.PermissionApi;
import cn.iocoder.yudao.module.system.api.user.AdminUserApi;
import cn.iocoder.yudao.module.system.api.user.dto.AdminUserRespDTO;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.core.context.SecurityContextHolder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class SafetyStaticTaskAuthorizationTest {

    private final AdminUserApi users = mock(AdminUserApi.class);
    private final PermissionApi permissions = mock(PermissionApi.class);
    private final SafetyOperationService operations = mock(SafetyOperationService.class);
    private final SafetyStaticTaskAuthorization auth = new SafetyStaticTaskAuthorization(users, permissions, operations);
    private final SafetyStaticTaskDO task = SafetyStaticTaskDO.builder().sourceDatabaseId(1L).targetDatabaseId(2L)
            .sourceTableName("source").targetTableName("target").build();

    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void currentEditorIsValidatedAndThreadContextIsRestoredAfterSuccessAndFailure() throws Exception {
        task.setCreator("99");
        task.setUpdater("7");
        user(7L, 0);
        when(permissions.hasAnyPermissions(7L, "governance:safety-static-task:execute"))
                .thenReturn(CommonResult.success(true));
        var original = SecurityContextHolder.getContext();
        assertThat(auth.asScheduledOwner(task, SecurityFrameworkUtils::getLoginUserId)).isEqualTo(7L);
        assertThat(SecurityContextHolder.getContext()).isSameAs(original);
        assertThatThrownBy(() -> auth.asScheduledOwner(task, () -> {
            assertThat(SecurityFrameworkUtils.getLoginUserId()).isEqualTo(7L);
            throw new IllegalStateException("执行异常");
        })).isInstanceOf(IllegalStateException.class);
        assertThat(SecurityContextHolder.getContext()).isSameAs(original);
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
        verify(users, never()).getUser(99L);
    }

    @Test
    void disabledOrRevokedOwnerCannotRun() {
        task.setCreator("9");
        user(9L, 1);
        assertThatThrownBy(() -> auth.asScheduledOwner(task, () -> { throw new AssertionError(); }))
                .isInstanceOf(ServiceException.class);
        verifyNoInteractions(permissions, operations);
        user(9L, 0);
        when(permissions.hasAnyPermissions(9L, "governance:safety-static-task:execute"))
                .thenReturn(CommonResult.success(false));
        assertThatThrownBy(() -> auth.asScheduledOwner(task, () -> { throw new AssertionError(); }))
                .isInstanceOf(ServiceException.class);
        verifyNoInteractions(operations);
        assertThat(SecurityFrameworkUtils.getLoginUserId()).isNull();
    }

    @Test
    void malformedLastEditorCannotFallBackToCreator() {
        task.setCreator("1");
        task.setUpdater("system");
        assertThatThrownBy(() -> auth.asScheduledOwner(task, () -> { throw new AssertionError(); }))
                .isInstanceOf(ServiceException.class);
        verifyNoInteractions(users, permissions, operations);
    }

    @Test
    void sourceAndTargetUseTheResponsibleUserAndExactPhysicalTables() throws Exception {
        task.setCreator("7");
        user(7L, 0);
        when(permissions.hasAnyPermissions(7L, "governance:safety-static-task:execute"))
                .thenReturn(CommonResult.success(true));
        var read = new SafetyOperation(7L, 1L, SafetyOperation.Kind.FULL_READ, "s", "source", null, null);
        var write = new SafetyOperation(7L, 2L, SafetyOperation.Kind.FULL_WRITE, "t", "target", null, null);
        when(operations.authorize(write)).thenThrow(new IllegalStateException("目标禁止写入"));
        assertThatThrownBy(() -> auth.asScheduledOwner(task, () -> {
            auth.requireTables(task, "s", "t");
            throw new AssertionError();
        })).hasMessage("目标禁止写入");
        verify(operations).authorize(read);
        assertThat(SecurityFrameworkUtils.getLoginUserId()).isNull();
    }

    private void user(long id, int status) {
        var user = new AdminUserRespDTO();
        user.setId(id);
        user.setStatus(status);
        when(users.getUser(id)).thenReturn(CommonResult.success(user));
    }
}
