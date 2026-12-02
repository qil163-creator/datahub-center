package cn.iocoder.yudao.module.modeling.controller.admin.planning.vo.bizcategory;

import io.swagger.v3.oas.annotations.media.Schema;

import java.util.List;

@Schema(description = "管理后台 - 逻辑模型业务分类选项")
public record BizCategoryModelOptionRespVO(Long id, String name, String code, List<Long> dataDomainIds) {
}
