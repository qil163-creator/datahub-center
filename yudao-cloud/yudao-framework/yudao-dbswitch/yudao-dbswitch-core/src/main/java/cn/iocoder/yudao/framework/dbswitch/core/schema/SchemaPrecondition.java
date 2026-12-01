package cn.iocoder.yudao.framework.dbswitch.core.schema;

import java.util.Objects;

/** 持久化计划所需的最小不可变依据；不序列化凭据或运行时列对象。 */
public record SchemaPrecondition(String schemaName, String tableName, String scopeFingerprint,
                                 String relationFingerprint, boolean tableExists, boolean hasData,
                                 String schemaFingerprint, String tableCommentFingerprint) {

    public SchemaPrecondition(String schemaName, String tableName, String scopeFingerprint,
            String relationFingerprint, boolean tableExists, boolean hasData, String schemaFingerprint) {
        this(schemaName, tableName, scopeFingerprint, relationFingerprint, tableExists, hasData, schemaFingerprint, null);
    }

    /**
     * 校验构造参数并初始化 {@code SchemaPrecondition}。
     */
    public SchemaPrecondition {
        Objects.requireNonNull(schemaName);
        Objects.requireNonNull(tableName);
        Objects.requireNonNull(scopeFingerprint);
        Objects.requireNonNull(schemaFingerprint);
    }

    /**
     * 返回当前匹配结果。
     */
    public boolean matches(SchemaObservation observation) {
        return matches(observation.precondition());
    }

    /** 旧部署未冻结表注释，按原先持久化的证据核对；新部署同时核对表注释。 */
    public boolean matches(SchemaPrecondition current) {
        return schemaName.equals(current.schemaName) && tableName.equals(current.tableName)
                && scopeFingerprint.equals(current.scopeFingerprint)
                && Objects.equals(relationFingerprint, current.relationFingerprint)
                && tableExists == current.tableExists && hasData == current.hasData
                && schemaFingerprint.equals(current.schemaFingerprint)
                && (tableCommentFingerprint == null || tableCommentFingerprint.equals(current.tableCommentFingerprint));
    }

    /**
     * 返回当前对象的文本表示。
     */
    @Override
    public String toString() {
        return "SchemaPrecondition[exists=" + tableExists + "]";
    }
}
