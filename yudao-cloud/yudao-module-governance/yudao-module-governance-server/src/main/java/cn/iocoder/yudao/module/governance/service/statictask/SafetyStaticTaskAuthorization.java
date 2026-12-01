package cn.iocoder.yudao.module.governance.service.statictask;

import cn.hutool.core.util.StrUtil;
import cn.iocoder.yudao.framework.common.enums.CommonStatusEnum;
import cn.iocoder.yudao.framework.common.enums.UserTypeEnum;
import cn.iocoder.yudao.framework.security.core.LoginUser;
import cn.iocoder.yudao.framework.security.core.util.SecurityFrameworkUtils;
import cn.iocoder.yudao.module.governance.api.permission.dto.SafetyOperation;
import cn.iocoder.yudao.module.governance.dal.dataobject.statictask.SafetyStaticTaskDO;
import cn.iocoder.yudao.module.governance.service.permission.SafetyOperationService;
import cn.iocoder.yudao.module.system.api.permission.PermissionApi;
import cn.iocoder.yudao.module.system.api.user.AdminUserApi;
import lombok.RequiredArgsConstructor;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.concurrent.Callable;

import static cn.iocoder.yudao.framework.common.exception.util.ServiceExceptionUtil.exception;
import static cn.iocoder.yudao.framework.common.exception.enums.GlobalErrorCodeConstants.FORBIDDEN;

@Component
@RequiredArgsConstructor
class SafetyStaticTaskAuthorization {

    private final AdminUserApi users;
    private final PermissionApi permissions;
    private final SafetyOperationService operations;

    /** 最近修改配置或上线任务者对计划负责，未变更的历史任务沿用创建人。 */
    long asScheduledOwner(SafetyStaticTaskDO task, Callable<Long> execute) throws Exception {
        String owner = StrUtil.blankToDefault(task.getUpdater(), task.getCreator());
        long userId;
        try {
            userId = Long.parseLong(owner);
        } catch (NumberFormatException invalid) {
            throw exception(FORBIDDEN);
        }
        if (userId <= 0) {
            throw exception(FORBIDDEN);
        }
        var user = users.getUser(userId).getCheckedData();
        if (user == null || !Long.valueOf(userId).equals(user.getId()) || !CommonStatusEnum.isEnable(user.getStatus())
                || !Boolean.TRUE.equals(permissions.hasAnyPermissions(userId,
                "governance:safety-static-task:execute").getCheckedData())) {
            throw exception(FORBIDDEN);
        }
        var previous = SecurityContextHolder.getContext();
        var context = SecurityContextHolder.createEmptyContext();
        var principal = new LoginUser().setId(userId).setUserType(UserTypeEnum.ADMIN.getValue());
        context.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(principal, null, List.of()));
        SecurityContextHolder.setContext(context);
        try {
            return execute.call();
        } finally {
            SecurityContextHolder.setContext(previous);
        }
    }

    /** 静态脱敏读取整张源表并写入目标，不能对有行列限制的表降级成无限制读写。 */
    void requireTables(SafetyStaticTaskDO task, String sourceSchema, String targetSchema) {
        var actor = SecurityFrameworkUtils.getLoginUserId();
        if (actor == null) {
            throw exception(FORBIDDEN);
        }
        operations.authorize(new SafetyOperation(actor, task.getSourceDatabaseId(), SafetyOperation.Kind.FULL_READ,
                sourceSchema, task.getSourceTableName(), null, null));
        operations.authorize(new SafetyOperation(actor, task.getTargetDatabaseId(), SafetyOperation.Kind.FULL_WRITE,
                targetSchema, task.getTargetTableName(), null, null));
    }
}
