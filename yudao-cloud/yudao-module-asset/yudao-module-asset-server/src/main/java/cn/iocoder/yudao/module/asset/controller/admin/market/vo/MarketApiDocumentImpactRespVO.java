package cn.iocoder.yudao.module.asset.controller.admin.market.vo;

import java.util.List;

public record MarketApiDocumentImpactRespVO(List<Document> documents, boolean truncated) {
    public record Document(Long assetId, String assetName, String assetVersion) { }
}
