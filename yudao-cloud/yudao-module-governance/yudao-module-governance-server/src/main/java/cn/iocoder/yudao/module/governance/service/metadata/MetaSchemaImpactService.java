package cn.iocoder.yudao.module.governance.service.metadata;

import cn.iocoder.yudao.framework.security.core.service.SecurityFrameworkService;
import cn.iocoder.yudao.module.asset.api.metadata.AssetMetadataReferenceApi;
import cn.iocoder.yudao.module.governance.controller.admin.lineage.vo.LineageGraphReqVO;
import cn.iocoder.yudao.module.governance.controller.admin.lineage.vo.LineageGraphNodeRespVO;
import cn.iocoder.yudao.module.governance.controller.admin.metadata.vo.object.MetaSchemaImpactRespVO;
import cn.iocoder.yudao.module.governance.controller.admin.metadata.vo.object.MetaSchemaImpactRespVO.Change;
import cn.iocoder.yudao.module.governance.controller.admin.metadata.vo.object.MetaSchemaImpactRespVO.Delivery;
import cn.iocoder.yudao.module.governance.controller.admin.metadata.vo.object.MetaSchemaImpactRespVO.Reference;
import cn.iocoder.yudao.module.governance.controller.admin.metadata.vo.object.MetaTableRespVO;
import cn.iocoder.yudao.module.governance.dal.dataobject.metadata.MetaChangeDO;
import cn.iocoder.yudao.module.governance.dal.dataobject.metadata.MetaColumnDO;
import cn.iocoder.yudao.module.governance.dal.mysql.metadata.MetaChangeAlertMapper;
import cn.iocoder.yudao.module.governance.dal.mysql.metadata.MetaColumnMapper;
import cn.iocoder.yudao.module.governance.service.lineage.LineageQueryService;
import cn.iocoder.yudao.module.supply.api.dataapi.SupplyDataApiApi;
import jakarta.annotation.Resource;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

@Service
public class MetaSchemaImpactService {

    @Resource
    private MetaObjectService metadata;

    @Resource
    private MetaChangeAlertMapper alerts;

    @Resource
    private MetaColumnMapper columns;

    @Resource
    private LineageQueryService lineage;

    @Resource
    private AssetMetadataReferenceApi assets;

    @Resource
    private SupplyDataApiApi supply;

    @Resource
    private SecurityFrameworkService security;

    /** 变更和接收人来自采集记录，依赖范围在当前登录角色下实时查询。 */
    public MetaSchemaImpactRespVO read(Long tableId, Long requestedInstanceId) {
        var table = metadata.getTableDetail(tableId);
        long instanceId = requestedInstanceId == null ? alerts.selectLatestInstanceId(tableId) : requestedInstanceId;
        var result = new MetaSchemaImpactRespVO();
        if (instanceId == 0) return result;
        var changes = alerts.selectRiskChanges(tableId, instanceId);
        if (changes.isEmpty()) return result;

        result.setInstanceId(instanceId);
        var fieldIds = changes.stream().filter(row -> row.getObjectType() == MetaChangeDO.OBJECT_TYPE_COLUMN)
                .map(MetaChangeDO::getObjectId).distinct().toList();
        var fields = (fieldIds.isEmpty() ? List.<MetaColumnDO>of() : columns.selectBatchIds(fieldIds)).stream()
                .collect(Collectors.toMap(MetaColumnDO::getId, Function.identity()));
        result.setChanges(changes.stream().limit(100).map(row -> {
            MetaColumnDO column = fields.get(row.getObjectId());
            String name = row.getObjectType() == MetaChangeDO.OBJECT_TYPE_TABLE ? table.getTableName()
                    : column == null ? "#" + row.getObjectId() : column.getColumnName();
            return new Change(row.getId(), name, row.getProperty(), row.getBeforeValue(), row.getAfterValue(),
                    row.getChangeType());
        }).toList());
        if (changes.size() > 100) result.getCoverage().add("风险明细只展示前 100 项，请在变更记录查看其余条目。");
        var deliveries = alerts.selectDelivery(tableId, instanceId);
        result.setDeliveries(deliveries.stream().map(row -> new Delivery(row.getReceiverId(), row.getStatus(),
                row.getMessageId())).toList());
        if (deliveries.isEmpty()) result.getCoverage().add("这次采集未生成结构告警投递记录。");

        var downstream = resolveLineage(tableId, result);
        var metaIds = Stream.concat(Stream.of(tableId), downstream.stream().map(LineageGraphNodeRespVO::getMetaTableId))
                .filter(Objects::nonNull).distinct().toList();
        resolveAssets(metaIds, result);
        resolveApis(table, downstream, result);
        return result;
    }

    private List<LineageGraphNodeRespVO> resolveLineage(Long tableId, MetaSchemaImpactRespVO result) {
        if (!security.hasPermission("governance:lineage:query")) {
            result.getCoverage().add("当前账号无血缘查询权限，下游表与任务未核查。");
            return List.of();
        }
        try {
            var root = lineage.resolveByMetaTable(tableId);
            if (root == null) {
                result.getCoverage().add("该表尚未登记血缘，下游表与任务未核查。");
                return List.of();
            }
            var request = new LineageGraphReqVO();
            request.setNodeId(root.getId());
            request.setDepth(1);
            var graph = lineage.getGraph(request);
            var tableIds = new HashSet<Long>();
            var tasks = new LinkedHashMap<String, Reference>();
            for (var edge : graph.getEdges()) {
                if (root.getId().equals(edge.getUpstreamNodeId())) tableIds.add(edge.getDownstreamNodeId());
                if (root.getId().equals(edge.getUpstreamNodeId()) || root.getId().equals(edge.getDownstreamNodeId())) {
                    for (var task : edge.getSources()) {
                        tasks.putIfAbsent(task.getSourceType() + ":" + task.getSourceId(),
                                new Reference(task.getSourceId(), task.getSourceName(), task.getSourceType()));
                    }
                }
            }
            var tables = graph.getNodes().stream().filter(node -> tableIds.contains(node.getId())
                            && !root.getId().equals(node.getId()) && "TABLE".equals(node.getNodeType())).toList();
            result.setTasks(new ArrayList<>(tasks.values()));
            result.setDownstream(tables.stream().map(node -> new Reference(node.getId(), node.getTableName(),
                    node.getSchemaName())).toList());
            result.getCoverage().add("下游表和任务取已登记的一层血缘" +
                    (Boolean.TRUE.equals(graph.getTruncated()) ? "，图已截断。" : "。"));
            return tables;
        } catch (RuntimeException ex) {
            result.getCoverage().add("血缘服务暂不可用，下游表与任务未核查。");
            return List.of();
        }
    }

    private void resolveAssets(List<Long> metaIds, MetaSchemaImpactRespVO result) {
        if (!security.hasPermission("asset:data-asset:query")) {
            result.getCoverage().add("当前账号无资产查询权限，关联资产未核查。");
            return;
        }
        try {
            var references = assets.getTableReferences(metaIds.stream().limit(AssetMetadataReferenceApi.LIMIT).toList())
                    .getCheckedData();
            result.setAssets(references.stream().limit(100)
                    .map(asset -> new Reference(asset.assetId(), asset.assetName(), "元数据表 #" + asset.metaTableId()))
                    .toList());
            if (metaIds.size() > AssetMetadataReferenceApi.LIMIT || references.size() > 100) {
                result.getCoverage().add("已达到资产核查范围上限。");
            }
        } catch (RuntimeException ex) {
            result.getCoverage().add("资产服务暂不可用，关联资产未核查。");
        }
    }

    private void resolveApis(MetaTableRespVO source, List<LineageGraphNodeRespVO> downstream,
            MetaSchemaImpactRespVO result) {
        if (!security.hasPermission("supply:data-api:query")) {
            result.getCoverage().add("当前账号无数据服务查询权限，在线 API 未核查。");
            return;
        }
        record Target(Long datasourceId, String schema, String name) {
        }
        String schema = source.getSchemaName() == null ? source.getDbName() : source.getSchemaName();
        var targets = Stream.concat(Stream.of(new Target(source.getDatasourceId(), schema, source.getTableName())),
                downstream.stream().map(node -> new Target(node.getDatasourceId(), node.getSchemaName(), node.getTableName())))
                .filter(target -> target.datasourceId() != null && target.schema() != null && target.name() != null)
                .distinct().limit(6).toList();
        var references = new LinkedHashMap<Long, Reference>();
        boolean incomplete = downstream.size() > 5 || targets.isEmpty();
        for (var target : targets) {
            try {
                var bound = supply.getPublishedTableReferences(target.datasourceId(), target.schema(), target.name())
                        .getCheckedData();
                incomplete |= bound.isTruncated() || bound.isUnresolved();
                bound.getApis().forEach(api -> references.putIfAbsent(api.getId(),
                        new Reference(api.getId(), api.getName(), api.getPath())));
            } catch (RuntimeException ex) {
                incomplete = true;
            }
        }
        result.setApis(references.values().stream().limit(100).toList());
        result.getCoverage().add("核查源表和最多五张直接下游表的在线单表 API。SQL、指标和间接调用需要另行核查。");
        if (incomplete || references.size() > 100) result.getCoverage().add("部分 API 引用未能完整核查。");
    }
}
