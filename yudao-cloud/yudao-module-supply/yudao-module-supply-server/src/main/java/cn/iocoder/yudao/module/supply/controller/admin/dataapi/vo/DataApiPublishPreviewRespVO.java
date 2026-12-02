package cn.iocoder.yudao.module.supply.controller.admin.dataapi.vo;

import io.swagger.v3.oas.annotations.media.Schema;

import java.util.List;

@Schema(description = "管理后台 - API 发布前契约差异与授权影响")
public record DataApiPublishPreviewRespVO(Long activeReleaseId, Integer activeRevision, String draftConfigHash,
        List<Change> changes, List<Grant> grants, boolean grantsReadable, boolean grantsTruncated, String testedRunNo) {

    public record Change(String section, String name, String action, String before, String after) { }

    public record Grant(Long appId, String appName, String decision) { }
}
