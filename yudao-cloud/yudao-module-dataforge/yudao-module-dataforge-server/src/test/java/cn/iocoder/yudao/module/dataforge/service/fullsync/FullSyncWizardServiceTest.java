package cn.iocoder.yudao.module.dataforge.service.fullsync;

import cn.iocoder.yudao.module.dataforge.controller.admin.fullsync.vo.FullSyncWizardConfigVO;
import cn.iocoder.yudao.module.dataforge.controller.admin.fullsync.vo.FullSyncWizardSaveReqVO;
import cn.iocoder.yudao.module.dataforge.controller.admin.fullsync.vo.FullSyncWizardPageReqVO;
import cn.iocoder.yudao.module.dataforge.controller.admin.fullsync.vo.FullSyncWizardSubmitReqVO;
import cn.iocoder.yudao.module.dataforge.controller.admin.fullsync.vo.FullSyncWizardCommandReqVO;
import cn.iocoder.yudao.framework.common.util.json.JsonUtils;
import cn.iocoder.yudao.framework.common.util.object.BeanUtils;
import cn.iocoder.yudao.framework.common.pojo.PageResult;
import cn.iocoder.yudao.framework.common.exception.ServiceException;
import cn.iocoder.yudao.framework.dolphinscheduler.DolphinSchedulerException;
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
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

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
    private FullSyncCdcPrecheck cdcPrecheck;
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
        ReflectionTestUtils.setField(service, "planCompiler", planCompiler);
        ReflectionTestUtils.setField(service, "runtime", runtime);
        ReflectionTestUtils.setField(service, "cdcPrecheck", cdcPrecheck);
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
        assertNull(result.getStreamJobId());
        assertNull(result.getStreamSlotName());
        verifyNoInteractions(runtime);
    }

    @Test
    void onlySeaTunnelIsAcceptedAsEngineAndExecutionMode() {
        var request = new FullSyncWizardSaveReqVO();
        request.setStep(1);
        for (String engine : List.of("SPARK", "FLINK", "OTHER")) {
            var config = config();
            config.setEngine(engine);
            request.setConfig(config);
            assertThrows(RuntimeException.class, () -> service.create(request));
        }
        for (String mode : List.of("DOLPHIN_SPARK", "DOLPHIN_FLINK", "LOCAL")) {
            var config = config();
            config.setExecutionMode(mode);
            request.setConfig(config);
            assertThrows(RuntimeException.class, () -> service.create(request));
        }
        verifyNoInteractions(mapper, runtime);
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
    void parallelLimitIsKeptOnlyWhereTablesActuallyRunInParallel() {
        var row = draft();
        when(mapper.lock(9L)).thenReturn(row);
        when(mapper.selectById(9L)).thenReturn(row);
        var request = new FullSyncWizardSaveReqVO();
        request.setStep(4);
        request.setExpectedRevision(2L);
        var continuing = config();
        continuing.setErrorContinue(true);
        var stopping = config();
        var stream = realtimeConfig();
        for (var mode : java.util.List.of(continuing, stopping, stream)) {
            mode.setMaxParallelTables(5);
            request.setConfig(mode);
            service.saveStep(9L, request);
        }

        var writes = org.mockito.ArgumentCaptor.forClass(FullSyncWizardDO.class);
        verify(mapper, times(3)).updateById(writes.capture());
        var saved = writes.getAllValues().stream()
                .map(write -> JsonUtils.parseObject(write.getConfigJson(), FullSyncWizardConfigVO.class)).toList();
        assertEquals(5, saved.get(0).getMaxParallelTables());
        // 按表顺序执行的任务和只有一个作业的实时任务，同一时刻本来就只跑一份。
        assertNull(saved.get(1).getMaxParallelTables());
        assertNull(saved.get(2).getMaxParallelTables());
    }

    @Test
    void validationDoesNotListEverySourceTableJustToCountThem() {
        var wizard = new FullSyncWizardDO();
        wizard.setConfigJson(JsonUtils.toJsonString(config()));
        wizard.setCurrentStep(4);
        wizard.setExecutionMode(FullSyncWizardService.EXECUTION_MODE_DOLPHIN_SEATUNNEL);
        when(mapper.selectById(17L)).thenReturn(wizard);
        when(planCompiler.compile(eq(17L), any())).thenReturn(batchPlan(false));

        var result = service.validate(17L);

        assertTrue(result.getValid(), String.valueOf(result.getMessages()));
        assertEquals(1, result.getSelectedTableCount());
        // 表结构由计划编译逐表核对；来源库有几千张表时，再整库列一遍只为了一个没人看的数字。
        verifyNoInteractions(databaseService);
    }

    @Test
    void validationListsEveryFailingTableAsItsOwnMessage() {
        var wizard = new FullSyncWizardDO();
        wizard.setConfigJson(JsonUtils.toJsonString(config()));
        wizard.setCurrentStep(4);
        wizard.setExecutionMode(FullSyncWizardService.EXECUTION_MODE_DOLPHIN_SEATUNNEL);
        when(mapper.selectById(17L)).thenReturn(wizard);
        var summary = new ServiceException(1_500_013_028, "整库同步向导步骤校验失败：共 2 张表未通过核对");
        summary.addSuppressed(new ServiceException(1_500_013_028, "来源表 items：目标表缺少字段 sku"));
        summary.addSuppressed(new ServiceException(1_500_013_028, "来源表 users：字段 id 放不下"));
        doThrow(summary).when(planCompiler).compile(eq(17L), any());

        var result = service.validate(17L);

        assertFalse(result.getValid());
        assertEquals(List.of("来源表 items：目标表缺少字段 sku", "来源表 users：字段 id 放不下"), result.getMessages());
    }

    @Test
    void tableSelectionBeyondTheTaskLimitIsRefusedAsSoonAsTheStepIsSaved() {
        var row = draft();
        when(mapper.lock(9L)).thenReturn(row);
        var request = new FullSyncWizardSaveReqVO();
        request.setStep(2);
        request.setExpectedRevision(2L);
        var config = config();
        config.setSourceSelectedTables(java.util.stream.IntStream.rangeClosed(1, 101).mapToObj(n -> "t" + n).toList());
        request.setConfig(config);

        var failure = assertThrows(ServiceException.class, () -> service.saveStep(9L, request));

        assertTrue(failure.getMessage().contains("最多选择 100 张来源表"), failure.getMessage());
        verify(mapper, never()).updateById(any(FullSyncWizardDO.class));

        when(mapper.selectById(9L)).thenReturn(row);
        config.setSourceSelectedTables(java.util.stream.IntStream.rangeClosed(1, 100).mapToObj(n -> "t" + n).toList());
        assertDoesNotThrow(() -> service.saveStep(9L, request));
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
        runTransactions();

        assertThrows(RuntimeException.class, () -> service.delete(9L, 1L));

        verify(mapper, never()).deleteById(any(Long.class));
    }

    @Test
    void deleteRejectsExternalSubmissionStates() {
        FullSyncWizardDO row = draft();
        when(mapper.lock(9L)).thenReturn(row);
        runTransactions();
        for (String state : java.util.List.of("SUBMITTING", "SUBMITTED", "UNKNOWN")) {
            row.setStatus(state);
            assertThrows(RuntimeException.class, () -> service.delete(9L, 2L));
        }

        verify(mapper, never()).deleteById(any(Long.class));
        verifyNoInteractions(planCompiler, runtime);
    }

    @Test
    void deletingADraftThatWasPublishedBeforeRemovesItsWorkflowFromTheSchedulerAfterTheLocalDelete() {
        var row = draft();
        row.setDsProjectCode(100L);
        row.setDsWorkflowCode(200L);
        when(mapper.lock(9L)).thenReturn(row);
        runTransactions();

        service.delete(9L, 2L);

        var order = inOrder(mapper, runtime);
        order.verify(mapper).deleteById(9L);
        order.verify(runtime).remove(row);
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void schedulerCleanupFailureIsLoggedAndDoesNotKeepTheTaskFromBeingDeleted(CapturedOutput output) {
        var row = draft();
        row.setDsProjectCode(100L);
        row.setDsWorkflowCode(200L);
        when(mapper.lock(9L)).thenReturn(row);
        runTransactions();
        doThrow(new FullSyncDsRuntime.Unconfirmed("DS 操作未获得成功回执")).when(runtime).remove(any());

        assertDoesNotThrow(() -> service.delete(9L, 2L));

        verify(mapper).deleteById(9L);
        assertTrue(output.getOut().contains("wizard=9") && output.getOut().contains("project=100")
                && output.getOut().contains("workflow=200"), output.getOut());
    }

    /** 让事务模板直接执行回调。 */
    private void runTransactions() {
        when(transactionTemplate.execute(any())).thenAnswer(invocation ->
                invocation.<TransactionCallback<?>>getArgument(0).doInTransaction(null));
    }

    @Test
    void deleteDraftUsesLogicalDeleteWithoutCallingExecution() {
        when(mapper.lock(9L)).thenReturn(draft());
        runTransactions();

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
        config.setNativePlanFingerprint("forged");
        config.setNativePlanRepeatable(true);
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

        assertNull(response.getConfig().getNativePlanFingerprint());
        assertNull(response.getConfig().getNativePlanRepeatable());
        assertNull(response.getRepeatable());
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
        verifyNoInteractions(cdcPrecheck);
    }

    @Test
    void stepFourTiesRealtimeToItsTaskTypeAndFixesTheSingleInstanceSettings() {
        var row = draft();
        when(mapper.lock(9L)).thenReturn(row);
        when(mapper.selectById(9L)).thenReturn(row);
        var request = new FullSyncWizardSaveReqVO();
        request.setStep(4);
        request.setExpectedRevision(2L);

        var withCron = realtimeConfig();
        withCron.setCron("0 0 3 * * ?");
        var wrongType = realtimeConfig();
        wrongType.setTaskType(2);
        var wrongMethod = config();
        wrongMethod.setTaskType(1);
        for (var rejected : List.of(withCron, wrongType, wrongMethod)) {
            request.setConfig(rejected);
            assertThrows(RuntimeException.class, () -> service.saveStep(9L, request));
        }
        verify(mapper, never()).updateById(any(FullSyncWizardDO.class));

        var realtime = realtimeConfig();
        realtime.setExecutionStrategy("PARALLEL");
        realtime.setDelayTime(5);
        request.setConfig(realtime);
        service.saveStep(9L, request);
        var batch = config();
        batch.setCdcStartupMode("LATEST");
        batch.setCdcSyncDelete(false);
        request.setConfig(batch);
        service.saveStep(9L, request);

        var update = org.mockito.ArgumentCaptor.forClass(FullSyncWizardDO.class);
        verify(mapper, times(2)).updateById(update.capture());
        var saved = JsonUtils.parseObject(update.getAllValues().get(0).getConfigJson(), FullSyncWizardConfigVO.class);
        assertEquals("SERIAL_DISCARD", saved.getExecutionStrategy());
        assertEquals(0, saved.getDelayTime());
        assertEquals("INITIAL", saved.getCdcStartupMode());
        assertTrue(saved.getCdcSyncDelete());
        var savedBatch = JsonUtils.parseObject(update.getAllValues().get(1).getConfigJson(),
                FullSyncWizardConfigVO.class);
        assertNull(savedBatch.getCdcStartupMode());
        assertNull(savedBatch.getCdcSyncDelete());
        verifyNoInteractions(planCompiler, runtime, cdcPrecheck);
    }

    @Test
    void unpublishConfirmsOfflineAndRepublishesEditedDraftOnItsOriginalWorkflow() {
        var stored = store(published(config()));
        when(runtime.findSchedule(any())).thenReturn(new FullSyncDsRuntime.Schedule(null, false));
        when(runtime.online(any())).thenReturn(true, false, false, true);
        assertThrows(RuntimeException.class, () -> service.delete(9L, 2L));
        var draft = service.unpublish(9L, command(2L, null));
        assertEquals("DRAFT", draft.getStatus());
        assertEquals(0, draft.getConfig().getTaskStatus());
        assertEquals(333L, draft.getDsWorkflowCode());
        verify(runtime).release(any(), eq(false));

        var edited = config();
        edited.setTaskName("更新后的配置");
        var save = new FullSyncWizardSaveReqVO();
        save.setConfig(edited);
        save.setStep(4);
        save.setExpectedRevision(draft.getRevision());
        // MyBatis 对 saveStep 的局部更新保留既有工作流编号。
        doAnswer(call -> {
            var update = call.<FullSyncWizardDO>getArgument(0);
            if (update.getDsWorkflowCode() == null) {
                update.setDsWorkflowCode(stored.get().getDsWorkflowCode());
                update.setDsProjectCode(stored.get().getDsProjectCode());
            }
            stored.set(BeanUtils.toBean(update, FullSyncWizardDO.class));
            return 1;
        }).when(mapper).updateById(any(FullSyncWizardDO.class));
        var saved = service.saveStep(9L, save);
        var plan = new FullSyncPlanCompiler.Plan(100L, "default", "datahub", 77L, List.of(), "new-plan", true);
        when(planCompiler.compile(eq(9L), any())).thenReturn(plan);
        var publish = new FullSyncWizardSubmitReqVO();
        publish.setExpectedRevision(saved.getRevision());
        var result = service.submit(9L, publish);
        assertEquals("SUBMITTED", result.getStatus());
        assertEquals(1, result.getConfig().getTaskStatus());
        assertEquals("更新后的配置", result.getConfig().getTaskName());
        assertEquals(333L, result.getDsWorkflowCode());
        verify(runtime).updateWorkflow(any(), any(), eq(plan.nodes()), eq(77L));
        verify(runtime, never()).createWorkflow(any(), any(), any(), any());
        assertThrows(RuntimeException.class, () -> service.delete(9L, result.getRevision()));
    }

    @Test
    void unpublishRefusesStaleRevisionActiveScheduleAndRunningInstances() {
        var current = published(config());
        when(mapper.selectById(9L)).thenReturn(current);
        assertThrows(RuntimeException.class, () -> service.unpublish(9L, command(1L, null)));
        verifyNoInteractions(runtime);
        when(runtime.findSchedule(any())).thenReturn(new FullSyncDsRuntime.Schedule(8, true),
                new FullSyncDsRuntime.Schedule(8, false));
        assertThrows(RuntimeException.class, () -> service.unpublish(9L, command(2L, null)));
        when(runtime.activeInstances(any())).thenReturn(List.of(new FullSyncDsRuntime.ActiveInstance(11, "RUNNING_EXECUTION")));
        assertThrows(RuntimeException.class, () -> service.unpublish(9L, command(2L, null)));
        verify(mapper, never()).updateById(any(FullSyncWizardDO.class));
        verify(runtime, never()).release(any(), anyBoolean());
    }

    @Test
    void interruptedUnpublishReconcilesToDraftOnlyAfterRemoteConfirmation() {
        var stored = store(published(config()));
        when(runtime.findSchedule(any())).thenReturn(new FullSyncDsRuntime.Schedule(null, false));
        when(runtime.online(any())).thenReturn(true, false);
        doThrow(new IllegalStateException("response lost")).when(runtime).release(any(), eq(false));
        assertThrows(RuntimeException.class, () -> service.unpublish(9L, command(2L, null)));
        assertEquals("UNKNOWN", stored.get().getStatus());
        assertThrows(RuntimeException.class, () -> service.delete(9L, stored.get().getRevision()));
        var result = service.reconcile(9L, command(stored.get().getRevision(), null));
        assertEquals("DRAFT", result.getStatus());
        assertFalse(result.getConfig().getScheduleEnabled());
        service.delete(9L, result.getRevision());
        verify(mapper).deleteById(9L);
        verify(runtime, times(1)).release(any(), anyBoolean());
    }

    @Test
    void failedRevisionOfOfflineDefinitionCanBeReconciledWithoutPublishingTheOldDefinition() {
        var row = published(config());
        row.setStatus("DRAFT");
        var stored = store(row);
        var plan = new FullSyncPlanCompiler.Plan(100L, "default", "datahub", 77L, List.of(), "new-plan", true);
        when(runtime.findSchedule(any())).thenReturn(new FullSyncDsRuntime.Schedule(null, false));
        when(planCompiler.compile(eq(9L), any())).thenReturn(plan);
        doThrow(new IllegalStateException("update response lost")).when(runtime).updateWorkflow(any(), any(), any(), any());
        var request = new FullSyncWizardSubmitReqVO();
        request.setExpectedRevision(row.getRevision());
        assertThrows(RuntimeException.class, () -> service.submit(9L, request));
        assertEquals("UNKNOWN", stored.get().getStatus());
        assertEquals("DRAFT", service.reconcile(9L, command(stored.get().getRevision(), null)).getStatus());
        verify(runtime, never()).release(any(), anyBoolean());
        verify(runtime, never()).trigger(any(), any(), any());
    }

    @Test
    void everyDirtyRowPolicyCanBeSavedAsAManualScheduledOrRealtimeDraft() {
        var row = draft();
        when(mapper.lock(9L)).thenReturn(row);
        when(mapper.selectById(9L)).thenReturn(row);
        var request = new FullSyncWizardSaveReqVO();
        request.setStep(4);
        request.setExpectedRevision(2L);
        var scheduled = config();
        scheduled.setExecutionMethod("CRON");
        scheduled.setTaskType(3);
        scheduled.setCron("0 0 3 * * ?");
        var policies = List.of("STOP", "IGNORE", "CONTINUE");
        var modes = List.of(config(), scheduled, realtimeConfig());
        for (var mode : modes) {
            for (var policy : policies) {
                mode.setErrorContinue(true);
                mode.setDirtyDataStrategy(policy);
                request.setConfig(mode);
                service.saveStep(9L, request);
            }
        }
        var writes = org.mockito.ArgumentCaptor.forClass(FullSyncWizardDO.class);
        verify(mapper, times(9)).updateById(writes.capture());
        for (int i = 0; i < writes.getAllValues().size(); i++) {
            var saved = JsonUtils.parseObject(writes.getAllValues().get(i).getConfigJson(), FullSyncWizardConfigVO.class);
            assertEquals(modes.get(i / policies.size()).getExecutionMethod(), saved.getExecutionMethod());
            assertEquals(policies.get(i % policies.size()), saved.getDirtyDataStrategy());
            assertTrue(saved.getErrorContinue());
        }
        verifyNoInteractions(planCompiler, runtime, cdcPrecheck);
    }

    @Test
    void validationOfRealtimeTaskReportsSourcePrerequisitesAndKeepsNoticesSeparate() {
        var wizard = draft();
        wizard.setConfigJson(JsonUtils.toJsonString(realtimeConfig()));
        when(mapper.selectById(9L)).thenReturn(wizard);
        when(planCompiler.compile(eq(9L), any())).thenReturn(realtimePlan());
        when(cdcPrecheck.check(any())).thenReturn(
                new FullSyncCdcPrecheck.Result(List.of("来源库未满足 CDC 日志要求"), List.of("来源账号没有复制权限")),
                new FullSyncCdcPrecheck.Result(List.of(), List.of("来源账号没有复制权限")));

        var blocked = service.validate(9L);
        assertFalse(blocked.getValid());
        assertEquals(List.of("来源库未满足 CDC 日志要求"), blocked.getMessages());
        assertEquals(List.of("来源账号没有复制权限"), blocked.getNotices());

        var passed = service.validate(9L);
        assertTrue(passed.getValid());
        assertEquals(List.of("来源账号没有复制权限"), passed.getNotices());
        verifyNoInteractions(runtime);
    }

    @Test
    void publishingRealtimeTaskStopsOnMissingSourcePrerequisitesBeforeTouchingDs() {
        var row = draft();
        row.setConfigJson(JsonUtils.toJsonString(realtimeConfig()));
        when(mapper.selectById(9L)).thenReturn(row);
        when(planCompiler.compile(eq(9L), any())).thenReturn(realtimePlan());
        when(cdcPrecheck.check(any())).thenReturn(new FullSyncCdcPrecheck.Result(
                List.of("以下来源表需先执行 ALTER TABLE <表名> REPLICA IDENTITY FULL：users"), List.of()));
        var request = new FullSyncWizardSubmitReqVO();
        request.setExpectedRevision(2L);

        var failure = assertThrows(cn.iocoder.yudao.framework.common.exception.ServiceException.class,
                () -> service.submit(9L, request));

        assertTrue(failure.getMessage().contains("REPLICA IDENTITY FULL"));
        verifyNoInteractions(runtime, transactionTemplate);
        verify(mapper, never()).updateById(any(FullSyncWizardDO.class));
    }

    @Test
    void startingRealtimeSyncUsesANewRunNumberEachTimeAndResyncStartsANewCheckpointChain() {
        var stored = store(published(realtimeConfig()));
        when(planCompiler.compile(eq(9L), any())).thenReturn(realtimePlan());
        when(cdcPrecheck.check(any())).thenReturn(new FullSyncCdcPrecheck.Result(List.of(), List.of()));
        when(runtime.online(any())).thenReturn(true);
        when(runtime.activeInstances(any())).thenReturn(List.of());
        when(runtime.trigger(any(), any(), eq(-1L), any())).thenReturn(456, 457, 458);
        var command = command(2L, true);

        var started = service.stream(9L, command);

        assertEquals("SUBMITTED", started.getStatus());
        assertTrue(started.getConfig().getScheduleEnabled());
        assertEquals(1, started.getStreamRunNo());
        assertEquals(1, started.getStreamBaseRunNo());
        assertEquals("9000001", started.getStreamJobId());
        assertEquals("dh_full_sync_9", started.getStreamSlotName());
        assertEquals(456, started.getDsInstanceId());
        assertTrue(stored.get().getSubmitRequestId().startsWith("STREAM_ON:"));
        verify(runtime).trigger(any(), any(), eq(-1L), eq(Map.of("full_sync_run", 1, "full_sync_base", 1)));

        // 作业自行失败后直接再次启动：换新的作业编号，断点链起点不变，由启动器从上一次的断点继续。
        command.setExpectedRevision(started.getRevision());
        var resumed = service.stream(9L, command);
        assertEquals("9000002", resumed.getStreamJobId());
        assertEquals(1, resumed.getStreamBaseRunNo());
        verify(runtime).trigger(any(), any(), eq(-1L), eq(Map.of("full_sync_run", 2, "full_sync_base", 1)));

        command.setExpectedRevision(resumed.getRevision());
        command.setReset(true);
        var resynced = service.stream(9L, command);
        assertEquals("9000003", resynced.getStreamJobId());
        assertEquals(3, resynced.getStreamBaseRunNo());
        assertEquals(458, resynced.getDsInstanceId());
        verify(runtime).trigger(any(), any(), eq(-1L), eq(Map.of("full_sync_run", 3, "full_sync_base", 3)));
        verify(runtime, never()).stop(any(), anyInt());
    }

    @Test
    void startIsRefusedWhileAnInstanceIsStillActiveOrTheRunNumbersAreUsedUp() {
        var row = published(realtimeConfig());
        when(mapper.selectById(9L)).thenReturn(row);
        when(planCompiler.compile(eq(9L), any())).thenReturn(realtimePlan());
        when(cdcPrecheck.check(any())).thenReturn(new FullSyncCdcPrecheck.Result(List.of(), List.of()));
        when(runtime.online(any())).thenReturn(true);
        when(runtime.activeInstances(any())).thenReturn(
                List.of(new FullSyncDsRuntime.ActiveInstance(456, "READY_STOP")));

        var failure = assertThrows(RuntimeException.class, () -> service.stream(9L, command(2L, true)));

        assertTrue(failure.getMessage().contains("已在运行或正在停止"));
        verifyNoInteractions(transactionTemplate);

        row.setStreamRunNo(999_999);
        row.setStreamBaseRunNo(1);
        when(runtime.activeInstances(any())).thenReturn(List.of());
        when(mapper.lock(9L)).thenReturn(row);
        when(transactionTemplate.execute(any())).thenAnswer(invocation ->
                invocation.<TransactionCallback<?>>getArgument(0).doInTransaction(null));
        assertThrows(RuntimeException.class, () -> service.stream(9L, command(2L, true)));
        verify(mapper, never()).updateById(any(FullSyncWizardDO.class));
        verify(runtime, never()).trigger(any(), any(), any(), any());
    }

    @Test
    void stoppingRealtimeSyncStopsRunningInstancesAndTurnsTheSwitchOff() {
        var config = realtimeConfig();
        config.setScheduleEnabled(true);
        var stored = store(published(config));
        when(runtime.activeInstances(any())).thenReturn(List.of(
                new FullSyncDsRuntime.ActiveInstance(456, "RUNNING_EXECUTION"),
                new FullSyncDsRuntime.ActiveInstance(457, "READY_STOP")));

        var stopped = service.stream(9L, command(2L, false));

        assertEquals("SUBMITTED", stopped.getStatus());
        assertFalse(stopped.getConfig().getScheduleEnabled());
        assertTrue(stored.get().getSubmitRequestId().startsWith("STREAM_OFF:"));
        verify(runtime).stop(any(), eq(456));
        verify(runtime, never()).stop(any(), eq(457));
        verifyNoInteractions(planCompiler, cdcPrecheck);
    }

    @Test
    void realtimeTaskHasNoSingleRunOrCronScheduleAndBatchTaskHasNoStreamSwitch() {
        when(mapper.selectById(9L)).thenReturn(published(realtimeConfig()), published(realtimeConfig()),
                published(config()));

        assertTrue(assertThrows(RuntimeException.class, () -> service.run(9L, command(2L, null)))
                .getMessage().contains("实时同步没有单次执行"));
        assertThrows(RuntimeException.class, () -> service.schedule(9L, command(2L, true)));
        assertThrows(RuntimeException.class, () -> service.stream(9L, command(2L, true)));

        verifyNoInteractions(planCompiler, runtime, transactionTemplate, cdcPrecheck);
    }

    @Test
    void offlineOfRealtimeTaskWaitsUntilTheStreamHasStopped() {
        var config = realtimeConfig();
        config.setScheduleEnabled(true);
        when(mapper.selectById(9L)).thenReturn(published(config));
        assertTrue(assertThrows(RuntimeException.class, () -> service.offline(9L, command(2L, null)))
                .getMessage().contains("请先停止实时同步"));

        var stored = store(published(realtimeConfig()));
        when(runtime.activeInstances(any())).thenReturn(
                List.of(new FullSyncDsRuntime.ActiveInstance(456, "READY_STOP")), List.of());
        assertTrue(assertThrows(RuntimeException.class, () -> service.offline(9L, command(2L, null)))
                .getMessage().contains("仍在运行或正在停止"));
        verify(runtime, never()).release(any(), anyBoolean());
        assertEquals(2L, stored.get().getRevision());

        when(runtime.findSchedule(any())).thenReturn(new FullSyncDsRuntime.Schedule(null, false));
        when(runtime.online(any())).thenReturn(false);
        var offline = service.offline(9L, command(2L, null));

        assertEquals(0, offline.getConfig().getTaskStatus());
        verify(runtime).release(any(), eq(false));
    }

    @Test
    void unknownStreamStartIsSettledFromTheRealInstanceAndNeverResubmitted() {
        var row = published(realtimeConfig());
        row.setStatus("UNKNOWN");
        row.setSubmitRequestId("STREAM_ON:old-token");
        row.setStreamRunNo(1);
        row.setStreamBaseRunNo(1);
        row.setUpdateTime(LocalDateTime.now());
        var stored = store(row);
        when(runtime.findTriggeredInstance(any())).thenReturn(null, 456);

        // 刚触发时实例可能还查不到，不能就此认定启动没有生效。
        assertThrows(RuntimeException.class, () -> service.reconcile(9L, command(2L, null)));
        assertEquals("UNKNOWN", stored.get().getStatus());

        when(runtime.online(any())).thenReturn(true);
        when(runtime.activeInstances(any())).thenReturn(
                List.of(new FullSyncDsRuntime.ActiveInstance(456, "RUNNING_EXECUTION")));
        var recovered = service.reconcile(9L, command(2L, null));

        assertEquals("SUBMITTED", recovered.getStatus());
        assertTrue(recovered.getConfig().getScheduleEnabled());
        assertEquals(456, recovered.getDsInstanceId());
        assertEquals("9000001", recovered.getStreamJobId());
        verify(runtime, never()).findSchedule(any());
        verify(runtime, never()).trigger(any(), any(), any(), any());
    }

    @Test
    void streamStartThatNeverReachedDsIsRecordedAsStoppedAfterTheGracePeriod() {
        var config = realtimeConfig();
        config.setScheduleEnabled(true);
        var row = published(config);
        row.setStatus("UNKNOWN");
        row.setSubmitRequestId("STREAM_ON:old-token");
        row.setStreamRunNo(4);
        row.setStreamBaseRunNo(2);
        row.setUpdateTime(LocalDateTime.now().minusMinutes(5));
        var stored = store(row);
        when(runtime.findTriggeredInstance(any())).thenReturn(null);
        when(runtime.online(any())).thenReturn(true);
        when(runtime.activeInstances(any())).thenReturn(List.of());

        var settled = service.reconcile(9L, command(2L, null));

        assertEquals("SUBMITTED", settled.getStatus());
        assertFalse(settled.getConfig().getScheduleEnabled());
        // 启动序号不回退：下次启动用新的序号，断点链起点不变。
        assertEquals(4, stored.get().getStreamRunNo());
        assertEquals(2, stored.get().getStreamBaseRunNo());
        verify(runtime, never()).trigger(any(), any(), any(), any());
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

    @Test
    void runThatNeverReachedDsIsSettledOnlyAfterTheGracePeriodAndKeepsThePreviousInstance() {
        var row = published(cronConfig());
        row.setDsInstanceId(11);
        // 行上的更新时间停在很久以前的最后一次保存；等待期必须从这次操作算起。
        row.setUpdateTime(LocalDateTime.now().minusDays(1));
        var stored = store(row);
        when(planCompiler.compile(eq(9L), any())).thenReturn(batchPlan(true));
        when(runtime.online(any())).thenReturn(true);
        when(runtime.trigger(any(), any(), any())).thenThrow(new IllegalStateException("read timed out"));
        when(runtime.findTriggeredInstance(any())).thenReturn(null);
        when(runtime.findSchedule(any())).thenReturn(new FullSyncDsRuntime.Schedule(null, false));

        assertThrows(RuntimeException.class, () -> service.run(9L, command(2L, null)));
        assertEquals("UNKNOWN", stored.get().getStatus());
        // 请求可能还在路上：刚失败时查不到实例，不能就此认定没有生效。
        assertThrows(RuntimeException.class, () -> service.reconcile(9L, command(stored.get().getRevision(), null)));
        assertEquals("UNKNOWN", stored.get().getStatus());

        stored.get().setUpdateTime(LocalDateTime.now().minusMinutes(3));
        var settled = service.reconcile(9L, command(stored.get().getRevision(), null));

        assertEquals("SUBMITTED", settled.getStatus());
        assertEquals(1, settled.getConfig().getTaskStatus());
        assertEquals(11, settled.getDsInstanceId());
        verify(runtime, times(1)).trigger(any(), any(), any());
    }

    @Test
    void publishThatNeverCreatedAWorkflowReturnsToAnEditableDraftAfterTheGracePeriod() {
        var stored = store(draft());
        when(planCompiler.compile(eq(9L), any())).thenReturn(batchPlan(false));
        when(runtime.createWorkflow(any(), any(), any(), any())).thenThrow(new IllegalStateException("read timed out"));
        when(runtime.findCreatedWorkflow(any(), any())).thenReturn(null);
        var publish = new FullSyncWizardSubmitReqVO();
        publish.setExpectedRevision(2L);

        assertThrows(RuntimeException.class, () -> service.submit(9L, publish));
        assertEquals("UNKNOWN", stored.get().getStatus());
        assertThrows(RuntimeException.class, () -> service.reconcile(9L, command(stored.get().getRevision(), null)));
        assertEquals("UNKNOWN", stored.get().getStatus());

        stored.get().setUpdateTime(LocalDateTime.now().minusMinutes(3));
        var draft = service.reconcile(9L, command(stored.get().getRevision(), null));

        assertEquals("DRAFT", draft.getStatus());
        assertNull(draft.getDsWorkflowCode());
        service.delete(9L, draft.getRevision());
        verify(mapper).deleteById(9L);
        verify(runtime, never()).release(any(), anyBoolean());
    }

    @Test
    void publishThatLeftTheWorkflowOfflineReturnsToADraftThatKeepsTheWorkflow() {
        var stored = store(draft());
        when(planCompiler.compile(eq(9L), any())).thenReturn(batchPlan(false));
        when(runtime.createWorkflow(any(), any(), any(), any())).thenReturn(333L);
        doThrow(new IllegalStateException("read timed out")).when(runtime).release(any(), eq(true));
        when(runtime.findSchedule(any())).thenReturn(new FullSyncDsRuntime.Schedule(null, false));
        var publish = new FullSyncWizardSubmitReqVO();
        publish.setExpectedRevision(2L);

        assertThrows(RuntimeException.class, () -> service.submit(9L, publish));
        assertEquals("UNKNOWN", stored.get().getStatus());
        stored.get().setUpdateTime(LocalDateTime.now().minusMinutes(3));
        var draft = service.reconcile(9L, command(stored.get().getRevision(), null));

        assertEquals("DRAFT", draft.getStatus());
        assertEquals(333L, draft.getDsWorkflowCode());
        verify(runtime, times(1)).release(any(), anyBoolean());
    }

    @Test
    void turningTheScheduleOnWithoutEffectIsRecordedAsTheStateDsReports() {
        var stored = store(published(cronConfig()));
        when(planCompiler.compile(eq(9L), any())).thenReturn(batchPlan(true));
        when(runtime.online(any())).thenReturn(true);
        when(runtime.findSchedule(any())).thenReturn(new FullSyncDsRuntime.Schedule(null, false));
        when(runtime.createSchedule(any(), any(), any())).thenThrow(new IllegalStateException("read timed out"));

        assertThrows(RuntimeException.class, () -> service.schedule(9L, command(2L, true)));
        assertEquals("UNKNOWN", stored.get().getStatus());
        stored.get().setUpdateTime(LocalDateTime.now().minusMinutes(3));
        var settled = service.reconcile(9L, command(stored.get().getRevision(), null));

        assertEquals("SUBMITTED", settled.getStatus());
        assertEquals(1, settled.getConfig().getTaskStatus());
        assertFalse(settled.getConfig().getScheduleEnabled());
    }

    @Test
    void turningTheScheduleOffWithoutEffectKeepsTheScheduleRecordedAsRunning() {
        var config = cronConfig();
        config.setScheduleEnabled(true);
        var row = published(config);
        row.setDsScheduleId(8);
        var stored = store(row);
        when(runtime.online(any())).thenReturn(true);
        when(runtime.findSchedule(any())).thenReturn(new FullSyncDsRuntime.Schedule(8, true));
        doThrow(new IllegalStateException("read timed out")).when(runtime).setSchedule(any(), eq(8), eq(false));

        assertThrows(RuntimeException.class, () -> service.schedule(9L, command(2L, false)));
        assertEquals("UNKNOWN", stored.get().getStatus());
        stored.get().setUpdateTime(LocalDateTime.now().minusMinutes(3));
        var settled = service.reconcile(9L, command(stored.get().getRevision(), null));

        assertEquals("SUBMITTED", settled.getStatus());
        assertTrue(settled.getConfig().getScheduleEnabled());
        assertEquals(8, settled.getDsScheduleId());
    }

    @Test
    void takingTheWorkflowOfflineWithoutEffectKeepsTheTaskPublished() {
        var stored = store(published(config()));
        when(runtime.online(any())).thenReturn(true);
        when(runtime.findSchedule(any())).thenReturn(new FullSyncDsRuntime.Schedule(null, false));
        doThrow(new IllegalStateException("read timed out")).when(runtime).release(any(), eq(false));

        assertThrows(RuntimeException.class, () -> service.offline(9L, command(2L, null)));
        assertEquals("UNKNOWN", stored.get().getStatus());
        stored.get().setUpdateTime(LocalDateTime.now().minusMinutes(3));
        var settled = service.reconcile(9L, command(stored.get().getRevision(), null));

        assertEquals("SUBMITTED", settled.getStatus());
        assertEquals(1, settled.getConfig().getTaskStatus());
    }

    @Test
    void requestRejectedByDsRestoresTheTaskAtOnceAndReportsTheDsErrorCode() {
        var row = published(cronConfig());
        row.setDsInstanceId(11);
        var stored = store(row);
        when(planCompiler.compile(eq(9L), any())).thenReturn(batchPlan(true));
        when(runtime.online(any())).thenReturn(true);
        when(runtime.findSchedule(any())).thenReturn(new FullSyncDsRuntime.Schedule(null, false));
        when(runtime.trigger(any(), any(), any()))
                .thenThrow(new DolphinSchedulerException("business failed", 50004, null)).thenReturn(456);
        when(runtime.findTriggeredInstance(any())).thenReturn(null);

        var failure = assertThrows(ServiceException.class, () -> service.run(9L, command(2L, null)));

        assertTrue(failure.getMessage().contains("50004"));
        assertEquals("SUBMITTED", stored.get().getStatus());
        assertEquals(11, stored.get().getDsInstanceId());
        // 任务没有停在待核对，可以立即再次执行。
        assertEquals(456, service.run(9L, command(stored.get().getRevision(), null)).getDsInstanceId());
    }

    @Test
    void rejectedRequestStaysUnknownWhileTheStateInDsCannotBeRead() {
        var stored = store(published(cronConfig()));
        when(planCompiler.compile(eq(9L), any())).thenReturn(batchPlan(true));
        when(runtime.online(any())).thenReturn(true).thenThrow(new IllegalStateException("DS unreachable"));
        when(runtime.trigger(any(), any(), any()))
                .thenThrow(new DolphinSchedulerException("business failed", 50004, null));

        assertThrows(RuntimeException.class, () -> service.run(9L, command(2L, null)));

        assertEquals("UNKNOWN", stored.get().getStatus());
    }

    @Test
    void scheduleAndOfflineLeaveTheTaskUntouchedWhenDsCannotBeReadBeforeAnythingIsWritten() {
        var scheduled = cronConfig();
        scheduled.setScheduleEnabled(true);
        when(mapper.selectById(9L)).thenReturn(published(scheduled), published(cronConfig()));
        when(runtime.findSchedule(any())).thenThrow(new IllegalStateException("DS unreachable"));

        assertThrows(ServiceException.class, () -> service.schedule(9L, command(2L, false)));
        assertThrows(ServiceException.class, () -> service.offline(9L, command(2L, null)));

        verifyNoInteractions(transactionTemplate);
        verify(mapper, never()).updateById(any(FullSyncWizardDO.class));
        verify(runtime, never()).release(any(), anyBoolean());
        verify(runtime, never()).setSchedule(any(), anyInt(), anyBoolean());
    }

    @Test
    void responseMarksUnknownAndLongStuckSubmittingTasksAsReconcilable() {
        var row = published(config());
        when(mapper.selectById(9L)).thenReturn(row);

        assertFalse(service.get(9L).getReconcilable());
        row.setStatus("UNKNOWN");
        assertTrue(service.get(9L).getReconcilable());
        row.setStatus("SUBMITTING");
        row.setUpdateTime(LocalDateTime.now().minusMinutes(9));
        assertFalse(service.get(9L).getReconcilable());
        row.setUpdateTime(LocalDateTime.now().minusMinutes(11));
        assertTrue(service.get(9L).getReconcilable());
    }

    @Test
    void taskLeftInSubmittingByAnInterruptedRequestIsReconciledOnceThatRequestMustHaveEnded() {
        var row = published(cronConfig());
        // 行上的更新时间停在很久以前的最后一次保存；「提交中」多久必须从这次操作算起。
        row.setUpdateTime(LocalDateTime.now().minusDays(1));
        var stored = store(row);
        when(planCompiler.compile(eq(9L), any())).thenReturn(batchPlan(true));
        when(runtime.online(any())).thenReturn(true);
        when(runtime.findSchedule(any())).thenReturn(new FullSyncDsRuntime.Schedule(null, false));
        when(runtime.findTriggeredInstance(any())).thenReturn(456);
        // 处理请求的进程在调用 DS 时被终止，任务停在「提交中」。
        var reconcilableWhileRunning = new AtomicReference<Boolean>();
        var reconcileWhileRunning = new AtomicReference<RuntimeException>();
        when(runtime.trigger(any(), any(), any())).thenAnswer(call -> {
            reconcilableWhileRunning.set(service.get(9L).getReconcilable());
            try {
                service.reconcile(9L, command(stored.get().getRevision(), null));
            } catch (RuntimeException refused) {
                reconcileWhileRunning.set(refused);
            }
            throw new ProcessKilled();
        });
        assertThrows(ProcessKilled.class, () -> service.run(9L, command(2L, null)));
        assertEquals("SUBMITTING", stored.get().getStatus());
        // 请求还在处理时，不能被别人当作中断的请求核对掉。
        assertEquals(Boolean.FALSE, reconcilableWhileRunning.get());
        assertNotNull(reconcileWhileRunning.get());

        stored.get().setUpdateTime(LocalDateTime.now().minusMinutes(11));
        var settled = service.reconcile(9L, command(stored.get().getRevision(), null));

        assertEquals("SUBMITTED", settled.getStatus());
        assertEquals(456, settled.getDsInstanceId());
        assertFalse(settled.getReconcilable());
        verify(runtime, times(1)).trigger(any(), any(), any());
    }

    @Test
    void manualTaskRunsAgainOnlyAfterAnUnsuccessfulRunAndWithExplicitConfirmation() {
        var row = published(config());
        row.setDsInstanceId(11);
        var stored = store(row);
        when(planCompiler.compile(eq(9L), any())).thenReturn(batchPlan(false));
        when(runtime.online(any())).thenReturn(true);
        when(runtime.lastRun(any(), eq(11))).thenReturn(FullSyncDsRuntime.LastRun.SUCCEEDED,
                FullSyncDsRuntime.LastRun.ACTIVE, FullSyncDsRuntime.LastRun.UNSUCCESSFUL,
                FullSyncDsRuntime.LastRun.UNSUCCESSFUL);
        when(runtime.trigger(any(), any(), any())).thenReturn(12);
        var confirmed = command(2L, null);
        confirmed.setRerun(true);

        // 已经成功或还没结束时，确认了也不能再执行；失败后没有确认同样不执行。
        assertThrows(ServiceException.class, () -> service.run(9L, confirmed));
        assertThrows(ServiceException.class, () -> service.run(9L, confirmed));
        assertThrows(ServiceException.class, () -> service.run(9L, command(2L, null)));
        verify(runtime, never()).trigger(any(), any(), any());
        assertEquals(2L, stored.get().getRevision());

        var rerun = service.run(9L, confirmed);

        assertEquals("SUBMITTED", rerun.getStatus());
        assertEquals(12, rerun.getDsInstanceId());
    }

    @Test
    void manualTaskWhoseLastInstanceIsGoneCanBeConfirmedButAnUnreadableOneIsNotRunBlindly() {
        var row = published(config());
        row.setDsInstanceId(11);
        var stored = store(row);
        when(planCompiler.compile(eq(9L), any())).thenReturn(batchPlan(false));
        when(runtime.online(any())).thenReturn(true);
        when(runtime.lastRun(any(), eq(11))).thenThrow(new IllegalStateException("DS unreachable"))
                .thenReturn(FullSyncDsRuntime.LastRun.MISSING);
        when(runtime.trigger(any(), any(), any())).thenReturn(12);
        var confirmed = command(2L, null);
        confirmed.setRerun(true);

        assertThrows(ServiceException.class, () -> service.run(9L, confirmed));
        verify(runtime, never()).trigger(any(), any(), any());
        assertEquals("SUBMITTED", stored.get().getStatus());

        assertEquals(12, service.run(9L, confirmed).getDsInstanceId());
    }

    @Test
    void changedRunConfigurationPointsToRepublishingInsteadOfCreatingANewTask() {
        when(mapper.selectById(9L)).thenReturn(published(cronConfig()), published(realtimeConfig()));
        when(planCompiler.compile(eq(9L), any())).thenReturn(
                new FullSyncPlanCompiler.Plan(100L, "default", "datahub", -1L, List.of(), "changed", true),
                new FullSyncPlanCompiler.Plan(100L, "default", "datahub", -1L, List.of(), "changed", true, true, null));

        var batch = assertThrows(ServiceException.class, () -> service.run(9L, command(2L, null)));
        var stream = assertThrows(ServiceException.class, () -> service.stream(9L, command(2L, true)));

        for (var failure : List.of(batch, stream)) {
            assertTrue(failure.getMessage().contains("取消发布"), failure.getMessage());
            assertFalse(failure.getMessage().contains("新建"), failure.getMessage());
        }
        assertTrue(stream.getMessage().contains("重新同步"), stream.getMessage());
    }

    @Test
    void cronIsCheckedByTheRulesOfTheSchedulerThatRunsIt() {
        var row = draft();
        when(mapper.lock(9L)).thenReturn(row);
        when(mapper.selectById(9L)).thenReturn(row);
        var request = new FullSyncWizardSaveReqVO();
        request.setStep(4);
        request.setExpectedRevision(2L);

        // DolphinScheduler 按 Quartz 执行：可以带年份，日和星期必须有一个写成 ?。
        for (String accepted : List.of("0 0 3 * * ?", "0 0 3 ? * MON-FRI", "0 0 3 * * ? 2030")) {
            var config = cronConfig();
            config.setCron(accepted);
            request.setConfig(config);
            assertDoesNotThrow(() -> service.saveStep(9L, request), accepted);
        }
        for (String refused : List.of("0 0 3 * * *", "@daily", "0 3 * * ?", "0 0 3 * * ? 2030 1")) {
            var config = cronConfig();
            config.setCron(refused);
            request.setConfig(config);
            assertThrows(ServiceException.class, () -> service.saveStep(9L, request), refused);
        }
    }

    @Test
    void unknownOutcomeKeepsOurOwnExplanationButNeverTextReturnedByAnExternalSystem() {
        var stored = store(published(cronConfig()));
        when(planCompiler.compile(eq(9L), any())).thenReturn(batchPlan(true));
        when(runtime.online(any())).thenReturn(true);
        when(runtime.findSchedule(any())).thenReturn(new FullSyncDsRuntime.Schedule(null, false));
        when(runtime.createSchedule(any(), any(), any()))
                .thenThrow(new FullSyncDsRuntime.Unconfirmed("DS 未返回调度编号"))
                .thenThrow(new IllegalStateException("jdbc:mysql://10.0.0.8/app?password=hunter2"));

        var explained = assertThrows(ServiceException.class, () -> service.schedule(9L, command(2L, true)));
        assertTrue(explained.getMessage().contains("DS 未返回调度编号"), explained.getMessage());
        assertTrue(stored.get().getLastError().contains("DS 未返回调度编号"), stored.get().getLastError());

        stored.set(published(cronConfig()));
        var foreign = assertThrows(ServiceException.class, () -> service.schedule(9L, command(2L, true)));
        assertEquals("UNKNOWN", stored.get().getStatus());
        assertFalse(foreign.getMessage().contains("hunter2"));
        assertFalse(stored.get().getLastError().contains("hunter2"));
        assertTrue(stored.get().getLastError().contains("IllegalStateException"), stored.get().getLastError());
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void failedControlOperationLeavesATraceInTheServerLogWithoutExternalText(CapturedOutput output) {
        store(published(cronConfig()));
        when(planCompiler.compile(eq(9L), any())).thenReturn(batchPlan(true));
        when(runtime.online(any())).thenReturn(true);
        when(runtime.findSchedule(any())).thenReturn(new FullSyncDsRuntime.Schedule(null, false));
        when(runtime.createSchedule(any(), any(), any())).thenThrow(new IllegalStateException(
                "POST failed password=hunter2", new java.net.SocketTimeoutException("Read timed out")));

        assertThrows(ServiceException.class, () -> service.schedule(9L, command(2L, true)));

        String log = output.getAll();
        assertTrue(log.contains("wizard=9"), log);
        assertTrue(log.contains("SCHEDULE_ON"), log);
        // 能看出是超时还是被拒绝，但不带外部系统返回的原文。
        assertTrue(log.contains("SocketTimeoutException"), log);
        assertFalse(log.contains("hunter2"), log);
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void validationThatCannotReadMetadataIsLoggedWithTheTaskAndTheKindOfFailure(CapturedOutput output) {
        var row = draft();
        var config = config();
        config.setExecutionMethod("MANUAL");
        row.setConfigJson(JsonUtils.toJsonString(config));
        when(mapper.selectById(9L)).thenReturn(row);
        when(planCompiler.compile(eq(9L), any())).thenThrow(new IllegalStateException(
                "connect failed password=hunter2", new java.net.ConnectException("Connection refused")));

        var result = service.validate(9L);

        assertFalse(result.getValid());
        String log = output.getAll();
        assertTrue(log.contains("wizard=9"), log);
        assertTrue(log.contains("ConnectException"), log);
        assertFalse(log.contains("hunter2"), log);
    }

    /** 模拟后端进程在请求处理中途被终止：不是业务代码会捕获的异常。 */
    private static final class ProcessKilled extends Error {
    }

    private static FullSyncWizardConfigVO cronConfig() {
        var config = config();
        config.setTaskType(3);
        config.setExecutionMethod("CRON");
        config.setCron("0 0 3 * * ?");
        return config;
    }

    /** 与 published 夹具冻结的计划一致的批任务计划。 */
    private static FullSyncPlanCompiler.Plan batchPlan(boolean repeatable) {
        return new FullSyncPlanCompiler.Plan(100L, "default", "datahub", -1L, List.of(), "verified", repeatable);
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

    private static FullSyncWizardConfigVO realtimeConfig() {
        var config = config();
        config.setTaskType(1);
        config.setExecutionMethod("REALTIME");
        return config;
    }

    /** 已发布并上线的任务，冻结的运行计划与 realtimePlan、批计划夹具一致。 */
    private static FullSyncWizardDO published(FullSyncWizardConfigVO config) {
        config.setNativePlanFingerprint("verified");
        config.setNativePlanRepeatable(true);
        config.setTaskStatus(1);
        var row = draft();
        row.setStatus(FullSyncWizardService.STATUS_SUBMITTED);
        row.setConfigJson(JsonUtils.toJsonString(config));
        row.setDsProjectCode(100L);
        row.setDsWorkerGroup("default");
        row.setDsTenantCode("datahub");
        row.setDsWorkflowCode(333L);
        return row;
    }

    private static FullSyncPlanCompiler.Plan realtimePlan() {
        return new FullSyncPlanCompiler.Plan(100L, "default", "datahub", -1L, List.of(), "verified", true, true, null);
    }

    private static FullSyncWizardCommandReqVO command(Long expectedRevision, Boolean enabled) {
        var command = new FullSyncWizardCommandReqVO();
        command.setExpectedRevision(expectedRevision);
        command.setEnabled(enabled);
        return command;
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

