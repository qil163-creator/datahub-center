package cn.iocoder.yudao.module.governance.controller.admin.metadata.vo.object;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

@Data
public class MetaSchemaImpactRespVO {

    private Long instanceId;
    private List<Change> changes = List.of();
    private List<Delivery> deliveries = List.of();
    private List<Reference> downstream = List.of();
    private List<Reference> tasks = List.of();
    private List<Reference> assets = List.of();
    private List<Reference> apis = List.of();
    private List<String> coverage = new ArrayList<>();

    public record Change(Long id, String name, String property, String beforeValue, String afterValue, Integer changeType) {
    }

    public record Delivery(Long recipientId, String status, Long messageId) {
    }

    public record Reference(Long id, String name, String detail) {
    }
}
