package cn.iocoder.yudao.module.dataforge.controller.admin.fullsync.vo;

import cn.iocoder.yudao.module.dataforge.controller.admin.access.vo.DataAccessSaveReqVO;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.util.List;
import java.util.Map;

/**
 * 整库同步四步向导配置。
 *
 * <p>继承离线同步保存契约，避免向导与离线同步配置出现两套字段语义；运行统一由 SeaTunnel Zeta 承担。</p>
 */
@Schema(description = "管理后台 - 整库同步向导配置")
@Data
@EqualsAndHashCode(callSuper = true)
public class FullSyncWizardConfigVO extends DataAccessSaveReqVO {

    @Schema(description = "责任人编号，仅保存配置")
    @Positive
    private Long responsibleUserId;

    @Size(max = 100)
    private String responsibleName;

    @Size(max = 50)
    private String responsiblePhone;

    @Schema(description = "工作流上线状态，由后端运行控制维护")
    @Min(0)
    @Max(1)
    @NotNull
    private Integer taskStatus = 0;

    @Schema(description = "已核对的周期调度状态；实时同步表示是否处于启动状态。由后端运行控制维护")
    @NotNull
    private Boolean scheduleEnabled = false;

    @Schema(description = "执行方式：MANUAL 手动一次性全量、CRON 周期全量、REALTIME 实时同步（CDC）")
    @Pattern(regexp = "MANUAL|CRON|REALTIME")
    @NotNull
    private String executionMethod = "MANUAL";

    @Schema(description = "实时同步启动方式：INITIAL 先全量快照再接增量，LATEST 只同步启动之后的变更；仅实时同步有值")
    @Pattern(regexp = "INITIAL|LATEST")
    private String cdcStartupMode;

    @Schema(description = "实时同步是否把来源的删除同步到目标；false 时保留目标行。仅实时同步有值")
    private Boolean cdcSyncDelete;

    @Schema(description = "批任务中单表节点失败后是否继续其他独立表；false 时按表顺序执行并在失败时停止")
    @NotNull
    private Boolean errorContinue = false;

    @Schema(description = "errorContinue 为 true 的批任务在每台 Worker 上同时同步的表数上限；为空表示不限制")
    private Integer maxParallelTables;

    @Schema(description = "脏数据策略：STOP 停止，IGNORE 容忍 Doris 批加载拒绝的记录，CONTINUE 要求逐行留存后继续；发布时校验运行能力")
    @Pattern(regexp = "IGNORE|STOP|CONTINUE")
    @NotNull
    private String dirtyDataStrategy = "STOP";

    /** 整库同步只有 SeaTunnel 一个执行引擎。 */
    @Pattern(regexp = "SEATUNNEL")
    @NotNull
    private String engine = "SEATUNNEL";

    @Size(max = 64)
    @NotBlank
    private String executionStrategy = "SERIAL_WAIT";

    @Pattern(regexp = "HIGHEST|HIGH|MEDIUM|LOW|LOWEST")
    @NotNull
    private String taskPriority = "MEDIUM";

    @Size(max = 128)
    private String workerGroup = "default";

    @Min(0)
    @Max(1000)
    @NotNull
    private Integer retryTimes = 0;

    @Min(0)
    @Max(10080)
    @NotNull
    private Integer retryInterval = 1;

    @Min(0)
    @Max(10080)
    @NotNull
    private Integer delayTime = 0;

    @Positive
    @NotNull
    private Integer driverCores = 1;

    @Size(max = 32)
    private String driverMemory = "1G";

    @Positive
    @NotNull
    private Integer executorCount = 2;

    @Size(max = 32)
    private String executorMemory = "2G";

    @Positive
    @NotNull
    private Integer executorCores = 2;

    @Size(max = 128)
    private String yarnQueue = "default";

    @Size(max = 2000)
    private String partitionRule;

    @Size(max = 2000)
    private String bucketRule;

    @Min(1)
    @Max(100)
    @NotNull
    private Integer replicaCount = 1;

    @Valid
    @Size(max = 100)
    @NotNull
    private List<@NotNull AppendColumn> appendColumns = List.of();

    @Schema(description = "手动同步时为缺失的目标表生成建表计划")
    private boolean autoCreateTargetTables;

    @Schema(description = "第三步批量匹配及新增映射使用的目标表名前缀")
    @Pattern(regexp = "(?:[A-Za-z_][A-Za-z0-9_]{0,61})?")
    private String defaultTargetTablePrefix;

    @Schema(description = "按来源表保存的映射属性；新表可配置分区列、分桶列和桶数")
    @Size(max = 10000)
    @NotNull
    private Map<String, Object> tableProperties = Map.of();

    @Data
    public static class AppendColumn {
        @Size(max = 128)
        private String name;
        @Size(max = 128)
        private String type;
        @Size(max = 2000)
        private String value;
        @Min(0)
        private Integer length;
        @Min(0)
        private Integer scale;
        @Size(max = 2000)
        private String defaultValue;
        @Size(max = 1000)
        private String description;
    }

    @Schema(description = "执行模式，固定为 DOLPHIN_SEATUNNEL：由 DolphinScheduler 调度 SeaTunnel Zeta",
            example = "DOLPHIN_SEATUNNEL")
    @Pattern(regexp = "DOLPHIN_SEATUNNEL")
    private String executionMode;

    /** 服务端冻结的运行计划，不能通过保存步骤写入。 */
    @Schema(hidden = true)
    @lombok.ToString.Exclude
    private String nativePlanFingerprint;

    /** 发布时确认缺失的目标表；请求不能指定。 */
    @Schema(hidden = true)
    private List<String> nativeCreateTargets;

    /** 服务端确认所有目标可以按同一非空唯一键重复写入时开启。 */
    @Schema(hidden = true)
    private Boolean nativePlanRepeatable;
}
