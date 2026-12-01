package cn.iocoder.yudao.module.modeling.service.model;

import cn.hutool.core.util.StrUtil;
import cn.iocoder.yudao.framework.security.core.service.SecurityFrameworkService;
import cn.iocoder.yudao.module.governance.api.lineage.LineageReadApi;
import cn.iocoder.yudao.module.governance.enums.lineage.LineageSourceTypeEnum;
import cn.iocoder.yudao.module.modeling.controller.admin.model.vo.materialized.ModelMaterializedImpactRespVO;
import cn.iocoder.yudao.module.modeling.controller.admin.model.vo.materialized.ModelMaterializedImpactRespVO.Item;
import cn.iocoder.yudao.module.supply.api.dataapi.SupplyDataApiApi;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/** 从所属服务读取可证明的直接引用。每一类依赖独立保留查询范围和失败提示。 */
@Service
@Slf4j
@RequiredArgsConstructor
public class ModelMaterializedImpactService {

    private final LineageReadApi lineage;
    private final SupplyDataApiApi supply;
    private final SecurityFrameworkService security;

    /** 只接受发布规划器解析出的数据源、默认命名空间和表。 */
    public ModelMaterializedImpactRespVO inspect(Long datasourceId, String schemaName, String tableName) {
        var result = new ModelMaterializedImpactRespVO();
        readLineage(result, datasourceId, schemaName, tableName);
        readApis(result, datasourceId, schemaName, tableName);
        return result;
    }

    private void readLineage(ModelMaterializedImpactRespVO result, Long datasourceId,
            String schemaName, String tableName) {
        try {
            if (!security.hasPermission("governance:lineage:query")) {
                result.getWarnings().add("缺少血缘查询权限，无法列出下游库表和读写任务。");
                return;
            }
            var refs = lineage.getTableReferences(datasourceId, schemaName, tableName).getCheckedData();
            result.setLineageAvailable(refs.isLocated());
            result.setTables(refs.getTables().stream().map(table -> new Item(table.nodeId(),
                    StrUtil.isBlank(table.schemaName()) ? table.tableName() : table.schemaName() + "." + table.tableName(),
                    "数据源 #" + table.datasourceId())).toList());
            result.setTasks(refs.getTasks().stream().map(task -> new Item(task.sourceId(),
                    StrUtil.blankToDefault(task.sourceName(), "任务 #" + task.sourceId()),
                    LineageSourceTypeEnum.isValid(task.sourceType())
                            ? LineageSourceTypeEnum.valueOf(task.sourceType()).getLabel() : task.sourceType())).toList());
            result.getWarnings().add(refs.isLocated() ? "库表和任务按已上报的直接血缘查询，未上报、未解析和间接依赖不在范围内。"
                    : "未定位到该表的血缘节点，无法确认下游库表和读写任务。");
            if (refs.isTruncated()) {
                result.getWarnings().add("血缘查询达到返回上限，库表和任务列表可能不完整。");
            }
        } catch (RuntimeException ex) {
            log.warn("物化预检血缘查询失败，数据源编号={}，异常类型={}", datasourceId, ex.getClass().getSimpleName());
            result.getWarnings().add("血缘查询暂不可用，无法确认下游库表和读写任务。");
        }
    }

    private void readApis(ModelMaterializedImpactRespVO result, Long datasourceId, String schemaName, String tableName) {
        try {
            if (!security.hasPermission("supply:data-api:query")) {
                result.getWarnings().add("缺少数据 API 查询权限，无法列出引用接口。");
                return;
            }
            var refs = supply.getPublishedTableReferences(datasourceId, schemaName, tableName).getCheckedData();
            result.setApisAvailable(!refs.isUnresolved());
            result.setApis(refs.getApis().stream().map(api -> new Item(api.getId(), api.getName(), api.getPath())).toList());
            result.getWarnings().add("API 按当前上线的单表向导发布版本匹配目标表，SQL、指标和其他间接引用未覆盖。");
            if (refs.isTruncated()) {
                result.getWarnings().add("API 候选超过查询上限，匹配结果可能不完整。");
            }
            if (refs.isUnresolved()) {
                result.getWarnings().add("部分 API 发布合同的物理表身份无法核实，仅列出已确认的接口。");
            }
        } catch (RuntimeException ex) {
            log.warn("物化预检 API 绑定查询失败，数据源编号={}，异常类型={}", datasourceId, ex.getClass().getSimpleName());
            result.getWarnings().add("数据 API 查询暂不可用，无法确认引用接口。");
        }
    }
}
