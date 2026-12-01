package cn.iocoder.yudao.module.governance.service.permission;

import cn.iocoder.yudao.framework.common.exception.ServiceException;
import cn.iocoder.yudao.framework.common.pojo.CommonResult;
import cn.iocoder.yudao.module.governance.api.permission.dto.SafetyOperation;
import cn.iocoder.yudao.module.governance.dal.dataobject.permission.SafetyFieldPermissionDO;
import cn.iocoder.yudao.module.governance.dal.dataobject.permission.SafetyTablePermissionDO;
import cn.iocoder.yudao.module.governance.service.rule.SafetyMaskingSpec;
import cn.iocoder.yudao.module.governance.service.security.SafetyKeyCenterService;
import cn.iocoder.yudao.module.system.api.permission.PermissionApi;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class SafetyOperationServiceTest {
    private static final Long DB = 10L;
    private static final Long ACTOR = 88L;
    private static final Set<Long> ROLES = Set.of(7L, 8L);
    private final SafetyPermissionTestFixture fixture = new SafetyPermissionTestFixture();
    private final PermissionApi users = mock(PermissionApi.class);
    private final SafetyOperationService service = new SafetyOperationService();
    private final SafetyOperation query = SafetyOperation.query(ACTOR, DB, "SELECT * FROM public.orders");

    @BeforeEach void configure() {
        ReflectionTestUtils.setField(service, "tables", fixture.tables);
        ReflectionTestUtils.setField(service, "fields", fixture.fields);
        ReflectionTestUtils.setField(service, "bindings", fixture.resolver);
        ReflectionTestUtils.setField(service, "boundPolicies", fixture.service);
        ReflectionTestUtils.setField(service, "rules", fixture.rules);
        ReflectionTestUtils.setField(service, "keyCenter", mock(SafetyKeyCenterService.class));
        ReflectionTestUtils.setField(service, "permissionApi", users);
        when(users.getUserRoleIdListByUserId(ACTOR)).thenReturn(CommonResult.success(ROLES));
    }

    private void governed() {
        when(fixture.tables.hasActive(DB, null)).thenReturn(true);
        when(fixture.tables.hasActive(DB, ROLES)).thenReturn(true);
    }

    @Test void preservesExistingSqlWithoutPoliciesOrWithoutApplicableRole() {
        assertEquals(query.sql(), service.authorize(query).sql());
        verifyNoInteractions(users);
        when(fixture.tables.hasActive(DB, null)).thenReturn(true);
        assertEquals(query.sql(), service.authorize(query).sql());
        verify(users).getUserRoleIdListByUserId(ACTOR);
    }

    @Test void deniesBothWorkloadAndInteractiveReadsOnExplicitTableDeny() {
        governed();
        when(fixture.tables.selectListByTableRole(DB, "public", "orders", ROLES)).thenReturn(List.of(
                SafetyTablePermissionDO.builder().permissionType(1).build(),
                SafetyTablePermissionDO.builder().permissionType(0).build()));
        assertThrows(ServiceException.class, () -> service.authorize(query));
        assertThrows(ServiceException.class, () -> service.authorize(new SafetyOperation(ACTOR, DB,
                SafetyOperation.Kind.FULL_READ, "public", "orders", null, null)));
        assertThrows(ServiceException.class, () -> service.authorize(SafetyOperation.query(null, DB, query.sql())));
    }

    @Test void verifiesPreviouslyUnmaskedReadAgainBeforeReturningRows() {
        var api = mock(cn.iocoder.yudao.module.governance.api.permission.SafetyOperationApi.class, CALLS_REAL_METHODS);
        var original = new SafetyOperation.Plan(query.sql(), Map.of());
        when(api.authorizeOperation(query)).thenReturn(CommonResult.success(original),
                CommonResult.success(new SafetyOperation.Plan(query.sql(), Map.of("mobile", 19L))));
        var authorized = api.checkedPlan(query);
        assertThrows(IllegalStateException.class, () -> api.applyPlan(query, authorized,
                List.of(Map.of("mobile", "00000000001"))));
        verify(api, never()).maskOperationResult(any());
    }

    @Test void deniedColumnExcludedFromWildcardAndCannotBeUsedAsFilter() {
        governed();
        when(fixture.fields.selectActiveByTableRoles(DB, "public", "orders", ROLES)).thenReturn(List.of(
                SafetyFieldPermissionDO.builder().fieldName("mobile").permissionType(0).build()));
        var plan = service.authorize(query);
        assertTrue(plan.sql().contains("id"));
        assertFalse(plan.sql().contains("mobile"));
        assertThrows(ServiceException.class, () -> service.authorize(SafetyOperation.query(ACTOR, DB,
                "SELECT id FROM public.orders WHERE mobile = 'sample'")));
    }

    @Test void appliesExactMaskAndDeniesChangedPolicyDuringRead() {
        governed();
        var restricted = SafetyFieldPermissionDO.builder().fieldName("mobile").permissionType(2).maskingRuleId(19L).build();
        when(fixture.fields.selectActiveByTableRoles(DB, "public", "orders", ROLES)).thenReturn(List.of(restricted));
        when(fixture.rules.freezeUsableMaskingSpecs(Set.of(19L))).thenReturn(Map.of(19L, SafetyMaskingSpec.builder()
                .ruleId(19L).methodCode("MASK").config(Map.of("maskStart", 4, "maskEnd", 7, "maskChar", "*")).build()));
        var plan = service.authorize(query);
        assertEquals(Map.of("mobile", 19L), plan.maskRules());
        var request = new SafetyOperation.Result(query, plan, List.of(Map.of("id", 1, "mobile", "00000000001")));
        assertEquals("000****0001", service.mask(request).getFirst().get("mobile"));
        restricted.setPermissionType(0);
        assertThrows(ServiceException.class, () -> service.mask(request));
    }
}
