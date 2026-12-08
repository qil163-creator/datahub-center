import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Base64;

/** Worker 内部 JDBC 桥接，复用 SeaTunnel 安装目录的驱动和连接绑定。 */
public final class TargetTableJdbc {
    private static String read(BufferedReader input) throws Exception {
        return new String(Base64.getDecoder().decode(input.readLine()), StandardCharsets.UTF_8);
    }

    private static String encoded(String value) {
        return value == null ? "-" : Base64.getEncoder().encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }

    private static PreparedStatement lookup(Connection db, String sql, String schema, String table) throws SQLException {
        PreparedStatement query = db.prepareStatement(sql);
        query.setString(1, schema);
        query.setString(2, table);
        return query;
    }

    public static void main(String[] args) {
        try (BufferedReader input = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.US_ASCII))) {
            String product = read(input), url = read(input), user = read(input), password = read(input);
            String schema = read(input), table = read(input), ddl = read(input);
            boolean clickhouse = product.equals("CLICKHOUSE");
            Class.forName(clickhouse ? "com.clickhouse.jdbc.ClickHouseDriver" : "com.mysql.cj.jdbc.Driver");
            DriverManager.setLoginTimeout(15);
            try (Connection db = DriverManager.getConnection(url, user, password)) {
                String objects = clickhouse ? "SELECT name FROM system.tables WHERE database=? AND name=?"
                        : "SELECT TABLE_NAME FROM information_schema.tables WHERE TABLE_SCHEMA=? AND TABLE_NAME=?";
                boolean exists;
                try (PreparedStatement query = lookup(db, objects, schema, table); ResultSet rows = query.executeQuery()) {
                    exists = rows.next();
                    if (exists && (!table.equals(rows.getString(1)) || rows.next())) {
                        throw new SQLException("目录名称不唯一");
                    }
                }
                if (!exists) {
                    try (Statement create = db.createStatement()) {
                        create.execute(ddl);
                    }
                }
                // 即使 CREATE IF NOT EXISTS 在并发创建后成功返回，也只信任此刻的实际目录。
                if (clickhouse) {
                    String sql = "SELECT engine,partition_key,sorting_key FROM system.tables WHERE database=? AND name=?";
                    try (PreparedStatement query = lookup(db, sql, schema, table); ResultSet rows = query.executeQuery()) {
                        if (!rows.next()) throw new SQLException("缺少表结构");
                        System.out.println("LAYOUT\t" + encoded(rows.getString(1)) + "\t" + encoded(rows.getString(2))
                                + "\t" + encoded(rows.getString(3)));
                    }
                } else {
                    if (!schema.matches("[A-Za-z_][A-Za-z0-9_]{0,62}") || !table.matches("[A-Za-z_][A-Za-z0-9_]{0,62}")) {
                        throw new SQLException("库表名无效");
                    }
                    try (Statement query = db.createStatement();
                         ResultSet rows = query.executeQuery("SHOW CREATE TABLE `" + schema + "`.`" + table + "`")) {
                        if (!rows.next()) throw new SQLException("缺少表结构");
                        System.out.println("LAYOUT\t" + encoded(rows.getString(2)));
                    }
                }
                String sql = clickhouse
                        ? "SELECT name,type,'',default_kind,default_expression FROM system.columns WHERE database=? AND table=? ORDER BY position"
                        : "SELECT COLUMN_NAME,COLUMN_TYPE,IS_NULLABLE,EXTRA,COLUMN_DEFAULT FROM information_schema.columns WHERE TABLE_SCHEMA=? AND TABLE_NAME=? ORDER BY ORDINAL_POSITION";
                try (PreparedStatement query = lookup(db, sql, schema, table); ResultSet rows = query.executeQuery()) {
                    for (int count = 0; rows.next(); count++) {
                        if (count >= 1600) throw new SQLException("列数超限");
                        System.out.println("COL\t" + encoded(rows.getString(1)) + "\t" + encoded(rows.getString(2))
                                + "\t" + encoded(rows.getString(3)) + "\t" + encoded(rows.getString(4))
                                + "\t" + encoded(rows.getString(5)));
                    }
                }
            }
        } catch (Exception failure) {
            // 驱动异常可能携带 URL 和连接信息，仅以退出码向受管入口报告。
            System.exit(1);
        }
    }
}
