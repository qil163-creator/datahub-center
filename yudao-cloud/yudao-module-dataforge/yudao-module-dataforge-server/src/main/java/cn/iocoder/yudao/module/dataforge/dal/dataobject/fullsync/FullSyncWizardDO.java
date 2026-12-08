package cn.iocoder.yudao.module.dataforge.dal.dataobject.fullsync;

import cn.iocoder.yudao.framework.mybatis.core.dataobject.BaseDO;
import cn.iocoder.yudao.module.dataforge.framework.mybatis.core.type.JsonbStringTypeHandler;
import com.baomidou.mybatisplus.annotation.KeySequence;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import lombok.EqualsAndHashCode;

/**
 * 整库同步四步向导草稿及外部调度提交状态。
 *
 * <p>仅保存业务配置和外部引用编号，不保存平台数据源密码。</p>
 */
@TableName(value = "dh_dataforge_full_sync_wizard", autoResultMap = true)
@KeySequence("dh_dataforge_full_sync_wizard_seq")
@Data
@EqualsAndHashCode(callSuper = true)
public class FullSyncWizardDO extends BaseDO {

    @TableId
    private Long id;

    private Integer currentStep;

    private Long revision;

    private String status;

    private String executionMode;

    private Long dataAccessId;

    private Long dsProjectCode;

    private String dsWorkerGroup;

    private String dsTenantCode;

    private Long dsSourceDatasourceCode;

    private Long dsTargetDatasourceCode;

    private Long dsWorkflowCode;

    private Integer dsScheduleId;

    private Integer dsInstanceId;

    private String submitRequestId;

    /** 实时同步启动序号；每次启动加一且不复用，Zeta 作业编号由任务编号和它推导。 */
    private Integer streamRunNo;

    /** 当前断点链起点的启动序号；启动器只从该序号之后的作业断点恢复。 */
    private Integer streamBaseRunNo;

    private String lastError;

    @TableField(typeHandler = JsonbStringTypeHandler.class)
    private String configJson;
}

