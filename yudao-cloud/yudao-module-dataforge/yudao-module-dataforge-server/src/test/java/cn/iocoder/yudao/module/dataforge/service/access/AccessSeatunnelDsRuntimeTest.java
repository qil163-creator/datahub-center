package cn.iocoder.yudao.module.dataforge.service.access;

import cn.hutool.json.JSONArray;
import cn.hutool.json.JSONObject;
import cn.iocoder.yudao.framework.dolphinscheduler.DolphinSchedulerClient;
import cn.iocoder.yudao.framework.dolphinscheduler.request.CreateWorkflowDefinitionRequest;
import cn.iocoder.yudao.framework.dolphinscheduler.request.TriggerWorkflowDefinitionRequest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AccessSeatunnelDsRuntimeTest {

    private final DolphinSchedulerClient ds = mock(DolphinSchedulerClient.class, RETURNS_DEEP_STUBS);
    private final AccessSeatunnelDsRuntime runtime = new AccessSeatunnelDsRuntime(ds, 17, "realtime", "sync", 23);

    @ParameterizedTest
    @ValueSource(strings = {"json", "hocon"})
    void preparesNativeNodeWithAResourceAndSeparateTrigger(String format) {
        String body = "json".equals(format) ? "{\"private\":true}" : "option=\"private\"";
        String resource = "file:/opt/ds/resources/task." + ("json".equals(format) ? "json" : "conf");
        try (var store = mockStatic(AccessSeatunnelDsResource.class)) {
            store.when(() -> AccessSeatunnelDsResource.store(ds, 35L, body, format)).thenReturn(resource);
            when(ds.workflowDefinition().queryWorkflowDefinitionListPaging(eq(17L), anyString(),
                    isNull(), isNull(), eq(1), eq(2))).thenReturn(page());
            when(ds.taskDefinition().genTaskCodeList(17L, 1)).thenReturn(ok(List.of(150L)));
            when(ds.workflowDefinition().createWorkflowDefinition(eq(17L), any()))
                    .thenReturn(ok(new JSONObject().set("code", 200L)));
            when(ds.workflowDefinition().releaseWorkflowDefinition(eq(17L), eq(200L), eq("ONLINE"), anyString()))
                    .thenReturn(ok(null));
            assertEquals("ds:17:200", runtime.prepare(35L, body, format));
            var created = ArgumentCaptor.forClass(CreateWorkflowDefinitionRequest.class);
            verify(ds.workflowDefinition()).createWorkflowDefinition(eq(17L), created.capture());
            var node = new JSONArray(created.getValue().getTaskDefinitionJson()).getJSONObject(0);
            assertEquals("SEATUNNEL", node.getStr("taskType"));
            assertEquals(23L, node.getLong("environmentCode"));
            var params = node.getJSONObject("taskParams");
            assertEquals("seatunnel.sh", params.getStr("startupScript"));
            assertFalse(params.getBool("useCustom"));
            assertEquals(resource, params.getJSONArray("resourceList").getJSONObject(0).getStr("resourceName"));
            assertEquals("json".equals(format) ? "{}" : "# HOCON", params.getStr("rawScript"));
            assertFalse(created.getValue().getTaskDefinitionJson().contains("private"));
            verify(ds.executor(), never()).triggerWorkflowDefinition(anyLong(), any());

            when(ds.executor().triggerWorkflowDefinition(eq(17L), any())).thenReturn(ok(List.of(304)));
            assertEquals("ds:17:200:304", runtime.start("ds:17:200"));
            var trigger = ArgumentCaptor.forClass(TriggerWorkflowDefinitionRequest.class);
            verify(ds.executor()).triggerWorkflowDefinition(eq(17L), trigger.capture());
            assertEquals("realtime", trigger.getValue().getWorkerGroup());
            assertEquals("sync", trigger.getValue().getTenantCode());
            assertEquals("200", new JSONObject(trigger.getValue().getStartParams()).getStr("dh_access_definition"));
        }
    }

    @Test
    void lostTriggerResponseOnlyRecoversTheMarkedInstance() {
        var instance = new JSONObject().set("id", 304).set("workflowDefinitionCode", 200).set("projectCode", 17)
                .set("globalParams", List.of(new JSONObject().set("prop", "dh_access_definition").set("value", "200")));
        var other = new JSONObject().set("id", 303).set("workflowDefinitionCode", 200).set("globalParams", List.of());
        when(ds.workflowInstance().queryWorkflowInstanceList(eq(17L), any()))
                .thenReturn(page(other), page(other, instance), page(instance, instance));
        assertNull(runtime.findInstance("ds:17:200"));
        assertEquals("ds:17:200:304", runtime.findInstance("ds:17:200"));
        assertThrows(IllegalStateException.class, () -> runtime.findInstance("ds:17:200"));
        verify(ds.executor(), never()).triggerWorkflowDefinition(anyLong(), any());
    }

    @Test
    void controlsOnlyTheBoundInstanceAndRejectsLegacyIds() {
        var instance = new JSONObject().set("id", 304).set("projectCode", 17).set("workflowDefinitionCode", 200)
                .set("state", "RUNNING_EXECUTION");
        when(ds.workflowInstance().queryWorkflowInstanceById(17L, 304)).thenReturn(ok(instance));
        when(ds.executor().controlWorkflowInstance(17L, 304, "STOP")).thenReturn(ok(null));
        assertEquals("RUNNING_EXECUTION", runtime.status("ds:17:200:304"));
        runtime.stop("ds:17:200:304");
        instance.set("workflowDefinitionCode", 199);
        assertThrows(IllegalStateException.class, () -> runtime.stop("ds:17:200:304"));
        assertThrows(IllegalArgumentException.class, () -> runtime.stop("304"));
        verify(ds.executor(), times(1)).controlWorkflowInstance(17L, 304, "STOP");
    }

    private static JSONObject page(JSONObject... rows) {
        return ok(new JSONObject().set("total", rows.length).set("totalList", List.of(rows)));
    }

    private static JSONObject ok(Object data) {
        return new JSONObject().set("code", 0).set("data", data);
    }
}
