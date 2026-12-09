package cn.iocoder.yudao.datahub.seatunnel;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.DriverPropertyInfo;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.util.HashMap;
import java.util.Map;
import java.util.Properties;
import java.util.logging.Logger;

/**
 * TDengine 来源适配驱动：SeaTunnel 的 Jdbc 来源在执行查询前要从 PreparedStatement 取结果集结构，
 * taos-jdbcdriver 此时返回空（实测 3.10.0）。这里把连接交给官方 WebSocket 驱动，只在它给不出结构时
 * 用同一条查询加 LIMIT 0 取一次；读写数据的路径不经改动。
 */
public final class TdengineSourceDriver implements Driver {

    private static final String DELEGATE = "com.taosdata.jdbc.ws.WebSocketDriver";

    private final Driver delegate;

    public TdengineSourceDriver() throws ReflectiveOperationException {
        ClassLoader loader = Thread.currentThread().getContextClassLoader();
        delegate = (Driver) Class.forName(DELEGATE, true, loader).getDeclaredConstructor().newInstance();
    }

    @Override
    public Connection connect(String url, Properties info) throws SQLException {
        Connection connection = delegate.connect(url, info);
        if (connection == null) {
            return null;
        }
        return (Connection) proxy(Connection.class, (self, method, args) -> {
            Object result = call(connection, method, args);
            if (result instanceof PreparedStatement && method.getName().equals("prepareStatement")) {
                return prepared(connection, (PreparedStatement) result, (String) args[0]);
            }
            return result;
        });
    }

    private static PreparedStatement prepared(Connection connection, PreparedStatement statement, String sql) {
        return (PreparedStatement) proxy(PreparedStatement.class, (self, method, args) -> {
            Object result = call(statement, method, args);
            if (result == null && method.getName().equals("getMetaData")) {
                return describe(connection, sql);
            }
            return result;
        });
    }

    /** 结构在查询关闭后仍要可用，所以逐列取出保存，不持有驱动的对象。 */
    private static ResultSetMetaData describe(Connection connection, String sql) throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery(sql + " LIMIT 0")) {
            ResultSetMetaData source = rows.getMetaData();
            int count = source.getColumnCount();
            Map<String, Object[]> columns = new HashMap<>();
            for (Method method : ResultSetMetaData.class.getMethods()) {
                if (method.getParameterCount() != 1 || method.getParameterTypes()[0] != int.class) {
                    continue;
                }
                Object[] values = new Object[count];
                for (int index = 0; index < count; index++) {
                    try {
                        values[index] = method.invoke(source, index + 1);
                    } catch (InvocationTargetException failure) {
                        values[index] = failure.getCause();
                    } catch (IllegalAccessException failure) {
                        values[index] = new SQLException(failure);
                    }
                }
                columns.put(method.getName(), values);
            }
            return (ResultSetMetaData) proxy(ResultSetMetaData.class, (self, method, args) -> {
                if (method.getName().equals("getColumnCount")) {
                    return count;
                }
                Object[] values = columns.get(method.getName());
                int index = values == null ? 0 : (Integer) args[0];
                if (values == null || index < 1 || index > count) {
                    throw new SQLFeatureNotSupportedException(method.getName());
                }
                if (values[index - 1] instanceof Throwable) {
                    throw (Throwable) values[index - 1];
                }
                return values[index - 1];
            });
        }
    }

    private static Object proxy(Class<?> type, InvocationHandler handler) {
        return Proxy.newProxyInstance(TdengineSourceDriver.class.getClassLoader(), new Class<?>[]{type}, handler);
    }

    private static Object call(Object target, Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException failure) {
            throw failure.getCause();
        }
    }

    @Override
    public boolean acceptsURL(String url) throws SQLException {
        return delegate.acceptsURL(url);
    }

    @Override
    public DriverPropertyInfo[] getPropertyInfo(String url, Properties info) throws SQLException {
        return delegate.getPropertyInfo(url, info);
    }

    @Override
    public int getMajorVersion() {
        return delegate.getMajorVersion();
    }

    @Override
    public int getMinorVersion() {
        return delegate.getMinorVersion();
    }

    @Override
    public boolean jdbcCompliant() {
        return false;
    }

    @Override
    public Logger getParentLogger() throws SQLFeatureNotSupportedException {
        return delegate.getParentLogger();
    }
}
