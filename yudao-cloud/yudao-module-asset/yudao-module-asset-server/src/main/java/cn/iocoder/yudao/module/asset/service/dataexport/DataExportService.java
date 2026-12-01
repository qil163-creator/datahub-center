package cn.iocoder.yudao.module.asset.service.dataexport;

import cn.hutool.core.util.StrUtil;
import cn.iocoder.yudao.framework.common.exception.enums.GlobalErrorCodeConstants;
import cn.iocoder.yudao.framework.common.pojo.CommonResult;
import cn.iocoder.yudao.framework.common.pojo.PageParam;
import cn.iocoder.yudao.framework.common.pojo.PageResult;
import cn.iocoder.yudao.framework.common.util.http.HttpUtils;
import cn.iocoder.yudao.framework.security.core.util.SecurityFrameworkUtils;
import cn.iocoder.yudao.module.asset.controller.admin.dataexport.vo.DataExportRespVO;
import cn.iocoder.yudao.module.asset.controller.admin.dataexport.vo.DataExportSubmitReqVO;
import cn.iocoder.yudao.module.asset.controller.admin.dataquery.vo.DataQueryExecuteReqVO;
import cn.iocoder.yudao.module.asset.controller.admin.dataquery.vo.DataQueryResultRespVO;
import cn.iocoder.yudao.module.asset.dal.dataobject.dataexport.DataExportRequestDO;
import cn.iocoder.yudao.module.asset.dal.mysql.dataexport.DataExportRequestMapper;
import cn.iocoder.yudao.module.asset.service.dataquery.DataQueryService;
import cn.iocoder.yudao.module.bpm.api.event.BpmProcessInstanceStatusEvent;
import cn.iocoder.yudao.module.bpm.api.task.BpmProcessInstanceApi;
import cn.iocoder.yudao.module.bpm.api.task.dto.BpmProcessInstanceCreateReqDTO;
import cn.iocoder.yudao.module.bpm.api.task.dto.BpmProcessInstanceResultRespDTO;
import cn.iocoder.yudao.module.bpm.enums.ErrorCodeConstants;
import cn.iocoder.yudao.module.bpm.enums.task.BpmProcessInstanceStatusEnum;
import org.apache.fesod.sheet.FesodSheet;
import org.apache.fesod.sheet.converters.longconverter.LongStringConverter;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.Objects;

import static cn.iocoder.yudao.framework.common.exception.util.ServiceExceptionUtil.exception;
import static cn.iocoder.yudao.module.asset.enums.ErrorCodeConstants.DATA_EXPORT_EXPIRED;
import static cn.iocoder.yudao.module.asset.enums.ErrorCodeConstants.DATA_EXPORT_FORBIDDEN;
import static cn.iocoder.yudao.module.asset.enums.ErrorCodeConstants.DATA_EXPORT_NOT_EXISTS;
import static cn.iocoder.yudao.module.asset.enums.ErrorCodeConstants.DATA_EXPORT_PROCESS_FAILED;
import static cn.iocoder.yudao.module.asset.enums.ErrorCodeConstants.DATA_EXPORT_STATE_INVALID;

/**
 * 数据查询结果导出：申请 → BPM 审批 → 有效期内一次性下载。
 * <p>
 * 审批通过后可以一次下载；撤回申请先进入 CANCEL_PENDING，确认对应 BPM 流程终结后才进入 CANCELED。
 * 状态迁移校验原状态和流程绑定；审批回调以向 BPM 回查的终态为准。
 * 下载时重新执行查询，沿用数据查询的访问校验与批准列，并按 DATA_EXPORT 场景（导出豁免口径）动态脱敏；
 * 不保存导出文件和查询结果。数据范围：申请人只能查看、撤回、下载本人的申请。
 */
@Slf4j
@Service
public class DataExportService {

    /** BPM 流程定义 Key；流程需在 BPM 中按此 Key 建模，审批节点使用默认拒绝策略。 */
    public static final String PROCESS_KEY = "asset_data_export";
    /** 批准后可下载的时长。 */
    static final long DOWNLOAD_HOURS = 24;
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final Duration CANCEL_RETRY_DELAY = Duration.ofMinutes(5);
    private static final long RECONCILE_BUDGET_NANOS = Duration.ofSeconds(30).toNanos();
    private static final String CANCEL_REASON = "申请人撤回导出申请";
    private static final Set<Integer> REJECTED_START_CODES = Set.of(
            GlobalErrorCodeConstants.BAD_REQUEST.getCode(),
            ErrorCodeConstants.PROCESS_DEFINITION_NOT_EXISTS.getCode(),
            ErrorCodeConstants.PROCESS_DEFINITION_IS_SUSPENDED.getCode(),
            ErrorCodeConstants.PROCESS_INSTANCE_START_USER_CAN_START.getCode(),
            ErrorCodeConstants.PROCESS_INSTANCE_START_USER_SELECT_ASSIGNEES_NOT_CONFIG.getCode(),
            ErrorCodeConstants.PROCESS_INSTANCE_START_USER_SELECT_ASSIGNEES_NOT_EXISTS.getCode(),
            ErrorCodeConstants.PROCESS_INSTANCE_START_FORM_FIELD_REQUIRED.getCode());

    private Clock clock = Clock.systemDefaultZone();

    @Resource
    private DataExportRequestMapper exportMapper;
    @Resource
    private DataQueryService dataQueryService;
    @Resource
    private BpmProcessInstanceApi processInstanceApi;

    /**
     * 提交导出申请：先做访问校验（不读数据），落库后以申请人身份发起审批流程。
     */
    public Long submit(DataExportSubmitReqVO req) {
        Long userId = requireUser();
        String[] target = dataQueryService.checkExportable(query(req.getDatasourceId(), req.getSql(), req.getLimit()));
        DataExportRequestDO record = new DataExportRequestDO();
        record.setUserId(userId);
        record.setDatasourceId(req.getDatasourceId());
        record.setSchemaName(target[0]);
        record.setTableName(target[1]);
        record.setSqlText(req.getSql());
        record.setRowLimit(req.getLimit());
        record.setReason(req.getReason().trim());
        record.setStatus(DataExportRequestDO.STATUS_PENDING);
        record.setRevision(0);
        exportMapper.insert(record);
        // 只对可确认未发起的业务拒绝落终态；其余结果按业务键核对。
        CommonResult<String> result;
        try {
            Map<String, Object> variables = new LinkedHashMap<>();
            variables.put("exportId", record.getId());
            variables.put("datasourceId", record.getDatasourceId());
            variables.put("tableName", target[0] + "." + target[1]);
            variables.put("rowLimit", record.getRowLimit());
            variables.put("reason", record.getReason());
            BpmProcessInstanceCreateReqDTO create = new BpmProcessInstanceCreateReqDTO();
            create.setProcessDefinitionKey(PROCESS_KEY);
            create.setBusinessKey(String.valueOf(record.getId()));
            create.setVariables(variables);
            result = processInstanceApi.createProcessInstance(userId, create);
        } catch (RuntimeException uncertain) {
            log.warn("导出流程发起响应未知，按业务标识核实，exportId={} failure={}", record.getId(),
                    uncertain.getClass().getSimpleName());
            recoverBinding(record, true);
            return record.getId();
        }
        if (result != null && result.getCode() != null && REJECTED_START_CODES.contains(result.getCode())) {
            exportMapper.finishRejectedStart(record.getId());
            throw exception(DATA_EXPORT_PROCESS_FAILED, "请确认已在流程管理中发布 Key 为 " + PROCESS_KEY + " 的流程");
        }
        if (result != null && result.isSuccess() && StrUtil.isNotBlank(result.getData())) {
            exportMapper.bindProcess(record.getId(), result.getData());
        } else {
            recoverBinding(record, true);
        }
        return record.getId();
    }

    /**
     * 处理 BPM 状态事件：匹配本地绑定且回查确认流程终态后迁移。
     */
    public void handleBpmStatus(BpmProcessInstanceStatusEvent event) {
        if (event == null || !PROCESS_KEY.equals(event.getProcessDefinitionKey()) || StrUtil.isBlank(event.getId())
                || !StrUtil.isNumeric(event.getBusinessKey())) {
            return;
        }
        syncStatus(Long.valueOf(event.getBusinessKey()), event.getId(), event.getStatus());
    }

    public void syncStatus(Long id, String instanceId, Integer expectedStatus) {
        DataExportRequestDO record = exportMapper.selectById(id);
        if (record == null || !awaitingTerminal(record)) {
            return;
        }
        recoverBinding(record, false);
        if (Objects.equals(record.getProcessInstanceId(), instanceId)) {
            refreshPending(List.of(record), expectedStatus, false);
        }
    }

    /** 批量回查审批中或正在撤回的实例。读取仅核对终态，撤回命令由受理或后台领取发出。 */
    private boolean refreshPending(List<DataExportRequestDO> records, Integer expectedStatus, boolean allowStaleList) {
        Map<String, DataExportRequestDO> pending = new LinkedHashMap<>();
        for (DataExportRequestDO record : records) {
            if (awaitingTerminal(record)) {
                recoverBinding(record, allowStaleList);
                if (StrUtil.isNotBlank(record.getProcessInstanceId())) {
                    pending.put(record.getProcessInstanceId(), record);
                }
            }
        }
        if (pending.isEmpty()) {
            return false;
        }
        boolean hasResult = false;
        List<BpmProcessInstanceResultRespDTO> results;
        try {
            results = processInstanceApi.getCompletedResults(PROCESS_KEY, pending.keySet()).getCheckedData();
        } catch (RuntimeException unavailable) {
            if (!allowStaleList) {
                throw unavailable;
            }
            // 待审记录下次刷新重试，已完成记录仍可查看和下载。
            log.warn("BPM 终态暂不可用，保留列表中的已知状态，failure={}", unavailable.getClass().getSimpleName());
            return false;
        }
        if (results == null) {
            return false;
        }
        for (BpmProcessInstanceResultRespDTO result : results) {
            DataExportRequestDO record = pending.get(result.getId());
            if (record != null && (expectedStatus == null || expectedStatus.equals(result.getStatus()))) {
                hasResult |= applyTerminal(record, result);
            }
        }
        return hasResult;
    }

    private static boolean awaitingTerminal(DataExportRequestDO record) {
        return DataExportRequestDO.STATUS_PENDING.equals(record.getStatus())
                || DataExportRequestDO.STATUS_CANCEL_PENDING.equals(record.getStatus());
    }

    private boolean applyTerminal(DataExportRequestDO record, BpmProcessInstanceResultRespDTO result) {
        if (!Objects.equals(record.getProcessInstanceId(), result.getId())
                || !PROCESS_KEY.equals(result.getProcessDefinitionKey())
                || !String.valueOf(record.getId()).equals(result.getBusinessKey())
                || result.getEndTime() == null || result.getStatus() == null
                || !BpmProcessInstanceStatusEnum.isProcessEndStatus(result.getStatus())) {
            return false;
        }
        boolean withdrawing = DataExportRequestDO.STATUS_CANCEL_PENDING.equals(record.getStatus());
        String status = withdrawing ? DataExportRequestDO.STATUS_CANCELED : switch (
                BpmProcessInstanceStatusEnum.valueOf(result.getStatus())) {
            case APPROVE -> DataExportRequestDO.STATUS_APPROVED;
            case REJECT -> DataExportRequestDO.STATUS_REJECTED;
            default -> DataExportRequestDO.STATUS_CANCELED;
        };
        LocalDateTime approved = DataExportRequestDO.STATUS_APPROVED.equals(status) ? result.getEndTime() : null;
        String reason = withdrawing ? "申请人撤回，审批流程已结束"
                : StrUtil.maxLength(StrUtil.nullToEmpty(result.getReason()), 500);
        exportMapper.transitConfirmed(record.getId(), result.getId(), record.getStatus(), status, reason, approved,
                approved == null ? null : approved.plusHours(DOWNLOAD_HOURS));
        // 已观察到终态，即使 CAS 输给并发回调，也需要列表重新读取。
        return true;
    }

    /** 为发起响应丢失的申请找回同一业务键的实例。正常已绑定记录不产生额外 RPC。 */
    private void recoverBinding(DataExportRequestDO record, boolean allowUnavailable) {
        if (StrUtil.isNotBlank(record.getProcessInstanceId())) {
            return;
        }
        String instanceId;
        try {
            instanceId = findInstanceByBusinessKey(record.getId());
        } catch (RuntimeException unavailable) {
            if (!allowUnavailable) {
                throw unavailable;
            }
            log.warn("导出流程绑定待核实，exportId={} failure={}", record.getId(), unavailable.getClass().getSimpleName());
            return;
        }
        if (StrUtil.isNotBlank(instanceId)) {
            verifyOrBindProcess(record, instanceId);
        }
    }

    private String findInstanceByBusinessKey(Long id) {
        return processInstanceApi.getProcessInstanceIdByBusinessKey(PROCESS_KEY, String.valueOf(id)).getCheckedData();
    }

    private boolean verifyOrBindProcess(DataExportRequestDO record, String instanceId) {
        if (StrUtil.isNotBlank(record.getProcessInstanceId())) {
            return Objects.equals(record.getProcessInstanceId(), instanceId);
        }
        if (exportMapper.bindProcess(record.getId(), instanceId) != 1) {
            var current = exportMapper.selectById(record.getId());
            if (current == null || !Objects.equals(current.getProcessInstanceId(), instanceId)) {
                return false;
            }
        }
        record.setProcessInstanceId(instanceId);
        return true;
    }

    /**
     * 受理申请人的撤回，先锁定业务状态以防审批回调赋予下载资格。
     */
    public void cancel(Long id) {
        DataExportRequestDO record = own(id);
        if (DataExportRequestDO.STATUS_PENDING.equals(record.getStatus())) {
            if (exportMapper.requestCancellation(id, record.getUserId(), LocalDateTime.now(clock)) == 1) {
                reconcileCancellation(id);
                return;
            }
            record = own(id);
        }
        if (DataExportRequestDO.STATUS_CANCEL_PENDING.equals(record.getStatus())) {
            reconcileCancellation(id);
            return;
        }
        if (!DataExportRequestDO.STATUS_CANCELED.equals(record.getStatus())) {
            throw exception(DATA_EXPORT_STATE_INVALID, record.getStatus());
        }
    }

    /** 按到期时间限量领取，外部服务异常时让其它记录在下一轮优先处理。 */
    public boolean reconcileDueCancellations() {
        long started = System.nanoTime();
        for (DataExportRequestDO record : exportMapper.selectDueCancellations(LocalDateTime.now(clock))) {
            if (System.nanoTime() - started >= RECONCILE_BUDGET_NANOS || Thread.currentThread().isInterrupted()) {
                break;
            }
            if (!reconcileCancellation(record.getId())) {
                return false;
            }
        }
        return true;
    }

    private boolean reconcileCancellation(Long id) {
        LocalDateTime now = LocalDateTime.now(clock);
        LocalDateTime retryAt = now.plus(CANCEL_RETRY_DELAY);
        if (exportMapper.claimCancellation(id, now, retryAt) != 1) {
            return true;
        }
        DataExportRequestDO record = exportMapper.selectById(id);
        if (record == null || !DataExportRequestDO.STATUS_CANCEL_PENDING.equals(record.getStatus())) {
            return true;
        }
        try {
            // 即使已有绑定也按业务键核对，避免把撤回发给其它流程。
            String instanceId = findInstanceByBusinessKey(id);
            if (StrUtil.isBlank(instanceId)) {
                return true;
            }
            if (!verifyOrBindProcess(record, instanceId)) {
                log.warn("导出撤回等待核对流程绑定，exportId={}", id);
                return true;
            }
            if (confirmCancellationTerminal(record) || !LocalDateTime.now(clock).isBefore(retryAt)) {
                return true;
            }
            try {
                processInstanceApi.cancelProcessInstanceByStartUser(record.getUserId(), instanceId, CANCEL_REASON)
                        .checkError();
            } catch (RuntimeException uncertain) {
                // 超时或已结束都可能是撤回已执行，必须用终态回执核实。
                if (confirmCancellationTerminal(record)) {
                    return true;
                }
                throw uncertain;
            }
            confirmCancellationTerminal(record);
            return true;
        } catch (RuntimeException unavailable) {
            log.warn("导出撤回待对账，exportId={} failure={}", id, unavailable.getClass().getSimpleName());
            return false;
        }
    }

    private boolean confirmCancellationTerminal(DataExportRequestDO record) {
        return refreshPending(List.of(record), null, false);
    }

    /**
     * 本人的申请分页。
     */
    public PageResult<DataExportRespVO> myPage(PageParam page) {
        Long userId = requireUser();
        PageResult<DataExportRequestDO> result = exportMapper.selectMyPage(userId, page);
        if (refreshPending(result.getList(), null, true)) {
            result = exportMapper.selectMyPage(userId, page);
        }
        List<DataExportRespVO> list = new ArrayList<>(result.getList().size());
        for (DataExportRequestDO record : result.getList()) {
            DataExportRespVO vo = cn.iocoder.yudao.framework.common.util.object.BeanUtils.toBean(record,
                    DataExportRespVO.class);
            vo.setTableName(StrUtil.isBlank(record.getSchemaName()) ? record.getTableName()
                    : record.getSchemaName() + "." + record.getTableName());
            list.add(vo);
        }
        return new PageResult<>(list, result.getTotal());
    }

    /**
     * 生成导出文件（一次性）：重新执行查询并脱敏，文件带导出人水印，标记已下载后才返回内容。
     */
    public ExportFile download(Long id) {
        DataExportRequestDO record = own(id);
        if (refreshPending(List.of(record), null, false)) {
            record = own(id);
        }
        if (!DataExportRequestDO.STATUS_APPROVED.equals(record.getStatus())) {
            throw exception(DATA_EXPORT_STATE_INVALID, record.getStatus());
        }
        LocalDateTime now = LocalDateTime.now(clock);
        if (record.getExpireTime() == null || !record.getExpireTime().isAfter(now)) {
            throw exception(DATA_EXPORT_EXPIRED);
        }
        DataQueryResultRespVO result = dataQueryService.executeForExport(
                query(record.getDatasourceId(), record.getSqlText(), record.getRowLimit()));
        byte[] content = excel(record, result, watermark(record, now));
        int rows = result.getRows() == null ? 0 : result.getRows().size();
        LocalDateTime completed = LocalDateTime.now(clock);
        if (!record.getExpireTime().isAfter(completed)) {
            throw exception(DATA_EXPORT_EXPIRED);
        }
        if (exportMapper.markDownloaded(record.getId(), record.getRevision(), completed, rows) != 1) {
            // 并发下载或刚好过期：只有一个请求能拿到文件。
            throw exception(DATA_EXPORT_STATE_INVALID, "已被下载或已过期");
        }
        return new ExportFile("数据导出_" + record.getId() + ".xlsx", content, rows);
    }

    /**
     * 导出文件。
     */
    public record ExportFile(String filename, byte[] content, int rows) {

        /** 编码后的文件名。 */
        public String encodedFilename() {
            return HttpUtils.encodeUtf8(filename);
        }
    }

    // ==================== 内部 ====================

    /**
     * 构造 Excel：首行为合并的水印说明，第二行为列名（已脱敏列加标注）。
     */
    static byte[] excel(DataExportRequestDO record, DataQueryResultRespVO result, String watermark) {
        List<DataQueryResultRespVO.Column> columns = result.getColumns() == null ? List.of() : result.getColumns();
        Set<String> masked = new HashSet<>();
        if (result.getMaskedColumns() != null) {
            result.getMaskedColumns().forEach(column -> masked.add(column.getName()));
        }
        List<List<String>> head = new ArrayList<>();
        for (DataQueryResultRespVO.Column column : columns) {
            String label = StrUtil.blankToDefault(column.getLabel(), column.getName());
            head.add(List.of(watermark, masked.contains(column.getName()) ? label + "（已脱敏）" : label));
        }
        if (head.isEmpty()) {
            head.add(List.of(watermark, "无数据"));
        }
        List<List<Object>> data = new ArrayList<>();
        for (Map<String, Object> row : result.getRows() == null ? List.<Map<String, Object>>of() : result.getRows()) {
            List<Object> values = new ArrayList<>(columns.size());
            for (DataQueryResultRespVO.Column column : columns) {
                Object value = row.get(column.getName());
                values.add(value == null ? null : String.valueOf(value));
            }
            data.add(values);
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        FesodSheet.write(out).registerConverter(new LongStringConverter())
                .head(head).sheet("导出" + record.getId()).doWrite(data);
        return out.toByteArray();
    }

    /**
     * 水印：导出人、时间与申请编号，用于泄露溯源。
     */
    static String watermark(DataExportRequestDO record, LocalDateTime now) {
        String nickname = StrUtil.blankToDefault(SecurityFrameworkUtils.getLoginUserNickname(), "用户");
        return "导出人：" + nickname + "（" + record.getUserId() + "）  导出时间：" + TIME.format(now)
                + "  申请编号：" + record.getId() + "  仅限审批用途，禁止外传";
    }

    /**
     * 本人的申请。
     */
    private DataExportRequestDO own(Long id) {
        Long userId = requireUser();
        DataExportRequestDO record = id == null ? null : exportMapper.selectById(id);
        if (record == null) {
            throw exception(DATA_EXPORT_NOT_EXISTS);
        }
        if (!Objects.equals(record.getUserId(), userId)) {
            throw exception(DATA_EXPORT_FORBIDDEN);
        }
        return record;
    }

    /**
     * 当前用户。
     */
    private static Long requireUser() {
        Long userId = SecurityFrameworkUtils.getLoginUserId();
        if (userId == null) {
            throw exception(DATA_EXPORT_FORBIDDEN);
        }
        return userId;
    }

    /**
     * 构造查询请求。
     */
    private static DataQueryExecuteReqVO query(Long datasourceId, String sql, Integer limit) {
        DataQueryExecuteReqVO query = new DataQueryExecuteReqVO();
        query.setDatasourceId(datasourceId);
        query.setSql(sql);
        query.setLimit(limit);
        return query;
    }
}
