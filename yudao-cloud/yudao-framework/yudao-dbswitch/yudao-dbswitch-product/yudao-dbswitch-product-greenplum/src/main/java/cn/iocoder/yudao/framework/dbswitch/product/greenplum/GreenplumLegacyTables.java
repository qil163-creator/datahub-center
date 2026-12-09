package cn.iocoder.yudao.framework.dbswitch.product.greenplum;

import java.sql.Array;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Greenplum 6（PostgreSQL 9.4 内核）的建表语句预览。
 *
 * <p>这一代没有 Greenplum 7 那套目录：表的存储方式记在 {@code pg_class.relstorage} 而不是访问方法，
 * 分区记在 {@code pg_partition}、{@code pg_partition_rule} 而不是 {@code relispartition}、{@code relpartbound}，
 * 标识列、生成列、行级安全策略和 {@code pg_control_system()} 都不存在。这里只读这一代自己有的目录，
 * 不存在的特性按「没有」处理。</p>
 *
 * <p>输出只用于展示，不会被执行，也不能交给 {@link GreenplumNativeTables#plan} 建表（那条路径只认 Greenplum 7）。
 * 字段类型、默认值、约束、分布、分区、索引、规则和触发器都取服务端自己的反解析结果
 * （{@code format_type}、{@code pg_get_expr}、{@code pg_get_constraintdef}、{@code pg_get_table_distributedby}、
 * {@code pg_get_partition_def} 等），不做改写；属主、权限、注释和统计设置不在预览范围内。
 * 无法用一条建表语句完整表达的对象（子分区、继承子表、外部表等）直接拒绝并说明原因；
 * 根表语句覆盖不到的子分区差异以 SQL 注释写在末尾。</p>
 */
final class GreenplumLegacyTables {

    /** 预览文本上限；分区根表会逐个列出子分区，超过上限时拒绝而不是截断。 */
    private static final int MAX_DDL = 4 * 1_048_576;

    private static final int MAX_COLUMNS = 1600;

    private static final int MAX_ITEMS = 4096;

    private static final Pattern OPTION = Pattern.compile("[A-Za-z_][A-Za-z0-9_.]*=[A-Za-z0-9_.+-]+");

    private static final Pattern TEMPLATE_STATEMENT = Pattern.compile("(?m)^ALTER TABLE ");

    private record Relation(long oid, String storage, String persistence, boolean oids, List<String> options,
                            String tablespace, String distribution, boolean partitionRoot, String quotedSchema,
                            String quotedName) {

    }

    /**
     * 初始化 {@code GreenplumLegacyTables}。
     */
    private GreenplumLegacyTables() {
    }

    /**
     * 渲染建表语句预览；表不存在或不可见时返回 {@code null}，由调用方按「表不存在」处理。
     */
    static String ddl(Connection connection, String schema, String name, int timeout) throws SQLException {
        String target = GreenplumNativeTables.table(schema, name);
        Relation relation = relation(connection, schema, name, timeout);
        if (relation == null) {
            return null;
        }
        var statements = new ArrayList<String>();
        var notes = new ArrayList<String>();
        var body = new ArrayList<>(columns(connection, relation.oid(), schema, name, timeout));
        var deferred = constraints(connection, relation.oid(), target, body, schema, name, timeout);
        var create = new StringBuilder("CREATE ").append(relation.persistence().equals("u") ? "UNLOGGED " : "")
                .append("TABLE ").append(target).append(" (");
        if (!body.isEmpty()) {
            create.append("\n  ").append(String.join(",\n  ", body)).append('\n');
        }
        create.append(')');
        var options = new ArrayList<>(relation.options());
        if (relation.oids()) {
            options.add("oids=true");
        }
        if (!options.isEmpty()) {
            create.append(" WITH (").append(String.join(", ", options)).append(')');
        }
        if (relation.tablespace() != null) {
            create.append(" TABLESPACE ").append(relation.tablespace());
        }
        if (relation.distribution() != null && !relation.distribution().isBlank()) {
            create.append('\n').append(relation.distribution().strip());
        }
        String template = null;
        if (relation.partitionRoot()) {
            template = partitions(connection, relation, target, create, notes, schema, name, timeout);
        }
        statements.add(create.toString());
        statements.addAll(deferred);
        if (template != null) {
            statements.add(template);
        }
        statements.addAll(dependents(connection, relation.oid(), schema, name, timeout));
        var result = new StringBuilder(String.join(";\n", statements));
        if (!notes.isEmpty()) {
            result.append(';');
            notes.forEach(note -> result.append("\n-- 说明：").append(note));
        }
        if (result.length() > MAX_DDL) {
            throw unsupported(schema, name, "的建表语句超过 " + MAX_DDL / 1_048_576 + " MiB（通常是子分区过多），不做截断展示");
        }
        return result.toString();
    }

    /**
     * 读取关系本身：存储方式取 relstorage，分区根表和子分区取 pg_partition、pg_partition_rule。
     */
    private static Relation relation(Connection connection, String schema, String name, int timeout)
            throws SQLException {
        String query = "SELECT c.oid,c.relkind,c.relstorage,c.relpersistence,c.relhasoids,c.reloptions,"
                + "(SELECT pg_catalog.quote_ident(s.spcname) FROM pg_catalog.pg_tablespace s WHERE s.oid=c.reltablespace),"
                + "CASE WHEN c.relkind='r' AND c.relstorage IN('h','a','c') THEN pg_catalog.pg_get_table_distributedby(c.oid) END,"
                + "EXISTS(SELECT 1 FROM pg_catalog.pg_partition p WHERE p.parrelid=c.oid AND NOT p.paristemplate),"
                + "(SELECT pg_catalog.quote_ident(pn.nspname)||'.'||pg_catalog.quote_ident(pc.relname) "
                + "FROM pg_catalog.pg_partition_rule r JOIN pg_catalog.pg_partition p ON p.oid=r.paroid "
                + "JOIN pg_catalog.pg_class pc ON pc.oid=p.parrelid JOIN pg_catalog.pg_namespace pn ON pn.oid=pc.relnamespace "
                + "WHERE r.parchildrelid=c.oid LIMIT 1),"
                + "EXISTS(SELECT 1 FROM pg_catalog.pg_inherits i WHERE i.inhrelid=c.oid),"
                + "pg_catalog.quote_ident(n.nspname),pg_catalog.quote_ident(c.relname) "
                + "FROM pg_catalog.pg_class c JOIN pg_catalog.pg_namespace n ON n.oid=c.relnamespace "
                + "WHERE n.nspname=? AND c.relname=?";
        try (var statement = connection.prepareStatement(query)) {
            statement.setQueryTimeout(timeout);
            statement.setString(1, schema);
            statement.setString(2, name);
            try (var rows = statement.executeQuery()) {
                if (!rows.next()) {
                    return null;
                }
                long oid = rows.getLong(1);
                String kind = rows.getString(2);
                String storage = rows.getString(3);
                String persistence = rows.getString(4);
                boolean oids = rows.getBoolean(5);
                var options = options(rows.getArray(6), schema, name);
                String tablespace = rows.getString(7);
                String distribution = rows.getString(8);
                boolean partitionRoot = rows.getBoolean(9);
                String parent = rows.getString(10);
                boolean inherits = rows.getBoolean(11);
                String quotedSchema = rows.getString(12);
                String quotedName = rows.getString(13);
                if (rows.next()) {
                    throw unsupported(schema, name, "在系统目录里不唯一");
                }
                if (!"r".equals(kind)) {
                    throw unsupported(schema, name, "不是普通表（relkind=" + kind + "）");
                }
                if ("x".equals(storage)) {
                    throw unsupported(schema, name, "是外部表，平台只读取堆表和追加优化表的结构");
                }
                if (!List.of("h", "a", "c").contains(storage)) {
                    throw unsupported(schema, name, "的存储方式（relstorage=" + storage + "）不是堆表、追加优化行存或列存");
                }
                if (parent != null) {
                    throw unsupported(schema, name, "是分区表 " + parent + " 的子分区，结构由根表的建表语句给出，请选择分区根表");
                }
                if (inherits) {
                    throw unsupported(schema, name, "通过 INHERITS 继承自其他表，无法用单独一条建表语句表达");
                }
                if (!"p".equals(persistence) && !"u".equals(persistence)) {
                    throw unsupported(schema, name, "是临时表（relpersistence=" + persistence + "）");
                }
                if (oid < 1 || quotedSchema == null || quotedName == null) {
                    throw unsupported(schema, name, "的系统目录记录不完整");
                }
                return new Relation(oid, storage, persistence, oids, options, tablespace, distribution, partitionRoot,
                        quotedSchema, quotedName);
            }
        }
    }

    /**
     * 读取字段定义。标识列（attidentity）和生成列（attgenerated）是 PostgreSQL 10、12 才有的，这一代按没有处理。
     */
    private static List<String> columns(Connection connection, long oid, String schema, String name, int timeout)
            throws SQLException {
        String query = "SELECT a.attname,pg_catalog.format_type(a.atttypid,a.atttypmod),a.attnotnull,"
                + "pg_catalog.pg_get_expr(d.adbin,d.adrelid),e.attoptions,"
                + "CASE WHEN a.attcollation<>t.typcollation THEN (SELECT pg_catalog.quote_ident(cn.nspname)||'.'||pg_catalog.quote_ident(co.collname) "
                + "FROM pg_catalog.pg_collation co JOIN pg_catalog.pg_namespace cn ON cn.oid=co.collnamespace WHERE co.oid=a.attcollation) END "
                + "FROM pg_catalog.pg_attribute a JOIN pg_catalog.pg_type t ON t.oid=a.atttypid "
                + "LEFT JOIN pg_catalog.pg_attrdef d ON d.adrelid=a.attrelid AND d.adnum=a.attnum "
                + "LEFT JOIN pg_catalog.pg_attribute_encoding e ON e.attrelid=a.attrelid AND e.attnum=a.attnum "
                + "WHERE a.attrelid=? AND a.attnum>0 AND NOT a.attisdropped ORDER BY a.attnum";
        var result = new ArrayList<String>();
        try (var statement = connection.prepareStatement(query)) {
            statement.setQueryTimeout(timeout);
            statement.setLong(1, oid);
            try (var rows = statement.executeQuery()) {
                while (rows.next()) {
                    if (result.size() >= MAX_COLUMNS) {
                        throw unsupported(schema, name, "的字段数超过 " + MAX_COLUMNS);
                    }
                    String column = rows.getString(1);
                    String type = rows.getString(2);
                    if (column == null || type == null || type.isBlank()) {
                        throw unsupported(schema, name, "有字段取不到名称或类型");
                    }
                    var sql = new StringBuilder(GreenplumNativeTables.quote(column)).append(' ').append(type);
                    boolean notNull = rows.getBoolean(3);
                    String defaultSql = rows.getString(4);
                    var encoding = options(rows.getArray(5), schema, name);
                    String collation = rows.getString(6);
                    if (collation != null) {
                        sql.append(" COLLATE ").append(collation);
                    }
                    if (defaultSql != null) {
                        sql.append(" DEFAULT ").append(defaultSql);
                    }
                    if (notNull) {
                        sql.append(" NOT NULL");
                    }
                    if (!encoding.isEmpty()) {
                        sql.append(" ENCODING (").append(String.join(", ", encoding)).append(')');
                    }
                    result.add(sql.toString());
                }
            }
        }
        return result;
    }

    /**
     * 读取约束：已校验的约束写进建表语句，未校验（NOT VALID）的只能用 ALTER TABLE 追加，作为单独语句返回。
     */
    private static List<String> constraints(Connection connection, long oid, String target, List<String> body,
            String schema, String name, int timeout) throws SQLException {
        var deferred = new ArrayList<String>();
        int count = 0;
        try (var statement = connection.prepareStatement(
                "SELECT conname,convalidated,pg_catalog.pg_get_constraintdef(oid) FROM pg_catalog.pg_constraint WHERE conrelid=? "
                        + "ORDER BY CASE contype WHEN 'p' THEN 0 WHEN 'u' THEN 1 WHEN 'c' THEN 2 ELSE 3 END,conname")) {
            statement.setQueryTimeout(timeout);
            statement.setLong(1, oid);
            try (var rows = statement.executeQuery()) {
                while (rows.next()) {
                    if (++count > MAX_ITEMS) {
                        throw unsupported(schema, name, "的约束数超过 " + MAX_ITEMS);
                    }
                    String constraint = rows.getString(1);
                    boolean validated = rows.getBoolean(2);
                    String definition = rows.getString(3);
                    if (constraint == null || definition == null || definition.isBlank()) {
                        throw unsupported(schema, name, "有约束取不到定义");
                    }
                    String sql = "CONSTRAINT " + GreenplumNativeTables.quote(constraint) + ' ' + definition.strip();
                    if (validated) {
                        body.add(sql);
                    } else {
                        deferred.add("ALTER TABLE " + target + " ADD " + sql);
                    }
                }
            }
        }
        return deferred;
    }

    /**
     * 追加分区子句，返回子分区模板语句（没有模板时为 {@code null}）。
     *
     * <p>分区子句取 {@code pg_get_partition_def(oid, true, true)}，逐个列出子分区及其表名和存储参数。
     * 根表语句表达不了的两种子分区差异（外部表分区、索引与根表不一致）记为说明。</p>
     */
    private static String partitions(Connection connection, Relation relation, String target, StringBuilder create,
            List<String> notes, String schema, String name, int timeout) throws SQLException {
        String children = "FROM pg_catalog.pg_partition_rule r JOIN pg_catalog.pg_partition p ON p.oid=r.paroid "
                + "JOIN pg_catalog.pg_class k ON k.oid=r.parchildrelid "
                + "WHERE p.parrelid=CAST(? AS pg_catalog.oid) AND NOT p.paristemplate";
        String query = "SELECT pg_catalog.pg_get_partition_def(CAST(? AS pg_catalog.oid),true,true),"
                + "pg_catalog.pg_get_partition_template_def(CAST(? AS pg_catalog.oid),true,true),"
                + "(SELECT count(*) " + children + " AND k.relstorage='x'),"
                + "(SELECT count(*) " + children + " AND (SELECT count(*) FROM pg_catalog.pg_index i WHERE i.indrelid=k.oid)"
                + "<>(SELECT count(*) FROM pg_catalog.pg_index i WHERE i.indrelid=CAST(? AS pg_catalog.oid)))";
        try (var statement = connection.prepareStatement(query)) {
            statement.setQueryTimeout(timeout);
            for (int index = 1; index <= 5; index++) {
                statement.setLong(index, relation.oid());
            }
            try (var rows = statement.executeQuery()) {
                if (!rows.next()) {
                    throw unsupported(schema, name, "的分区定义读不到");
                }
                String definition = rows.getString(1);
                String template = rows.getString(2);
                long external = rows.getLong(3);
                long indexDrift = rows.getLong(4);
                if (definition == null || !definition.stripLeading().startsWith("PARTITION BY")) {
                    throw unsupported(schema, name, "是分区根表，但服务端没有给出分区定义");
                }
                create.append('\n').append(definition.strip());
                if (external > 0) {
                    notes.add("有 " + external + " 个子分区是外部表，外部表的定义不在上面的语句里");
                }
                if (indexDrift > 0) {
                    notes.add("有 " + indexDrift + " 个子分区的索引数量与根表不一致，上面的语句只包含根表上的索引");
                }
                return template == null || template.isBlank() ? null
                        : qualifyTemplate(template, relation, target, schema, name);
            }
        }
    }

    /**
     * 服务端给出的子分区模板语句（{@code ALTER TABLE 表名 ...}）是否带模式名取决于会话的 search_path，
     * 这里只把每条语句开头的表名统一成带引号的全名，语句其余部分不动。
     */
    private static String qualifyTemplate(String template, Relation relation, String target, String schema,
            String name) {
        String qualified = "ALTER TABLE " + relation.quotedSchema() + "." + relation.quotedName() + " ";
        String bare = "ALTER TABLE " + relation.quotedName() + " ";
        var result = new StringBuilder();
        int copied = 0;
        var starts = TEMPLATE_STATEMENT.matcher(template);
        while (starts.find()) {
            String prefix = template.startsWith(qualified, starts.start()) ? qualified
                    : template.startsWith(bare, starts.start()) ? bare : null;
            if (prefix == null) {
                throw unsupported(schema, name, "的子分区模板语句格式无法识别");
            }
            result.append(template, copied, starts.start()).append("ALTER TABLE ").append(target).append(' ');
            copied = starts.start() + prefix.length();
        }
        if (copied == 0) {
            throw unsupported(schema, name, "的子分区模板语句格式无法识别");
        }
        return trim(result.append(template.substring(copied)).toString());
    }

    /**
     * 读取表上独立创建的索引（约束自带的索引已由约束表达）、规则和触发器的定义。
     */
    private static List<String> dependents(Connection connection, long oid, String schema, String name, int timeout)
            throws SQLException {
        String query = "SELECT 1,x.relname,pg_catalog.pg_get_indexdef(i.indexrelid) FROM pg_catalog.pg_index i "
                + "JOIN pg_catalog.pg_class x ON x.oid=i.indexrelid WHERE i.indrelid=? "
                + "AND NOT EXISTS(SELECT 1 FROM pg_catalog.pg_constraint k WHERE k.conindid=i.indexrelid) "
                + "UNION ALL SELECT 2,r.rulename,pg_catalog.pg_get_ruledef(r.oid) FROM pg_catalog.pg_rewrite r "
                + "WHERE r.ev_class=? AND r.rulename<>'_RETURN' "
                + "UNION ALL SELECT 3,t.tgname,pg_catalog.pg_get_triggerdef(t.oid) FROM pg_catalog.pg_trigger t "
                + "WHERE t.tgrelid=? AND NOT t.tgisinternal ORDER BY 1,2";
        var result = new ArrayList<String>();
        try (var statement = connection.prepareStatement(query)) {
            statement.setQueryTimeout(timeout);
            statement.setLong(1, oid);
            statement.setLong(2, oid);
            statement.setLong(3, oid);
            try (var rows = statement.executeQuery()) {
                while (rows.next()) {
                    if (result.size() >= MAX_ITEMS) {
                        throw unsupported(schema, name, "的索引、规则和触发器总数超过 " + MAX_ITEMS);
                    }
                    String definition = rows.getString(3);
                    if (definition == null || definition.isBlank()) {
                        throw unsupported(schema, name, "有索引、规则或触发器（" + rows.getString(2) + "）取不到定义");
                    }
                    result.add(trim(definition));
                }
            }
        }
        return result;
    }

    /**
     * 存储参数和列编码按目录里的 {@code 键=值} 原样渲染；出现无法原样书写的取值时拒绝。
     */
    private static List<String> options(Array array, String schema, String name) throws SQLException {
        if (array == null) {
            return List.of();
        }
        try {
            var result = new ArrayList<String>();
            for (Object option : (Object[]) array.getArray()) {
                String text = String.valueOf(option);
                if (!OPTION.matcher(text).matches()) {
                    throw unsupported(schema, name, "的存储参数无法原样渲染");
                }
                result.add(text);
            }
            return List.copyOf(result);
        } finally {
            array.free();
        }
    }

    /**
     * 去掉服务端反解析结果末尾的空白和分号，语句之间统一由调用方加分号。
     */
    private static String trim(String sql) {
        String text = sql.strip();
        while (text.endsWith(";")) {
            text = text.substring(0, text.length() - 1).stripTrailing();
        }
        return text;
    }

    /**
     * 构造带表名和具体原因的拒绝；用 {@link IllegalStateException}，避免被调用方当成「表不存在」。
     */
    private static IllegalStateException unsupported(String schema, String name, String reason) {
        return new IllegalStateException("Greenplum 6 的表 " + schema + "." + name + " " + reason);
    }
}
