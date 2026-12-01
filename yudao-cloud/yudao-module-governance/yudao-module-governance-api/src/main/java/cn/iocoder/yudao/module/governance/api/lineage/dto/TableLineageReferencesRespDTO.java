package cn.iocoder.yudao.module.governance.api.lineage.dto;

import lombok.Data;

import java.util.List;

@Data
public class TableLineageReferencesRespDTO {

    private boolean located;
    private boolean truncated;
    private List<Table> tables = List.of();
    private List<Task> tasks = List.of();

    public record Table(Long nodeId, Long datasourceId, String schemaName, String tableName) {
    }

    public record Task(Long sourceId, String sourceType, String sourceName) {
    }
}
