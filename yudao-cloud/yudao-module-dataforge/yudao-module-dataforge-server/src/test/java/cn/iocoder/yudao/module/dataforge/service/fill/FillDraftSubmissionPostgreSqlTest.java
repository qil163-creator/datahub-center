package cn.iocoder.yudao.module.dataforge.service.fill;

import cn.iocoder.yudao.framework.common.exception.ServiceException;
import cn.iocoder.yudao.framework.mybatis.core.handler.DefaultDBFieldHandler;
import cn.iocoder.yudao.framework.security.core.LoginUser;
import cn.iocoder.yudao.framework.security.core.util.SecurityFrameworkUtils;
import cn.iocoder.yudao.module.dataforge.controller.admin.fill.vo.FillOperationApplyReqVO;
import cn.iocoder.yudao.module.dataforge.controller.admin.fill.vo.FillSubmitReqVO;
import cn.iocoder.yudao.module.dataforge.dal.dataobject.fill.FillTableVersionDO;
import cn.iocoder.yudao.module.dataforge.dal.mysql.fill.FillAssigneeMapper;
import cn.iocoder.yudao.module.dataforge.dal.mysql.fill.FillDraftRowMapper;
import cn.iocoder.yudao.module.dataforge.dal.mysql.fill.FillEventOutboxMapper;
import cn.iocoder.yudao.module.dataforge.dal.mysql.fill.FillOperationMapper;
import cn.iocoder.yudao.module.dataforge.dal.mysql.fill.FillSubmissionMapper;
import cn.iocoder.yudao.module.dataforge.dal.mysql.fill.FillTaskMapper;
import cn.iocoder.yudao.module.dataforge.dal.mysql.fill.FillValidationIssueMapper;
import cn.iocoder.yudao.module.dataforge.dal.mysql.fill.FillWorkItemMapper;
import cn.iocoder.yudao.module.dataforge.enums.fill.FillEventTypeEnum;
import cn.iocoder.yudao.module.dataforge.support.DataforgePostgreSqlContainer;
import cn.iocoder.yudao.module.dataforge.support.SingleTenantPostgreSqlFixture;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.baomidou.mybatisplus.core.toolkit.GlobalConfigUtils;
import com.baomidou.mybatisplus.extension.incrementer.PostgreKeyGenerator;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.LocalCacheScope;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.LocalDateTime;
import java.util.List;

import static cn.iocoder.yudao.module.dataforge.enums.ErrorCodeConstants.FILL_SUBMISSION_NOT_SUBMITTER;
import static cn.iocoder.yudao.module.dataforge.enums.ErrorCodeConstants.FILL_WORK_ITEM_STATUS_INVALID;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@Testcontainers
class FillDraftSubmissionPostgreSqlTest {

    @Container
    private static final DataforgePostgreSqlContainer POSTGRES = new DataforgePostgreSqlContainer();

    private final FillHierarchyService hierarchy = mock(FillHierarchyService.class);
    private final FillWorkItemService workService = mock(FillWorkItemService.class);
    private final FillTableVersionService versions = mock(FillTableVersionService.class);
    private final FillCollabService collab = mock(FillCollabService.class);
    private JdbcTemplate jdbc;
    private FillSubmissionService submit;
    private FillDraftService drafts;
    private FillEventOutboxMapper outbox;

    @BeforeEach
    void setUp() throws Exception {
        var source = new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        jdbc = new JdbcTemplate(source);
        try (var connection = source.getConnection()) {
            // 每项测试重新构建隔离容器中的表、序列和索引。
            jdbc.execute("DROP SCHEMA public CASCADE");
            jdbc.execute("CREATE SCHEMA public");
            SingleTenantPostgreSqlFixture.createBaselineTables(connection, "public",
                    "dh_dataforge_fill_work_item", "dh_dataforge_fill_draft_row", "dh_dataforge_fill_operation",
                    "dh_dataforge_fill_submission", "dh_dataforge_fill_validation_issue", "dh_dataforge_fill_event_outbox");
        }
        var config = new MybatisConfiguration();
        config.setMapUnderscoreToCamelCase(true);
        config.setLocalCacheScope(LocalCacheScope.STATEMENT);
        config.setEnvironment(new Environment("fill-draft", new SpringManagedTransactionFactory(), source));
        var global = GlobalConfigUtils.getGlobalConfig(config);
        global.setMetaObjectHandler(new DefaultDBFieldHandler());
        global.getDbConfig().setIdType(IdType.INPUT).setLogicDeleteValue("1").setLogicNotDeleteValue("0")
                .setKeyGenerators(List.of(new PostgreKeyGenerator()));
        List.of(FillWorkItemMapper.class, FillDraftRowMapper.class, FillOperationMapper.class,
                FillSubmissionMapper.class, FillValidationIssueMapper.class, FillEventOutboxMapper.class).forEach(config::addMapper);
        var sessions = new SqlSessionTemplate(new MybatisSqlSessionFactoryBuilder().build(config));
        var workItems = sessions.getMapper(FillWorkItemMapper.class);
        var rows = sessions.getMapper(FillDraftRowMapper.class);
        var draftImpl = new FillDraftServiceImpl();
        var submitImpl = new FillSubmissionServiceImpl();
        for (var service : List.of(draftImpl, submitImpl)) {
            ReflectionTestUtils.setField(service, "workItemMapper", workItems);
            ReflectionTestUtils.setField(service, "draftRowMapper", rows);
            ReflectionTestUtils.setField(service, "tableVersionService", versions);
            ReflectionTestUtils.setField(service, "workItemService", workService);
            ReflectionTestUtils.setField(service, "collabService", collab);
        }
        var transactions = new TransactionInterceptor(new DataSourceTransactionManager(source),
                new AnnotationTransactionAttributeSource());
        ReflectionTestUtils.setField(draftImpl, "operationMapper", sessions.getMapper(FillOperationMapper.class));
        var draftProxy = new ProxyFactory(draftImpl);
        draftProxy.addAdvice(transactions);
        drafts = (FillDraftService) draftProxy.getProxy();
        ReflectionTestUtils.setField(submitImpl, "draftService", drafts);
        ReflectionTestUtils.setField(submitImpl, "submissionMapper", sessions.getMapper(FillSubmissionMapper.class));
        outbox = sessions.getMapper(FillEventOutboxMapper.class);
        ReflectionTestUtils.setField(submitImpl, "outboxMapper", outbox);
        ReflectionTestUtils.setField(submitImpl, "validationIssueMapper", sessions.getMapper(FillValidationIssueMapper.class));
        ReflectionTestUtils.setField(submitImpl, "taskMapper", mock(FillTaskMapper.class));
        ReflectionTestUtils.setField(submitImpl, "assigneeMapper", mock(FillAssigneeMapper.class));
        ReflectionTestUtils.setField(submitImpl, "notifyService", mock(FillNotifyService.class));
        ReflectionTestUtils.setField(submitImpl, "hierarchyService", hierarchy);
        ReflectionTestUtils.setField(submitImpl, "controlService", mock(FillControlService.class));
        ReflectionTestUtils.setField(submitImpl, "correctionService", mock(FillCorrectionService.class));
        var submitProxy = new ProxyFactory(submitImpl);
        submitProxy.addAdvice(transactions);
        submit = (FillSubmissionService) submitProxy.getProxy();

        when(workService.getWorkItemValidated(41L)).thenAnswer(call -> workItems.selectById(41L));
        when(versions.getTableVersion(5L)).thenReturn(FillTableVersionDO.builder()
                .fieldSchema("[{\"fieldCode\":\"name\",\"required\":true}]").build());
        jdbc.update("INSERT INTO dh_dataforge_fill_work_item(id,task_id,plan_id,table_version_id,reporting_org_id,"
                + " org_name,status,parent_work_item_id,draft_row_count) VALUES (41,42,11,5,17,'测试',1,40,1)");
        jdbc.update("INSERT INTO dh_dataforge_fill_draft_row(work_item_id,row_id,row_order,data)"
                + " VALUES (41,'row-test',1,'{}')");
        SecurityFrameworkUtils.setLoginUser(new LoginUser().setId(77L), new MockHttpServletRequest());
    }

    @AfterEach
    void clearUser() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void failedValidationReturnsVersionForCorrectionAndDuplicateSaveAcknowledgesIt() {
        var request = new FillSubmitReqVO();
        request.setExpectedVersion(0L);
        var result = submit.submit(41L, request);
        assertFalse(result.getSuccess());
        assertEquals("REQUIRED", result.getIssues().getFirst().getRuleCode());
        assertEquals(1L, result.getServerVersion());

        var edit = new FillOperationApplyReqVO.OperationItem();
        edit.setClientOpId("edit-name");
        edit.setRowId("row-test");
        edit.setOpType("SET_CELL");
        edit.setFieldCode("name");
        edit.setValue("甲");
        var change = new FillOperationApplyReqVO();
        change.setExpectedVersion(result.getServerVersion());
        change.setOperations(List.of(edit));
        assertEquals(2L, drafts.applyOperations(41L, change).getServerVersion());
        var replay = drafts.applyOperations(41L, change);
        assertEquals(2L, replay.getServerVersion());
        assertEquals(1, replay.getDuplicateCount());
    }

    @Test
    void failedEmptyReportRollsBackDeletesAndRetryCommitsAnEmptySnapshot() {
        var request = new FillSubmitReqVO();
        request.setExpectedVersion(0L);
        request.setSubmissionType(2);
        request.setClearDraftRows(true);
        request.setEmptyReason("本期无数据");
        doThrow(new IllegalStateException("模拟提交失败")).doNothing().when(hierarchy).notifyChildrenChanged(40L);
        assertThrows(IllegalStateException.class, () -> submit.submit(41L, request));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM dh_dataforge_fill_draft_row WHERE deleted=0", Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT server_version FROM dh_dataforge_fill_work_item WHERE id=41", Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM dh_dataforge_fill_operation", Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM dh_dataforge_fill_submission", Integer.class));

        var retry = submit.submit(41L, request);
        assertTrue(retry.getSuccess());
        assertEquals(2L, retry.getServerVersion());
        assertEquals(0, retry.getRowCount());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM dh_dataforge_fill_draft_row WHERE deleted=0", Integer.class));
        assertEquals("REMOVE_ROW", jdbc.queryForObject("SELECT op_type FROM dh_dataforge_fill_operation", String.class));
        assertEquals(0, jdbc.queryForObject("SELECT row_count FROM dh_dataforge_fill_submission", Integer.class));
    }

    @Test
    void onlyTheSubmitterCanRescheduleFailedApprovalStartForAWaitingSubmission() {
        jdbc.update("INSERT INTO dh_dataforge_fill_submission(id,work_item_id,task_id,attempt_no,table_version_id,"
                + "snapshot_hash,server_version_at_submit,submitter_user_id,submit_time,approval_status) VALUES "
                + "(501,41,42,1,5,'old',1,77,CURRENT_TIMESTAMP,3),(502,41,42,2,5,'new',2,77,CURRENT_TIMESTAMP,0)");
        jdbc.update("INSERT INTO dh_dataforge_fill_event_outbox(id,event_id,event_type,biz_type,biz_id,status,"
                + "next_retry_time,error_message) VALUES (601,'start-502',?,'SUBMISSION',502,3,?,'模拟连接超时')",
                FillEventTypeEnum.FILL_BPM_START_REQUESTED.getType(), LocalDateTime.now().plusDays(1));
        var history = submit.getSubmissionsByWorkItem(41L);
        assertEquals(2, history.size());
        var waiting = history.getFirst();
        assertEquals(502L, waiting.getId());
        assertEquals(3, waiting.getStartDeliveryStatus());
        assertNotNull(waiting.getStartNextRetryTime());
        assertTrue(waiting.getStartFailureReason().contains("核对已有流程实例"));
        assertNull(history.getLast().getStartDeliveryStatus());
        verify(workService).checkViewPermission(any(), eq(77L));

        SecurityFrameworkUtils.setLoginUser(new LoginUser().setId(78L), new MockHttpServletRequest());
        assertEquals(FILL_SUBMISSION_NOT_SUBMITTER.getCode(),
                assertThrows(ServiceException.class, () -> submit.retryApprovalStart(502L)).getCode());
        SecurityFrameworkUtils.setLoginUser(new LoginUser().setId(77L), new MockHttpServletRequest());
        assertEquals(FILL_WORK_ITEM_STATUS_INVALID.getCode(),
                assertThrows(ServiceException.class, () -> submit.retryApprovalStart(501L)).getCode());
        assertTrue(outbox.selectListToSend(LocalDateTime.now(), LocalDateTime.now().minusHours(1), 5).isEmpty());
        submit.retryApprovalStart(502L);
        var due = outbox.selectListToSend(LocalDateTime.now(), LocalDateTime.now().minusHours(1), 5);
        assertEquals(List.of(601L), due.stream().map(event -> event.getId()).toList());
        assertEquals(1, outbox.compareAndSetSending(601L, 3));
        assertEquals(FILL_WORK_ITEM_STATUS_INVALID.getCode(),
                assertThrows(ServiceException.class, () -> submit.retryApprovalStart(502L)).getCode());
    }

}
