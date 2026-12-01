package cn.iocoder.yudao.module.modeling.controller.admin.model.vo.materialized;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

@Data
public class ModelMaterializedImpactRespVO {

    private boolean lineageAvailable;
    private boolean apisAvailable;
    private List<Item> tables = List.of();
    private List<Item> tasks = List.of();
    private List<Item> apis = List.of();
    private List<String> warnings = new ArrayList<>();

    public record Item(Long id, String name, String detail) {
    }
}
