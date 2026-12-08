package cn.iocoder.yudao.module.dataforge.service.fullsync;

import cn.iocoder.yudao.module.dataforge.controller.admin.fullsync.vo.FullSyncWizardConfigVO;
import cn.iocoder.yudao.module.dataforge.controller.admin.fullsync.vo.FullSyncWizardSaveReqVO;
import cn.iocoder.yudao.module.dataforge.controller.admin.fullsync.vo.FullSyncWizardPageReqVO;
import cn.iocoder.yudao.module.dataforge.controller.admin.fullsync.vo.FullSyncWizardSubmitReqVO;
import cn.iocoder.yudao.module.dataforge.controller.admin.fullsync.vo.FullSyncWizardCommandReqVO;
import cn.iocoder.yudao.framework.common.util.json.JsonUtils;
import cn.iocoder.yudao.framework.common.util.object.BeanUtils;
import cn.iocoder.yudao.framework.common.pojo.PageResult;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import cn.iocoder.yudao.module.dataforge.dal.dataobject.fullsync.FullSyncWizardDO;
import cn.iocoder.yudao.module.dataforge.dal.mysql.fullsync.FullSyncWizardMapper;
import cn.iocoder.yudao.module.dataforge.service.database.DatabaseService;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.support.TransactionCallback;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.api.extension.ExtendWith;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * 整库同步四步向导服务契约测试。
 */
@ExtendWith(MockitoExtension.class)
class FullSyncWizardServiceTest {

    @Mock
    private FullSyncWizardMapper mapper;
    @Mock
    private DatabaseService databaseService;
    @Mock
    private FullSyncPlanCompiler planCompiler;
    @Mock
    private FullSyncDsRuntime runtime;
    @Mock
    private TransactionTemplate transactionTemplate;

    private FullSyncWizardService service;

    @BeforeAll
    static void initializeMapperMetadata() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), "full-sync-test"),
                FullSyncWizardDO.class);
    }

    @BeforeEach
    void setUp() {
        service = new FullSyncWizardService();
        ReflectionTestUtils.setField(service, "mapper", mapper);
        ReflectionTestUtils.setField(service, "databaseService", databaseService);
        ReflectionTestUtils.setField(service, "planCompiler", planCompiler);
        ReflectionTestUtils.setField(service, "runtime", runtime);
        ReflectionTestUtils.setField(service, "transactionTemplate", transactionTemplate);
    }

    @Test
    void createStepOne_doesNotTouchDolphinScheduler() {
        FullSyncWizardConfigVO config = config();
        FullSyncWizardSaveReqVO request = new FullSyncWizardSaveReqVO();
        request.setStep(1);
        request.setConfig(config);
        doAnswer(invocation -> {
            FullSyncWizardDO row = invocation.getArgument(0);
            row.setId(9L);
            return 1;
        }).when(mapper).insert(any(FullSyncWizardDO.class));

        var result = service.create(request);

        assertEquals(9L, result.getId());
        assertEquals(1, result.getCurrentStep());
        assertEquals(FullSyncWizardService.STATUS_DRAFT, result.getStatus());
        verifyNoInteractions(runtime);
        verifyNoInteractions(planCompiler);
    }

    @Test
    void createRejectsSameSourceAndTarget() {
        FullSyncWizardConfigVO config = config();
        config.setTargetDatabaseId(config.getSourceDatabaseId());
        FullSyncWizardSaveReqVO request = new FullSyncWizardSaveReqVO();
        request.setStep(1);
        request.setConfig(config);

        assertThrows(RuntimeException.class, () -> service.create(request));
        verifyNoInteractions(mapper);
    }

    @Test
    void createsSeaTunnelDraftWithoutCallingDs() {
        var request = new FullSyncWizardSaveReqVO();
        request.setStep(1);
        request.setConfig(config());
        doAnswer(invocation -> {
            invocation.<FullSyncWizardDO>getArgument(0).setId(9L);
            return 1;
        }).when(mapper).insert(any(FullSyncWizardDO.class));

        var result = service.create(request);

        assertEquals("DOLPHIN_SEATUNNEL", result.getConfig().getExecutionMode());
        assertEquals("SEATUNNEL", result.getConfig().getEngine());
        assertTrue(result.isManaged());
        assertFalse(result.isNativeDatax());
        verifyNoInteractions(runtime);
    }

    @Test
    void retiredEnginesAndModesCannotBeCreated() {
        var request = new FullSyncWizardSaveReqVO();
        request.setStep(1);
        for (String engine : List.of("DATAX", "DBSWITCH")) {
            var config = config();
            config.setEngine(engine);
            request.setConfig(config);
            assertThrows(RuntimeException.class, () -> service.create(request));
        }
        for (String mode : List.of("DBSWITCH", "DOLPHIN_DATAX", "DOLPHIN_DBSWITCH")) {
            var config = config();
            config.setExecutionMode(mode);
            request.setConfig(config);
            assertThrows(RuntimeException.class, () -> service.create(request));
        }
        verifyNoInteractions(mapper, runtime);
    }

    @Test
    void savingAnUnpublishedLegacyDraftMovesItToSeaTunnel() {
        var row = draft();
        row.setExecutionMode(FullSyncWizardService.EXECUTION_MODE_DOLPHIN_DATAX);
        when(mapper.lock(9L)).thenReturn(row);
        when(mapper.selectById(9L)).thenReturn(row);
        var request = new FullSyncWizardSaveReqVO();
        request.setStep(1);
        request.setExpectedRevision(2L);
        request.setConfig(config());

        service.saveStep(9L, request);

        var update = org.mockito.ArgumentCaptor.forClass(FullSyncWizardDO.class);
        verify(mapper).updateById(update.capture());
        assertEquals("DOLPHIN_SEATUNNEL", update.getValue().getExecutionMode());
        assertEquals("SEATUNNEL", JsonUtils.parseObject(update.getValue().getConfigJson(),
                FullSyncWizardConfigVO.class).getEngine());
        verifyNoInteractions(planCompiler, runtime);
    }

    @Test
    void legacyDraftThatAlreadyReachedDsCannotBeEditedIntoAnotherEngine() {
        var row = draft();
        row.setExecutionMode(FullSyncWizardService.EXECUTION_MODE_DOLPHIN_DBSWITCH);
        row.setStatus(FullSyncWizardService.STATUS_FAILED);
        row.setDsWorkflowCode(333L);
        when(mapper.lock(9L)).thenReturn(row);
        var request = new FullSyncWizardSaveReqVO();
        request.setStep(1);
        request.setExpectedRevision(2L);
        request.setConfig(config());

        assertThrows(RuntimeException.class, () -> service.saveStep(9L, request));

        verify(mapper, never()).updateById(any(FullSyncWizardDO.class));
        verifyNoInteractions(planCompiler, runtime);
    }

    @Test
    void retiredEngineTaskCanOnlyBeWoundDown() {
        var row = draft();
        var config = config();
        config.setEngine("DATAX");
        config.setTaskType(3);
        config.setExecutionMethod("CRON");
        config.setCron("0 0 3 * * ?");
        config.setNativePlanFingerprint("verified");
        config.setNativePlanRepeatable(true);
        config.setTaskStatus(1);
        config.setScheduleEnabled(true);
        row.setConfigJson(JsonUtils.toJsonString(config));
        row.setExecutionMode(FullSyncWizardService.EXECUTION_MODE_DOLPHIN_DATAX);
        row.setStatus(FullSyncWizardService.STATUS_SUBMITTED);
        row.setDsProjectCode(100L);
        row.setDsWorkflowCode(333L);
        row.setDsScheduleId(77);
        var stored = store(row);
        var command = new FullSyncWizardCommandReqVO();
        command.setExpectedRevision(2L);
        command.setEnabled(true);
        var publish = new FullSyncWizardSubmitReqVO();
        publish.setExpectedRevision(2L);

        assertThrows(RuntimeException.class, () -> service.run(9L, command));
        assertThrows(RuntimeException.class, () -> service.schedule(9L, command));
        assertThrows(RuntimeException.class, () -> service.submit(9L, publish));
        assertEquals(2L, stored.get().getRevision());

        when(runtime.findSchedule(any())).thenReturn(new FullSyncDsRuntime.Schedule(77, true),
                new FullSyncDsRuntime.Schedule(77, false));
        command.setEnabled(false);
        var paused = service.schedule(9L, command);
        assertFalse(paused.getConfig().getScheduleEnabled());
        verify(runtime).setSchedule(any(), eq(77), eq(false));

        command.setExpectedRevision(paused.getRevision());
        var offline = service.offline(9L, command);
        assertEquals(0, offline.getConfig().getTaskStatus());
        verify(runtime).release(any(), eq(false));
        verify(planCompiler, never()).compile(any(), any());
        verify(runtime, never()).trigger(any(), any(), any());
    }

    @Test
    void validationReturnsThePublishedExecutionRestrictionBeforeSubmission() {
        var wizard = new FullSyncWizardDO();
        var config = config();
        wizard.setConfigJson(cn.iocoder.yudao.framework.common.util.json.JsonUtils.toJsonString(config));
        wizard.setCurrentStep(4);
        wizard.setExecutionMode(FullSyncWizardService.EXECUTION_MODE_DOLPHIN_SEATUNNEL);
        when(mapper.selectById(17L)).thenReturn(wizard);
        doThrow(new cn.iocoder.yudao.framework.common.exception.ServiceException(1_500_013_034, "不支持覆盖已有目标表"))
                .when(planCompiler).compile(eq(17L), any());
        var result = service.validate(17L);
        assertFalse(result.getValid());
        assertTrue(result.getMessages().contains("不支持覆盖已有目标表"));
        verifyNoInteractions(runtime);
    }

    @Test
    void validationReportsRetiredEngineWithoutCompiling() {
        var wizard = new FullSyncWizardDO();
        wizard.setConfigJson(JsonUtils.toJsonString(config()));
        wizard.setCurrentStep(4);
        wizard.setExecutionMode(FullSyncWizardService.EXECUTION_MODE_DOLPHIN_DBSWITCH);
        when(mapper.selectById(17L)).thenReturn(wizard);

        var result = service.validate(17L);

        assertFalse(result.getValid());
        assertTrue(result.getMessages().getFirst().contains("已停用"));
        verifyNoInteractions(planCompiler, runtime, databaseService);
    }

    @Test
    void pageKeepsConfigurationAndAuditWithoutCallingExecution() {
        FullSyncWizardPageReqVO request = new FullSyncWizardPageReqVO();
        request.setTaskName("' OR 1=1 --");
        request.setSourceDatabaseId(11L);
        request.setTargetDatabaseId(12L);
        FullSyncWizardConfigVO config = config();
        config.setResponsibleName("负责人");
        config.setTableProperties(java.util.Map.of("users", java.util.Map.of("targetTableName", "ods_users")));
        FullSyncWizardDO row = new FullSyncWizardDO();
        row.setId(9007199254740993L);
        row.setRevision(2L);
        row.setCreator("42");
        row.setCreateTime(java.time.LocalDateTime.of(2026, 11, 1, 12, 0));
        row.setConfigJson(cn.iocoder.yudao.framework.common.util.json.JsonUtils.toJsonString(config));
        when(mapper.selectPage(eq(request), any(Wrapper.class)))
                .thenReturn(new PageResult<>(java.util.List.of(row), 1L));

        var result = service.page(request);

        assertEquals(1L, result.getTotal());
        assertEquals(row.getId(), result.getList().getFirst().getId());
        assertEquals("42", result.getList().getFirst().getCreator());
        assertEquals(row.getCreateTime(), result.getList().getFirst().getCreateTime());
        assertEquals(config.getTableProperties(), result.getList().getFirst().getConfig().getTableProperties());
        assertEquals("负责人", result.getList().getFirst().getConfig().getResponsibleName());
        verifyNoInteractions(databaseService, planCompiler, runtime);
    }

    @Test
    void deleteRejectsStaleRevision() {
        FullSyncWizardDO row = draft();
        when(mapper.lock(9L)).thenReturn(row);

        assertThrows(RuntimeException.class, () -> service.delete(9L, 1L));

        verify(mapper, never()).deleteById(any(Long.class));
    }

    @Test
    void deleteRejectsExternalSubmissionStates() {
        FullSyncWizardDO row = draft();
        when(mapper.lock(9L)).thenReturn(row);
        for (String state : java.util.List.of("SUBMITTING", "SUBMITTED", "UNKNOWN")) {
            row.setStatus(state);
            assertThrows(RuntimeException.class, () -> service.delete(9L, 2L));
        }

        verify(mapper, never()).deleteById(any(Long.class));
        verifyNoInteractions(planCompiler, runtime);
    }

    @Test
    void deleteDraftUsesLogicalDeleteWithoutCallingExecution() {
        when(mapper.lock(9L)).thenReturn(draft());

        service.delete(9L, 2L);

        verify(mapper).deleteById(9L);
        verifyNoInteractions(databaseService, planCompiler, runtime);
    }

    @Test
    void uiConfigurationDefaultsRemainCompatibleAndExplicitNullIsRejected() {
        FullSyncWizardConfigVO config = cn.iocoder.yudao.framework.common.util.json.JsonUtils.parseObject(
                "{\"taskName\":\"旧草稿\",\"taskType\":2}", FullSyncWizardConfigVO.class);
        assertEquals(0, config.getTaskStatus());
        assertEquals("MANUAL", config.getExecutionMethod());
        assertNotNull(config.getAppendColumns());
        assertNotNull(config.getTableProperties());
        try (var factory = jakarta.validation.Validation.buildDefaultValidatorFactory()) {
            var validator = factory.getValidator();
            assertTrue(validator.validate(config).isEmpty());
            config.setYarnQueue("");
            config.setWorkerGroup("");
            config.setDriverMemory("");
            config.setExecutorMemory("");
            assertTrue(validator.validate(config).isEmpty());
            config.setTaskStatus(null);
            config.setAppendColumns(java.util.Collections.singletonList(null));
            config.setTableProperties(null);
            var paths = validator.validate(config).stream()
                    .map(item -> item.getPropertyPath().toString()).toList();
            assertTrue(paths.contains("taskStatus"));
            assertTrue(paths.contains("tableProperties"));
            assertTrue(paths.stream().anyMatch(path -> path.startsWith("appendColumns")));
        }
    }

    private static FullSyncWizardDO draft() {
        FullSyncWizardDO row = new FullSyncWizardDO();
        row.setId(9L);
        row.setRevision(2L);
        row.setStatus(FullSyncWizardService.STATUS_DRAFT);
        row.setExecutionMode(FullSyncWizardService.EXECUTION_MODE_DOLPHIN_SEATUNNEL);
        row.setCurrentStep(4);
        row.setConfigJson(JsonUtils.toJsonString(config()));
        return row;
    }

    @Test
    void clientCannotSaveExternalExecutionIdentityOrRawParameters() {
        var config = config();
        config.setDsProjectCode(100L);
        config.setDsSourceDatasourceCode(11L);
        config.setDsTargetDatasourceCode(12L);
        config.setDsWorkerGroup("outside");
        config.setDsTenantCode("outside");
        config.setDataxJobJson("{\"job\":{}}");
        config.setNativePlanFingerprint("forged");
        config.setTaskStatus(1);
        config.setScheduleEnabled(true);
        var request = new FullSyncWizardSaveReqVO();
        request.setStep(1);
        request.setConfig(config);
        doAnswer(invocation -> {
            invocation.<FullSyncWizardDO>getArgument(0).setId(9L);
            return 1;
        }).when(mapper).insert(any(FullSyncWizardDO.class));

        var response = service.create(request);

        assertTrue(response.isManaged());
        assertFalse(response.isNativeDatax());
        assertNull(response.getConfig().getDsProjectCode());
        assertNull(response.getConfig().getDataxJobJson());
        assertNull(response.getConfig().getNativePlanFingerprint());
        assertEquals(0, response.getConfig().getTaskStatus());
        assertFalse(response.getConfig().getScheduleEnabled());
        verifyNoInteractions(planCompiler, runtime);
    }

    @Test
    void publishPersistsDefinitionBeforeReleaseAndDoesNotStartExecution() {
        var row = draft();
        var stored = store(row);
        var plan = new FullSyncPlanCompiler.Plan(100L, "default", "datahub", -1L, List.of(), "verified", false);
        when(planCompiler.compile(eq(9L), any())).thenReturn(plan);
        when(runtime.createWorkflow(any(), any(), eq(plan.nodes()), eq(-1L))).thenReturn(333L);
        doAnswer(input -> {
            assertEquals(333L, stored.get().getDsWorkflowCode());
            return null;
        }).when(runtime).release(any(), eq(true));
        when(runtime.online(any())).thenReturn(true);
        var request = new FullSyncWizardSubmitReqVO();
        request.setExpectedRevision(2L);

        var result = service.submit(9L, request);

        assertEquals("SUBMITTED", result.getStatus());
        assertEquals(333L, result.getDsWorkflowCode());
        assertEquals(1, result.getConfig().getTaskStatus());
        assertFalse(result.getConfig().getScheduleEnabled());
        assertFalse(result.getRepeatable());
        assertNull(result.getConfig().getNativePlanFingerprint());
        verify(runtime, never()).trigger(any(), any(), any());
    }

    @Test
    void unknownRunRequiresMatchingRemoteInstanceAndNeverResubmits() {
        var row = draft();
        var config = config();
        config.setNativePlanFingerprint("verified");
        config.setNativePlanRepeatable(false);
        row.setConfigJson(JsonUtils.toJsonString(config));
        row.setStatus("UNKNOWN");
        row.setDsProjectCode(100L);
        row.setDsWorkflowCode(333L);
        row.setSubmitRequestId("RUN:old-token");
        var stored = store(row);
        var request = new FullSyncWizardCommandReqVO();
        request.setExpectedRevision(2L);
        when(runtime.findTriggeredInstance(any())).thenReturn(null, 456);

        assertThrows(RuntimeException.class, () -> service.reconcile(9L, request));
        assertEquals("UNKNOWN", stored.get().getStatus());
        when(runtime.online(any())).thenReturn(true);
        when(runtime.findSchedule(any())).thenReturn(new FullSyncDsRuntime.Schedule(null, false));
        var recovered = service.reconcile(9L, request);

        assertEquals("SUBMITTED", recovered.getStatus());
        assertEquals(456, recovered.getDsInstanceId());
        verify(runtime, never()).trigger(any(), any(), any());
    }

    private AtomicReference<FullSyncWizardDO> store(FullSyncWizardDO row) {
        var stored = new AtomicReference<>(row);
        when(mapper.selectById(9L)).thenAnswer(invocation -> BeanUtils.toBean(stored.get(), FullSyncWizardDO.class));
        when(mapper.lock(9L)).thenAnswer(invocation -> BeanUtils.toBean(stored.get(), FullSyncWizardDO.class));
        when(mapper.updateById(any(FullSyncWizardDO.class))).thenAnswer(invocation -> {
            var saved = invocation.<FullSyncWizardDO>getArgument(0);
            stored.set(BeanUtils.toBean(saved, FullSyncWizardDO.class));
            return 1;
        });
        lenient().when(transactionTemplate.execute(any())).thenAnswer(invocation ->
                invocation.<TransactionCallback<?>>getArgument(0).doInTransaction(null));
        doAnswer(invocation -> {
            invocation.<Consumer<org.springframework.transaction.TransactionStatus>>getArgument(0).accept(null);
            return null;
        }).when(transactionTemplate).executeWithoutResult(any());
        return stored;
    }

    private static FullSyncWizardConfigVO config() {
        FullSyncWizardConfigVO config = new FullSyncWizardConfigVO();
        config.setTaskName("整库同步");
        config.setSourceDatabaseId(11L);
        config.setTargetDatabaseId(12L);
        config.setSourceSelectedTables(java.util.List.of("users"));
        config.setTaskType(2);
        return config;
    }
}

