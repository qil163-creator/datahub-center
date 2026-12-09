package cn.iocoder.yudao.framework.dbswitch.product.greenplum;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.regex.Pattern;

/**
 * 服务端自己报告的 Greenplum 版本。
 *
 * <p>读表结构按大版本选目录：Greenplum 7 是 PostgreSQL 12 内核，Greenplum 6 是 PostgreSQL 9.4 内核，
 * 两代的系统目录不通用。版本只取 {@code version()} 里的产品版本号，不靠「先查新目录、报错再退回」来试探。</p>
 */
record GreenplumServerVersion(int major, int minor, String label) {

    private static final Pattern PRODUCT = Pattern.compile("\\(Greenplum Database (\\d{1,3})\\.(\\d{1,3})");

    private static final int MAX_LABEL = 80;

    /**
     * 向服务端查询版本；查询失败由调用方统一转成不带连接信息的原因。
     */
    static GreenplumServerVersion read(Connection connection, int timeout) throws SQLException {
        try (var statement = connection.createStatement()) {
            statement.setQueryTimeout(timeout);
            try (var rows = statement.executeQuery("SELECT pg_catalog.version()")) {
                return parse(rows.next() ? rows.getString(1) : null);
            }
        }
    }

    /**
     * 解析 {@code version()} 文本；认不出 Greenplum 版本号时大版本记为 0，由调用方按不支持处理。
     */
    static GreenplumServerVersion parse(String text) {
        if (text == null || text.isBlank()) {
            return new GreenplumServerVersion(0, 0, "未报告版本");
        }
        var matcher = PRODUCT.matcher(text);
        if (matcher.find()) {
            int major = Integer.parseInt(matcher.group(1));
            int minor = Integer.parseInt(matcher.group(2));
            return new GreenplumServerVersion(major, minor, "Greenplum " + major + "." + minor);
        }
        String shown = text.strip().replaceAll("\\s+", " ");
        return new GreenplumServerVersion(0, 0, shown.length() > MAX_LABEL ? shown.substring(0, MAX_LABEL) : shown);
    }
}
