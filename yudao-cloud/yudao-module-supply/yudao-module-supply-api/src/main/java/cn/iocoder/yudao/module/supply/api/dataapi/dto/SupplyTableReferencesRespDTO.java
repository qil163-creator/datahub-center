package cn.iocoder.yudao.module.supply.api.dataapi.dto;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

@Data
public class SupplyTableReferencesRespDTO {

    private boolean truncated;
    private boolean unresolved;
    private List<SupplyApiCandidateRespDTO> apis = new ArrayList<>();
}
