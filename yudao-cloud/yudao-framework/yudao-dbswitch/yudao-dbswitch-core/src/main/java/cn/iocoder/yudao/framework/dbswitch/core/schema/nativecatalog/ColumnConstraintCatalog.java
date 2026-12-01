package cn.iocoder.yudao.framework.dbswitch.core.schema.nativecatalog;

import cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum;
import cn.iocoder.yudao.framework.dbswitch.core.model.ColumnConstraints;

import javax.sql.DataSource;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

/** 从产品目录读取约束。仅把无条件、单个普通键列的有效唯一索引认作单列唯一。 */
public final class ColumnConstraintCatalog {

    private ColumnConstraintCatalog() {
    }

    /** 返回整张表的列约束，调用方可与同次读取的字段集合核对。 */
    public static Optional<Map<String, ColumnConstraints>> read(DataSource source, ProductTypeEnum product,
            String schema, String table) {
        String sql = switch (product) {
            case POSTGRESQL -> POSTGRES;
            case MYSQL, MARIADB -> MYSQL;
            default -> null;
        };
        if (sql == null) {
            return Optional.empty();
        }
        try (var connection = source.getConnection(); var statement = connection.prepareStatement(sql)) {
            statement.setString(1, schema);
            statement.setString(2, table);
            Map<String, ColumnConstraints> result = new HashMap<>();
            try (var rows = statement.executeQuery()) {
                while (rows.next()) {
                    result.put(rows.getString(1), new ColumnConstraints(rows.getBoolean(2), rows.getBoolean(3)));
                }
            }
            return Optional.of(result);
        } catch (SQLException e) {
            throw new IllegalStateException("源端列约束读取失败", e);
        }
    }

    private static final String POSTGRES = """
            SELECT a.attname,
                   EXISTS (SELECT 1 FROM pg_catalog.pg_constraint k
                           WHERE k.conrelid=t.oid AND k.contype='f' AND a.attnum=ANY(k.conkey)),
                   EXISTS (SELECT 1 FROM pg_catalog.pg_index i
                           WHERE i.indrelid=t.oid AND i.indisunique AND i.indisvalid AND i.indislive
                             AND i.indpred IS NULL AND i.indnkeyatts=1 AND i.indkey[0]=a.attnum)
            FROM pg_catalog.pg_namespace n
            JOIN pg_catalog.pg_class t ON t.relnamespace=n.oid
            JOIN pg_catalog.pg_attribute a ON a.attrelid=t.oid AND a.attnum>0 AND NOT a.attisdropped
            WHERE n.nspname=? AND t.relname=?
            """;

    private static final String MYSQL = """
            SELECT c.COLUMN_NAME,
                   EXISTS (SELECT 1 FROM information_schema.KEY_COLUMN_USAGE k
                           WHERE k.TABLE_SCHEMA=c.TABLE_SCHEMA AND k.TABLE_NAME=c.TABLE_NAME
                             AND k.COLUMN_NAME=c.COLUMN_NAME AND k.REFERENCED_TABLE_NAME IS NOT NULL),
                   EXISTS (SELECT 1 FROM information_schema.STATISTICS i
                           WHERE i.TABLE_SCHEMA=c.TABLE_SCHEMA AND i.TABLE_NAME=c.TABLE_NAME AND i.NON_UNIQUE=0
                           GROUP BY i.INDEX_NAME HAVING COUNT(*)=1 AND MAX(i.COLUMN_NAME)=c.COLUMN_NAME)
            FROM information_schema.COLUMNS c WHERE c.TABLE_SCHEMA=? AND c.TABLE_NAME=?
            """;
}
