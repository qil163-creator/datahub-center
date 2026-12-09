package cn.iocoder.yudao.framework.dbswitch.product.greenplum;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

/**
 * 按 SQL 片段回放目录行的假连接，只用来核对「发了哪些目录查询、拿到这些行会渲染成什么」，不代表实库验证。
 *
 * <p>没有登记的查询一律报错，所以用例能发现多发或发错的目录查询。</p>
 */
final class ScriptedCatalog {

    private record Rule(String fragment, List<Object[]> rows, SQLException failure) {

    }

    private final List<Rule> rules = new ArrayList<>();

    private final List<String> issued = new ArrayList<>();

    ScriptedCatalog on(String fragment, Object[]... rows) {
        rules.add(new Rule(fragment, List.of(rows), null));
        return this;
    }

    ScriptedCatalog fail(String fragment, SQLException failure) {
        rules.add(new Rule(fragment, List.of(), failure));
        return this;
    }

    static Object[] row(Object... values) {
        return values;
    }

    /** 已发出的全部 SQL，按先后顺序。 */
    List<String> issued() {
        return List.copyOf(issued);
    }

    Connection connection() {
        return proxy(Connection.class, (proxy, method, args) -> switch (method.getName()) {
            case "createStatement" -> statement(Statement.class, null);
            case "prepareStatement" -> statement(PreparedStatement.class, (String) args[0]);
            case "close" -> null;
            default -> throw new UnsupportedOperationException(method.getName());
        });
    }

    private <T extends Statement> T statement(Class<T> type, String prepared) {
        return proxy(type, (proxy, method, args) -> switch (method.getName()) {
            case "executeQuery" -> rows(prepared != null ? prepared : (String) args[0]);
            case "setQueryTimeout", "setString", "setLong", "setInt", "setMaxRows", "close" -> null;
            default -> throw new UnsupportedOperationException(method.getName());
        });
    }

    private ResultSet rows(String sql) throws SQLException {
        issued.add(sql);
        Rule rule = rules.stream().filter(item -> sql.contains(item.fragment())).findFirst()
                .orElseThrow(() -> new AssertionError("没有登记的目录查询：" + sql));
        if (rule.failure() != null) {
            throw rule.failure();
        }
        int[] cursor = {-1};
        boolean[] wasNull = {false};
        return proxy(ResultSet.class, (proxy, method, args) -> {
            switch (method.getName()) {
                case "next":
                    return ++cursor[0] < rule.rows().size();
                case "close":
                    return null;
                case "wasNull":
                    return wasNull[0];
                default:
                    break;
            }
            Object value = rule.rows().get(cursor[0])[(Integer) args[0] - 1];
            wasNull[0] = value == null;
            return switch (method.getName()) {
                case "getString" -> value == null ? null : value.toString();
                case "getLong" -> value == null ? 0L : ((Number) value).longValue();
                case "getInt" -> value == null ? 0 : ((Number) value).intValue();
                case "getBoolean" -> value != null && (Boolean) value;
                case "getArray" -> value == null ? null : array((Object[]) value);
                default -> throw new UnsupportedOperationException(method.getName());
            };
        });
    }

    private static Array array(Object[] values) {
        return proxy(Array.class, (proxy, method, args) -> switch (method.getName()) {
            case "getArray" -> values;
            case "free" -> null;
            default -> throw new UnsupportedOperationException(method.getName());
        });
    }

    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(ScriptedCatalog.class.getClassLoader(), new Class<?>[]{type}, handler));
    }
}
