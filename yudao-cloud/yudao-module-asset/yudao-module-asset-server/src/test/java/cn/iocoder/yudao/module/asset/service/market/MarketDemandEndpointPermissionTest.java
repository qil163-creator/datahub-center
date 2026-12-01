package cn.iocoder.yudao.module.asset.service.market;

import cn.iocoder.yudao.framework.security.core.service.SecurityFrameworkService;
import cn.iocoder.yudao.module.asset.controller.admin.market.MarketDemandController;
import cn.iocoder.yudao.module.asset.controller.admin.market.vo.MarketDemandCloseReqVO;
import cn.iocoder.yudao.module.asset.controller.admin.market.vo.MarketDemandSaveReqVO;
import org.junit.jupiter.api.Test;
import org.springframework.expression.spel.standard.SpelExpressionParser;
import org.springframework.expression.spel.support.StandardEvaluationContext;
import org.springframework.security.access.prepost.PreAuthorize;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class MarketDemandEndpointPermissionTest {

    @Test
    void draftOnlyNeedsCreateButPublicationAlsoNeedsSubmit() throws Exception {
        var request = new MarketDemandSaveReqVO();
        assertTrue(allowed("createDemand", request, "asset:demand:create"));
        request.setPublish(false);
        assertTrue(allowed("createDemand", request, "asset:demand:create"));
        request.setPublish(true);
        assertFalse(allowed("createDemand", request, "asset:demand:create"));
        assertFalse(allowed("createDemand", request, "asset:demand:submit"));
        assertTrue(allowed("createDemand", request, "asset:demand:create", "asset:demand:submit"));
    }

    @Test
    void rejectingRequiresMatchPermissionWhileClosingAllowsClosePermission() throws Exception {
        var request = new MarketDemandCloseReqVO();
        request.setStatus(4);
        assertTrue(allowed("closeDemand", request, "asset:demand:close"));
        assertTrue(allowed("closeDemand", request, "asset:demand:match"));
        assertFalse(allowed("closeDemand", request));
        request.setStatus(6);
        assertFalse(allowed("closeDemand", request, "asset:demand:close"));
        assertTrue(allowed("closeDemand", request, "asset:demand:match"));
    }

    private boolean allowed(String method, Object request, String... grants) throws Exception {
        var endpoint = MarketDemandController.class.getMethod(method, request.getClass());
        var rule = endpoint.getAnnotation(PreAuthorize.class).value();
        var service = mock(SecurityFrameworkService.class);
        for (String grant : grants) {
            when(service.hasPermission(grant)).thenReturn(true);
        }
        var context = new StandardEvaluationContext();
        context.setVariable(endpoint.getParameters()[0].getName(), request);
        context.setBeanResolver((ctx, name) -> service);
        return Boolean.TRUE.equals(new SpelExpressionParser().parseExpression(rule).getValue(context, Boolean.class));
    }
}
