package cn.iocoder.yudao.module.supply.service.dataapi;

import cn.iocoder.yudao.framework.common.exception.ServiceException;
import cn.iocoder.yudao.framework.common.util.json.JsonUtils;
import cn.iocoder.yudao.framework.security.core.service.SecurityFrameworkService;
import cn.iocoder.yudao.module.supply.controller.admin.dataapi.vo.DataApiPublishReqVO;
import cn.iocoder.yudao.module.supply.controller.admin.dataapi.vo.DataApiSaveReqVO;
import cn.iocoder.yudao.module.supply.dal.dataobject.dataapi.DataApiDO;
import cn.iocoder.yudao.module.supply.dal.dataobject.dataapi.DataApiReleaseDO;
import cn.iocoder.yudao.module.supply.dal.mysql.apicategory.ApiCategoryMapper;
import cn.iocoder.yudao.module.supply.dal.mysql.apilog.ApiLogMapper;
import cn.iocoder.yudao.module.supply.dal.mysql.appapi.AppApiMapper;
import cn.iocoder.yudao.module.supply.dal.mysql.dataapi.DataApiMapper;
import cn.iocoder.yudao.module.supply.dal.mysql.dataapi.DataApiReleaseMapper;
import cn.iocoder.yudao.module.supply.framework.config.SupplyDataApiProperties;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DataApiPublishServiceTest {

    @Test
    void previewReadsCurrentSnapshotAndDoesNotMutateGrantsOrDraft() {
        DataApiMapper mapper = mock(DataApiMapper.class);
        DataApiReleaseMapper releases = mock(DataApiReleaseMapper.class);
        DataApiDO active = onlineApi(4);
        active.setResponseFieldsJson("[{\"name\":\"id\",\"dataType\":\"BIGINT\"}]");
        DataApiDO candidate = onlineApi(4);
        candidate.setResponseFieldsJson("[{\"name\":\"id\",\"dataType\":\"BIGINT\"},{\"name\":\"note\"}]");
        DataApiDO row = onlineApi(4);
        row.setActiveReleaseId(9L);
        row.setDraftRevision(5);
        row.setDraftJson(JsonUtils.toJsonString(DataApiContract.snapshot(candidate)));
        when(mapper.selectById(1L)).thenReturn(row);
        when(releases.selectById(9L)).thenReturn(DataApiReleaseDO.builder().id(9L).apiId(1L).revision(4)
                .configJson(JsonUtils.toJsonString(DataApiContract.snapshot(active))).build());
        var service = newService(mapper, releases);
        var guards = mock(SecurityFrameworkService.class);
        when(guards.hasPermission("supply:app:query")).thenReturn(true);
        var grants = mock(AppApiMapper.class);
        when(grants.selectReleaseImpacts(1L)).thenReturn(List.of(new AppApiMapper.ReleaseImpact(
                30L, "测试应用", 0, DataApiContract.contractHash(active))));
        var logs = mock(ApiLogMapper.class);
        when(logs.selectMatchingDraftTest(1L, DataApiContract.configHash(candidate))).thenReturn("test-run");
        ReflectionTestUtils.setField(service, "securityFrameworkService", guards);
        ReflectionTestUtils.setField(service, "appApiMapper", grants);
        ReflectionTestUtils.setField(service, "apiLogMapper", logs);
        var req = new DataApiPublishReqVO();
        req.setId(1L);
        req.setExpectedRowVersion(4);
        req.setExpectedDraftRevision(5);

        var preview = service.previewDataApiPublish(req);
        assertThat(preview.activeReleaseId()).isEqualTo(9L);
        assertThat(preview.testedRunNo()).isEqualTo("test-run");
        assertThat(preview.changes()).anyMatch(change -> "note".equals(change.name()) && "ADDED".equals(change.action()));
        assertThat(preview.grants()).extracting("decision").containsExactly("REAUTHORIZE");
        verify(mapper, never()).selectByIdForUpdate(1L);
        verify(mapper, never()).clearDraftJson(1L);
        req.setExpectedDraftRevision(4);
        assertThatThrownBy(() -> service.previewDataApiPublish(req)).isInstanceOf(ServiceException.class);
    }

    @Test
    void documentUsesReleaseWhileEditorKeepsDraftAndNewApiCanPreview() {
        DataApiMapper mapper = mock(DataApiMapper.class);
        DataApiReleaseMapper releases = mock(DataApiReleaseMapper.class);
        DataApiDO api = onlineApi(4);
        api.setActiveReleaseId(9L);
        api.setDraftJson("{\"method\":\"POST\",\"path\":\"/draft\"}");
        when(mapper.selectById(1L)).thenReturn(api);
        when(releases.selectById(9L)).thenReturn(DataApiReleaseDO.builder().id(9L).apiId(1L)
                .configJson("{\"method\":\"GET\",\"path\":\"/published\"}").build());
        DataApiServiceImpl service = newService(mapper, releases);
        assertThat(service.getDataApi(1L).getPath()).isEqualTo("/draft");
        assertThat(service.getDataApiDocument(1L).getPath()).isEqualTo("/published");
        assertThat(service.getDataApiDocument(1L).getMethod()).isEqualTo("GET");
        api.setStatus(DataApiDO.STATUS_OFFLINE);
        assertThat(service.getDataApiDocument(1L).getPath()).isEqualTo("/published");
        api.setActiveReleaseId(null);
        assertThat(service.getDataApiDocument(1L).getPath()).isEqualTo("/draft");
    }

    @Test
    void offlineEditReplacesPendingDraftIncludingWizardSettings() {
        DataApiMapper mapper = mock(DataApiMapper.class);
        DataApiDO api = onlineApi(4);
        api.setActiveReleaseId(9L);
        api.setStatus(DataApiDO.STATUS_OFFLINE);
        api.setDraftJson("{\"name\":\"先前的草稿\"}");
        when(mapper.selectByIdForUpdate(1L)).thenReturn(api);
        when(mapper.selectById(1L)).thenReturn(api);
        DataApiServiceImpl service = newService(mapper, mock(DataApiReleaseMapper.class));
        DataApiSaveReqVO request = new DataApiSaveReqVO();
        request.setId(1L);
        request.setRowVersion(4);
        request.setDraftRevision(0);
        request.setName("下线后编辑");
        request.setCategoryId(42L);
        request.setDescription("新描述");
        request.setRemark("新备注");
        request.setAlarmEnabled(1);

        service.updateDataApi(request);

        var change = ArgumentCaptor.forClass(DataApiDO.class);
        verify(mapper).updateById(change.capture());
        assertThat(change.getValue().getDraftJson()).isNotBlank();
        api.setDraftJson(change.getValue().getDraftJson());
        var editor = service.getDataApi(1L);
        assertThat(editor.getName()).isEqualTo("下线后编辑");
        assertThat(editor.getCategoryId()).isEqualTo(42L);
        assertThat(editor.getDescription()).isEqualTo("新描述");
        assertThat(editor.getRemark()).isEqualTo("新备注");
        assertThat(editor.getAlarmEnabled()).isEqualTo(1);
        assertThat(editor.getStatus()).isEqualTo(DataApiDO.STATUS_OFFLINE);
    }

    @Test
    void oldSnapshotsRetainPreviouslyUnversionedWizardFields() {
        DataApiDO api = onlineApi(3);
        api.setCategoryId(88L);
        api.setDescription("原描述");
        api.setRemark("原备注");
        api.setAlarmEnabled(1);
        DataApiContract.applySnapshot(api, java.util.Map.of("name", "旧版本"));
        assertThat(api.getCategoryId()).isEqualTo(88L);
        assertThat(api.getDescription()).isEqualTo("原描述");
        assertThat(api.getRemark()).isEqualTo("原备注");
        assertThat(api.getAlarmEnabled()).isEqualTo(1);
    }

    @Test
    void publishConflictWhenRowVersionMismatches() {
        DataApiMapper dataApiMapper = mock(DataApiMapper.class);
        when(dataApiMapper.selectByIdForUpdate(1L)).thenReturn(onlineApi(3));
        DataApiServiceImpl service = newService(dataApiMapper, mock(DataApiReleaseMapper.class));

        assertThatThrownBy(() -> service.publishDataApi(1L, 2, 0))
                .isInstanceOf(ServiceException.class)
                .satisfies(ex -> assertThat(((ServiceException) ex).getCode()).isEqualTo(1_500_040_019));
    }

    @Test
    void editorMustStillMatchBothVersionsUnderLock() {
        var mapper = mock(DataApiMapper.class);
        var stored = onlineApi(3);
        stored.setDraftRevision(2);
        when(mapper.selectByIdForUpdate(1L)).thenReturn(stored);
        var service = newService(mapper, mock(DataApiReleaseMapper.class));
        var request = new DataApiSaveReqVO();
        request.setId(1L);
        request.setRowVersion(3);
        assertThatThrownBy(() -> service.updateDataApi(request)).isInstanceOf(ServiceException.class);
        request.setDraftRevision(1);
        assertThatThrownBy(() -> service.updateDataApi(request)).isInstanceOf(ServiceException.class);
        request.setDraftRevision(2);
        request.setRowVersion(2);
        assertThatThrownBy(() -> service.updateDataApi(request)).isInstanceOf(ServiceException.class);
        verify(mapper, org.mockito.Mockito.never()).updateById(org.mockito.ArgumentMatchers.any(DataApiDO.class));
    }

    @Test
    void publishCreatesImmutableReleaseAndClearsDraft() {
        DataApiMapper dataApiMapper = mock(DataApiMapper.class);
        DataApiReleaseMapper releaseMapper = mock(DataApiReleaseMapper.class);
        DataApiDO locked = onlineApi(0);
        locked.setDraftJson("{\"path\":\"/draft\",\"method\":\"GET\",\"configType\":\"TABLE\",\"apiType\":\"QUERY\",\"databaseId\":1,\"tableName\":\"t\"}");
        when(dataApiMapper.selectByIdForUpdate(1L)).thenReturn(locked);
        when(releaseMapper.selectMaxRevision(1L)).thenReturn(1);
        DataApiServiceImpl service = newService(dataApiMapper, releaseMapper);

        service.publishDataApi(1L, 0, 0);

        ArgumentCaptor<DataApiReleaseDO> captor = ArgumentCaptor.forClass(DataApiReleaseDO.class);
        verify(releaseMapper).insert(captor.capture());
        assertThat(captor.getValue().getRevision()).isEqualTo(2);
        assertThat(captor.getValue().getConfigJson()).contains("/draft");
        ArgumentCaptor<DataApiDO> published = ArgumentCaptor.forClass(DataApiDO.class);
        verify(dataApiMapper).updateById(published.capture());
        assertThat(published.getValue().getRowVersion()).isEqualTo(1);
    }

    @Test
    void reenablingApiAdvancesPublishControlVersion() {
        DataApiMapper dataApiMapper = mock(DataApiMapper.class);
        DataApiDO locked = onlineApi(3);
        locked.setStatus(DataApiDO.STATUS_OFFLINE);
        when(dataApiMapper.selectByIdForUpdate(1L)).thenReturn(locked);
        DataApiServiceImpl service = newService(dataApiMapper, mock(DataApiReleaseMapper.class));

        service.updateDataApiStatus(1L, DataApiDO.STATUS_ONLINE, 3, 0);

        ArgumentCaptor<DataApiDO> published = ArgumentCaptor.forClass(DataApiDO.class);
        verify(dataApiMapper).updateById(published.capture());
        assertThat(published.getValue().getRowVersion()).isEqualTo(4);
        assertThat(published.getValue().getStatus()).isEqualTo(DataApiDO.STATUS_ONLINE);
    }

    @Test
    void missingOrStaleVersionCannotPublish() {
        DataApiMapper mapper = mock(DataApiMapper.class);
        when(mapper.selectByIdForUpdate(1L)).thenReturn(onlineApi(3));
        DataApiServiceImpl service = newService(mapper, mock(DataApiReleaseMapper.class));
        assertThatThrownBy(() -> service.publishDataApi(1L, null, 0)).isInstanceOf(ServiceException.class);
        assertThatThrownBy(() -> service.updateDataApiStatus(1L, 0, 2, 0)).isInstanceOf(ServiceException.class);
        org.mockito.Mockito.verify(mapper, org.mockito.Mockito.never()).updateById(org.mockito.ArgumentMatchers.any(DataApiDO.class));
    }

    @Test
    void offliningAdvancesVersionAndBothEntrypointsRequirePublishPermission() throws Exception {
        var method = cn.iocoder.yudao.module.supply.controller.admin.dataapi.DataApiController.class
                .getMethod("updateDataApiStatus", cn.iocoder.yudao.module.supply.controller.admin.dataapi.vo.DataApiUpdateStatusReqVO.class);
        assertThat(method.getAnnotation(org.springframework.security.access.prepost.PreAuthorize.class).value())
                .isEqualTo("@ss.hasPermission('supply:data-api:publish')");
        DataApiMapper mapper = mock(DataApiMapper.class);
        when(mapper.selectByIdForUpdate(1L)).thenReturn(onlineApi(3));
        newService(mapper, mock(DataApiReleaseMapper.class)).updateDataApiStatus(1L, 0, 3, 0);
        var change = ArgumentCaptor.forClass(DataApiDO.class);
        verify(mapper).updateById(change.capture());
        assertThat(change.getValue().getStatus()).isZero();
        assertThat(change.getValue().getRowVersion()).isEqualTo(4);
    }

    @Test
    void rollbackAdvancesControlVersionInsteadOfRestoringOldVersion() {
        DataApiMapper dataApiMapper = mock(DataApiMapper.class);
        DataApiReleaseMapper releaseMapper = mock(DataApiReleaseMapper.class);
        when(dataApiMapper.selectByIdForUpdate(1L)).thenReturn(onlineApi(3));
        when(releaseMapper.selectById(9L)).thenReturn(DataApiReleaseDO.builder().id(9L).apiId(1L)
                .configJson(cn.iocoder.yudao.framework.common.util.json.JsonUtils.toJsonString(
                        DataApiContract.snapshot(onlineApi(1)))).contractHash("original").build());
        DataApiServiceImpl service = newService(dataApiMapper, releaseMapper);

        service.rollbackDataApi(1L, 9L, 3, 0);

        ArgumentCaptor<DataApiDO> published = ArgumentCaptor.forClass(DataApiDO.class);
        verify(dataApiMapper).updateById(published.capture());
        assertThat(published.getValue().getRowVersion()).isEqualTo(4);
        assertThat(published.getValue().getActiveReleaseId()).isEqualTo(9L);
    }

    @Test
    void rollbackRejectsSnapshotOfAnotherApi() {
        DataApiMapper dataApiMapper = mock(DataApiMapper.class);
        DataApiReleaseMapper releaseMapper = mock(DataApiReleaseMapper.class);
        when(dataApiMapper.selectByIdForUpdate(1L)).thenReturn(onlineApi(0));
        when(releaseMapper.selectById(9L)).thenReturn(DataApiReleaseDO.builder()
                .id(9L).apiId(2L).configJson("{\"configType\":\"TABLE\"}").build());
        DataApiServiceImpl service = newService(dataApiMapper, releaseMapper);

        assertThatThrownBy(() -> service.rollbackDataApi(1L, 9L, 0, 0))
                .isInstanceOf(ServiceException.class)
                .satisfies(ex -> assertThat(((ServiceException) ex).getCode()).isEqualTo(1_500_040_020));
    }

    private static DataApiDO onlineApi(int rowVersion) {
        return DataApiDO.builder()
                .id(1L)
                .status(DataApiDO.STATUS_ONLINE)
                .apiType(DataApiDO.API_TYPE_QUERY)
                .authType(DataApiDO.AUTH_TYPE_APPKEY)
                .configType(DataApiDO.CONFIG_TYPE_TABLE)
                .databaseId(1L)
                .tableName("t")
                .path("/orders")
                .method("GET")
                .version("v1")
                .rowVersion(rowVersion)
                .providerDeptId(1L)
                .ownerUserId(1L)
                .build();
    }

    private static DataApiServiceImpl newService(DataApiMapper dataApiMapper, DataApiReleaseMapper releaseMapper) {
        DataApiServiceImpl service = new DataApiServiceImpl();
        ReflectionTestUtils.setField(service, "dataApiMapper", dataApiMapper);
        ReflectionTestUtils.setField(service, "dataApiReleaseMapper", releaseMapper);
        ReflectionTestUtils.setField(service, "apiCategoryMapper", mock(ApiCategoryMapper.class));
        ReflectionTestUtils.setField(service, "appApiMapper", mock(AppApiMapper.class));
        ReflectionTestUtils.setField(service, "apiLogMapper", mock(ApiLogMapper.class));
        SupplyDataApiProperties properties = new SupplyDataApiProperties();
        properties.setForwardAllowHosts(java.util.Set.of("example.com"));
        ReflectionTestUtils.setField(service, "dataApiProperties", properties);
        return service;
    }
}
