package cn.iocoder.yudao.framework.dbswitch.core.database;

import cn.iocoder.yudao.framework.dbswitch.core.database.impl.DatabaseDmImpl;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.Statement;
import java.sql.Types;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 表字段是否可空的查询契约。实库现象（DM8、DmJdbcDriver18 8.1.3.140）：探测语句包一层子查询后，驱动把显式
 * NOT NULL 的主键列也报成可空；不包子查询的零行查询报告正确。这里用模拟的驱动固定这个取值来源，不代表实库验证。
 */
class DmTableNullabilityTest {

    @Test
    void tableColumnsTakeNullabilityFromTheUnwrappedProbe() throws Exception {
        var connection = connection(rows("ID", "NAME"), rows("ID", "NAME"));

        var columns = new DatabaseDmImpl().queryTableColumnMetaOnly(connection, "APP", "ORDERS");

        assertEquals(2, columns.size());
        assertFalse(columns.get(0).isNullable());
        assertTrue(columns.get(1).isNullable());
    }

    @Test
    void commentedColumnsAreCorrectedTheSameWay() throws Exception {
        var connection = connection(rows("ID", "NAME"), rows("ID", "NAME"));
        when(connection.getMetaData().getColumns(any(), any(), any(), any())).thenReturn(mock(ResultSet.class));

        var columns = new DatabaseDmImpl().queryTableColumnMeta(connection, "APP", "ORDERS");

        assertFalse(columns.get(0).isNullable());
        assertTrue(columns.get(1).isNullable());
    }

    @Test
    void differingColumnsBetweenTheTwoProbesAreNotGuessed() throws Exception {
        var connection = connection(rows("ID", "NAME"), rows("ID", "RENAMED"));

        assertThrows(IllegalStateException.class,
                () -> new DatabaseDmImpl().queryTableColumnMetaOnly(connection, "APP", "ORDERS"));
    }

    /** 包了子查询的探测把每一列都报成可空；直接查询只有第一列非空。 */
    private static Connection connection(ResultSet wrapped, ResultSet direct) throws Exception {
        var connection = mock(Connection.class);
        var driver = mock(DatabaseMetaData.class);
        when(connection.getMetaData()).thenReturn(driver);
        when(driver.getDriverVersion()).thenReturn("8.1.3.140");
        var statement = mock(Statement.class);
        when(connection.createStatement()).thenReturn(statement);
        var wrappedMeta = wrapped.getMetaData();
        when(wrappedMeta.isNullable(1)).thenReturn(ResultSetMetaData.columnNullable);
        when(wrappedMeta.isNullable(2)).thenReturn(ResultSetMetaData.columnNullable);
        var directMeta = direct.getMetaData();
        when(directMeta.isNullable(1)).thenReturn(ResultSetMetaData.columnNoNulls);
        when(directMeta.isNullable(2)).thenReturn(ResultSetMetaData.columnNullable);
        when(statement.executeQuery(contains("ROWNUM<=1"))).thenReturn(wrapped);
        when(statement.executeQuery(argThat(sql -> sql != null && !sql.contains("ROWNUM")))).thenReturn(direct);
        return connection;
    }

    private static ResultSet rows(String first, String second) throws Exception {
        var rows = mock(ResultSet.class);
        var meta = mock(ResultSetMetaData.class);
        when(rows.getMetaData()).thenReturn(meta);
        when(meta.getColumnCount()).thenReturn(2);
        when(meta.getColumnLabel(1)).thenReturn(first);
        when(meta.getColumnLabel(2)).thenReturn(second);
        when(meta.getColumnType(1)).thenReturn(Types.BIGINT);
        when(meta.getColumnType(2)).thenReturn(Types.VARCHAR);
        when(meta.getColumnTypeName(1)).thenReturn("BIGINT");
        when(meta.getColumnTypeName(2)).thenReturn("VARCHAR");
        when(meta.getColumnClassName(1)).thenReturn(Long.class.getName());
        when(meta.getColumnClassName(2)).thenReturn(String.class.getName());
        return rows;
    }
}
