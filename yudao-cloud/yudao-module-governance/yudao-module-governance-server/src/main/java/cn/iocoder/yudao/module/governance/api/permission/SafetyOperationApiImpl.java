package cn.iocoder.yudao.module.governance.api.permission;

import cn.iocoder.yudao.framework.apilog.core.annotation.ApiAccessLog;
import cn.iocoder.yudao.framework.common.pojo.CommonResult;
import cn.iocoder.yudao.framework.security.core.rpc.VerifiedServicePeerResolver;
import cn.iocoder.yudao.module.governance.api.permission.dto.SafetyOperation;
import cn.iocoder.yudao.module.governance.service.permission.SafetyOperationService;
import jakarta.annotation.security.PermitAll;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.RestController;
import java.util.*;

import static cn.iocoder.yudao.framework.common.exception.enums.GlobalErrorCodeConstants.UNAUTHORIZED;
import static cn.iocoder.yudao.framework.common.exception.util.ServiceExceptionUtil.exception;
import static cn.iocoder.yudao.framework.common.pojo.CommonResult.success;

/** 执行人由已认证的数据源或数据服务提供；浏览器和其他服务无权提交运行时身份。 */
@RestController
@Validated
@RequiredArgsConstructor
@EnableConfigurationProperties(SafetyOperationApiImpl.Peers.class)
public class SafetyOperationApiImpl implements SafetyOperationApi {
    @ConfigurationProperties("yudao.governance.data-operation.rpc")
    public record Peers(Map<String, Set<String>> peers) {}

    private final SafetyOperationService operations;
    private final HttpServletRequest request;
    private final Peers allowed;
    private final VerifiedServicePeerResolver peers = new VerifiedServicePeerResolver();

    private void requireService() {
        if (peers.resolve(request, allowed.peers()).filter(Set.of("dataforge", "supply")::contains).isEmpty()) {
            throw exception(UNAUTHORIZED);
        }
    }

    @Override
    @PermitAll
    public CommonResult<Boolean> configured(Long databaseId) {
        requireService();
        return success(operations.configured(databaseId));
    }

    @Override
    @PermitAll
    @ApiAccessLog(requestEnable = false, responseEnable = false)
    public CommonResult<SafetyOperation.Plan> authorizeOperation(SafetyOperation operation) {
        requireService();
        return success(operations.authorize(operation));
    }

    @Override
    @PermitAll
    @ApiAccessLog(requestEnable = false, responseEnable = false)
    public CommonResult<List<Map<String, Object>>> maskOperationResult(SafetyOperation.Result result) {
        requireService();
        return success(operations.mask(result));
    }
}
