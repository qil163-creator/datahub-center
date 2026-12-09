package cn.iocoder.yudao.framework.dbswitch.product.greenplum;

import cn.iocoder.yudao.framework.dbswitch.core.model.ColumnDescription;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.List;

/**
 * 按系统目录补正 Greenplum 6 上驱动报不出来的字段事实：是否可空、是否自增。
 *
 * <p>字段结构来自 {@code SELECT * FROM 表 WHERE 1=2} 的结果集元数据。Greenplum 6 默认用 GPORCA 生成计划，
 * 结果集描述里不带字段出自哪张表的哪一列，驱动查不到非空约束和默认值，只能把可空性报成「未知」、自增报成否；
 * 上层把「未知」当成可空，于是非空字段全被读成可空。这里用与驱动自己相同的目录条件重新取这两项，
 * 字段名、类型、长度和精度不受影响，仍用驱动报告的值。</p>
 *
 * <p>只对 Greenplum 6 生效；其他大版本原样返回，不改变它们现有的读取结果。</p>
 */
public final class GreenplumColumnFacts {

    /**
     * 初始化 {@code GreenplumColumnFacts}。
     */
    private GreenplumColumnFacts() {
    }

    /**
     * 就地补正并返回同一批字段；读不到或与目录对不上时报出原因，不保留驱动的「未知」。
     */
    public static List<ColumnDescription> apply(Connection connection, String schema, String table,
            List<ColumnDescription> columns, int timeout) {
        GreenplumServerVersion version = null;
        try {
            version = GreenplumServerVersion.read(connection, timeout);
            if (version.major() != 6 || columns == null || columns.isEmpty()) {
                return columns;
            }
            var facts = new HashMap<String, boolean[]>();
            try (var statement = connection.prepareStatement(
                    "SELECT a.attname,a.attnotnull OR (t.typtype='d' AND t.typnotnull),"
                            + "COALESCE(pg_catalog.pg_get_expr(d.adbin,d.adrelid) LIKE '%nextval(%',false) "
                            + "FROM pg_catalog.pg_class c JOIN pg_catalog.pg_namespace n ON n.oid=c.relnamespace "
                            + "JOIN pg_catalog.pg_attribute a ON a.attrelid=c.oid AND a.attnum>0 AND NOT a.attisdropped "
                            + "JOIN pg_catalog.pg_type t ON t.oid=a.atttypid "
                            + "LEFT JOIN pg_catalog.pg_attrdef d ON d.adrelid=a.attrelid AND d.adnum=a.attnum "
                            + "WHERE n.nspname=? AND c.relname=?")) {
                statement.setQueryTimeout(timeout);
                statement.setString(1, schema);
                statement.setString(2, table);
                try (var rows = statement.executeQuery()) {
                    while (rows.next()) {
                        facts.put(rows.getString(1), new boolean[]{rows.getBoolean(2), rows.getBoolean(3)});
                    }
                }
            }
            if (facts.size() != columns.size()
                    || columns.stream().anyMatch(column -> !facts.containsKey(column.getFieldName()))) {
                throw new IllegalStateException("Greenplum 6 的表 " + schema + "." + table
                        + " 的字段与系统目录对不上（结果集 " + columns.size() + " 个，目录 " + facts.size()
                        + " 个），无法确认可空性");
            }
            for (ColumnDescription column : columns) {
                boolean[] fact = facts.get(column.getFieldName());
                column.setNullable(!fact[0]);
                column.setAutoIncrement(fact[1]);
            }
            return columns;
        } catch (SQLException error) {
            throw GreenplumNativeTables.readFailure(version == null ? "Greenplum 服务端版本" :
                    version.label() + " 的表 " + schema + "." + table + " 的字段可空性", error);
        }
    }
}
