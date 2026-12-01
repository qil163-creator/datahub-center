package cn.iocoder.yudao.module.supply.dal.dataobject.dataapi;

import lombok.Data;

/** 用于解析已上线 API 与物理目标表的绑定，不携带执行配置。 */
@Data
public class PublishedTableReference {
    private Long id;
    private String name;
    private String path;
    private String tableReference;
}
