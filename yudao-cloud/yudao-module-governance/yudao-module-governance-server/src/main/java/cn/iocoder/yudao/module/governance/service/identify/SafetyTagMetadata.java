package cn.iocoder.yudao.module.governance.service.identify;

import cn.hutool.core.util.StrUtil;
import cn.iocoder.yudao.framework.common.core.KeyValue;
import cn.iocoder.yudao.module.dataforge.api.database.DatabaseApi;
import cn.iocoder.yudao.module.dataforge.api.database.dto.DatabaseColumnRespDTO;
import cn.iocoder.yudao.module.dataforge.api.database.dto.DatabaseConnectionRespDTO;
import cn.iocoder.yudao.module.governance.service.metadata.MetaTableKeyResolver;
import jakarta.annotation.Resource;
import org.springframework.stereotype.Service;

import java.util.List;

import static cn.iocoder.yudao.framework.common.exception.enums.GlobalErrorCodeConstants.BAD_REQUEST;
import static cn.iocoder.yudao.framework.common.exception.util.ServiceExceptionUtil.exception;

/** 打标和扫描共用的数据源选择与精确物理身份解析。 */
@Service
public class SafetyTagMetadata {

    @Resource private DatabaseApi databases;
    @Resource private MetaTableKeyResolver resolver;

    public List<KeyValue<Long, String>> sources() {
        return databases.getDatabaseList(null).getCheckedData().stream()
                .map(db -> new KeyValue<>(db.getId(), db.getName())).toList();
    }

    public List<String> tables(Long databaseId) {
        return databases.getTableNameList(databaseId).getCheckedData();
    }

    public List<DatabaseColumnRespDTO> columns(Long databaseId, String tableName) {
        return databases.getTableColumnList(databaseId, tableName).getCheckedData();
    }

    public String schema(Long databaseId) {
        DatabaseConnectionRespDTO db = databases.getDatabaseList(null).getCheckedData().stream()
                .filter(item -> databaseId.equals(item.getId())).findFirst().orElseThrow(() -> exception(BAD_REQUEST));
        return StrUtil.emptyToNull(db.getSchema());
    }

    /** 写入仅接受大小写完全一致的物理对象；旧标签没有命名空间时只接受唯一命中。 */
    public Long tableId(Long databaseId, String schema, String tableName) {
        var key = new MetaTableKeyResolver.TableKey(databaseId, schema, tableName);
        var hit = resolver.resolve(List.of(key)).get(key);
        return hit != null && tableName.equals(hit.tableName()) && (schema == null || schema.equals(hit.schemaName()))
                ? hit.tableId() : null;
    }
}
