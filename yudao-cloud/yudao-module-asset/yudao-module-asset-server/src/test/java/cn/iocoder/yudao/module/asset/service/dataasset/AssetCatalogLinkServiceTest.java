package cn.iocoder.yudao.module.asset.service.dataasset;
import cn.iocoder.yudao.framework.common.pojo.CommonResult;
import cn.iocoder.yudao.framework.test.core.ut.BaseMockitoUnitTest;
import cn.iocoder.yudao.framework.tenant.core.context.TenantContextHolder;
import cn.iocoder.yudao.module.asset.dal.dataobject.dataasset.AssetCatalogLinkOperationDO;
import cn.iocoder.yudao.module.asset.dal.dataobject.dataasset.DataAssetDO;
import cn.iocoder.yudao.module.asset.dal.mysql.dataasset.AssetCatalogLinkOperationMapper;
import cn.iocoder.yudao.module.asset.dal.mysql.dataasset.DataAssetMapper;
import cn.iocoder.yudao.module.asset.service.market.MarketAuditRecorder;
import cn.iocoder.yudao.module.governance.api.metadata.MetadataCatalogLinkApi;
import cn.iocoder.yudao.module.governance.api.metadata.dto.MetadataCatalogLinkResultDTO;
import org.junit.jupiter.api.*;
import org.mockito.*;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
class AssetCatalogLinkServiceTest extends BaseMockitoUnitTest {
    @Mock AssetCatalogLinkOperationMapper operations;
    @Mock DataAssetMapper assets;
    @Mock MetadataCatalogLinkApi catalogLinkApi;
    @Mock PlatformTransactionManager transactionManager;
    @Mock MarketAuditRecorder audit;
    @Mock Executor deliveryExecutor;
    @InjectMocks AssetCatalogLinkService service;
    @BeforeEach void prepare() {
        TenantContextHolder.clear();
        lenient().when(transactionManager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
    }
    @AfterEach void clear() {
        TenantContextHolder.clear();
        TransactionSynchronizationManager.clear();
    }
    private AssetCatalogLinkOperationDO claim(int attempts) {
        var row = new AssetCatalogLinkOperationDO();
        row.setId(10L); row.setAssetId(7L); row.setTableId(8L); row.setSourceKey("asset:7");
        row.setOperationId("op-7"); row.setSourceRevision(3L); row.setLinked(true); row.setRequestHash("hash"); row.setAttempts(attempts);
        when(operations.claim(eq(10L),anyString())).thenReturn(row);
        return row;
    }
    @Test void unknownQueryNeverBlindlyRedelivers() {
        claim(1);
        when(catalogLinkApi.queryCatalogLinkOperation("op-7")).thenThrow(new IllegalStateException("unavailable"));
        service.deliver(10L);
        verify(catalogLinkApi, never()).applyCatalogLink(any());
        verify(operations).complete(eq(10L),anyString(),eq("UNKNOWN"),eq("UNKNOWN"),anyString());
    }
    @Test void lostSuccessAcknowledgementIsRecoveredFromOriginalReceipt() {
        claim(2);
        when(catalogLinkApi.queryCatalogLinkOperation("op-7")).thenReturn(CommonResult.success(new MetadataCatalogLinkResultDTO("op-7","hash",3L,"APPLIED",null)));
        service.deliver(10L);
        verify(catalogLinkApi, never()).applyCatalogLink(any());
        verify(operations).complete(eq(10L),anyString(),eq("SUCCESS"),eq("APPLIED"),isNull());
    }
    @Test void onlyConfirmedMissingReceiptPermitsSameCommandRedelivery() {
        claim(1);
        when(catalogLinkApi.queryCatalogLinkOperation("op-7")).thenReturn(CommonResult.success(new MetadataCatalogLinkResultDTO("op-7",null,null,"NOT_FOUND",null)));
        when(catalogLinkApi.applyCatalogLink(any())).thenReturn(CommonResult.success(new MetadataCatalogLinkResultDTO("op-7","hash",3L,"REJECTED","CATALOG_CONFLICT")));
        service.deliver(10L);
        verify(catalogLinkApi).applyCatalogLink(argThat(c -> "op-7".equals(c.operationId()) && c.sourceRevision()==3L));
        verify(operations).complete(eq(10L),anyString(),eq("MANUAL"),eq("REJECTED"),contains("已被其他目录占用"));
    }
    @Test void mismatchedReceiptCannotBecomeSuccessAndRetryBudgetRequiresManualReview() {
        claim(6);
        when(catalogLinkApi.queryCatalogLinkOperation("op-7")).thenReturn(CommonResult.success(new MetadataCatalogLinkResultDTO("op-7","wrong",3L,"APPLIED",null)));
        service.deliver(10L);
        verify(operations).complete(eq(10L),anyString(),eq("MANUAL"),eq("UNKNOWN"),anyString());
    }

    @Test
    void firstDeliveryRunsAfterCommitAndConfirmsOriginalIntent() {
        TransactionSynchronization synchronization = enqueuePending();
        claim(1);
        when(catalogLinkApi.queryCatalogLinkOperation("op-7")).thenReturn(CommonResult.success(
                new MetadataCatalogLinkResultDTO("op-7", "hash", 3L, "APPLIED", null)));

        synchronization.afterCommit();
        var task = ArgumentCaptor.forClass(Runnable.class);
        verify(deliveryExecutor).execute(task.capture());
        verifyNoInteractions(catalogLinkApi);
        task.getValue().run();
        verify(catalogLinkApi).queryCatalogLinkOperation("op-7");
        verify(operations).complete(eq(10L), anyString(), eq("SUCCESS"), eq("APPLIED"), isNull());
    }

    @Test
    void rollbackDoesNotScheduleDelivery() {
        enqueuePending().afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK);
        verifyNoInteractions(deliveryExecutor, catalogLinkApi);
        verify(operations, never()).claim(anyLong(), anyString());
    }

    @Test
    void fullQueueLeavesPendingIntentForReconciliation() {
        TransactionSynchronization synchronization = enqueuePending();
        doThrow(new RejectedExecutionException()).when(deliveryExecutor).execute(any());

        assertThatCode(synchronization::afterCommit).doesNotThrowAnyException();
        verify(deliveryExecutor).execute(any());
        verifyNoInteractions(catalogLinkApi);
        verify(operations, never()).claim(anyLong(), anyString());
        verify(operations, never()).complete(anyLong(), anyString(), anyString(), anyString(), any());
    }

    private TransactionSynchronization enqueuePending() {
        TransactionSynchronizationManager.setActualTransactionActive(true);
        TransactionSynchronizationManager.initSynchronization();
        when(operations.nextRevision("asset:7", 8L)).thenReturn(1L);
        when(operations.insert(any(AssetCatalogLinkOperationDO.class))).thenAnswer(invocation -> {
            AssetCatalogLinkOperationDO row = invocation.getArgument(0);
            assertThat(row.getStatus()).isEqualTo("PENDING");
            assertThat(row.getOutcome()).isEqualTo("UNCONFIRMED");
            assertThat(row.getAttempts()).isZero();
            row.setId(10L);
            return 1;
        });
        service.enqueue(DataAssetDO.builder().id(7L).catalogItemUrn("asset:7").build(), 8L, true);
        verifyNoInteractions(deliveryExecutor, catalogLinkApi);
        assertThat(TransactionSynchronizationManager.getSynchronizations()).hasSize(1);
        return TransactionSynchronizationManager.getSynchronizations().getFirst();
    }
}
