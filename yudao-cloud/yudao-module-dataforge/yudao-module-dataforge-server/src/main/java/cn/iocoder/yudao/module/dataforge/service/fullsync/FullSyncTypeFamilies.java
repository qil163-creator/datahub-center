package cn.iocoder.yudao.module.dataforge.service.fullsync;

import cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum;
import cn.iocoder.yudao.module.dataforge.controller.admin.database.vo.DatabaseTableColumnRespVO;

import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.CLICKHOUSE;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.DB2;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.DM;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.DORIS;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.GBASE8A;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.GREENPLUM;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.HIGHGO;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.HIVE;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.INFLUXDB3;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.KINGBASE;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.MARIADB;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.MYSQL;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.OCEANBASE;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.OPENGAUSS;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.ORACLE;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.OSCAR;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.POSTGRESQL;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.SQLITE3;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.SQLSERVER;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.SQLSERVER2000;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.STARROCKS;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.SYBASE;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.TDENGINE;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.TIDB;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.UXDB;

/**
 * 按数据库产品把列类型归一为“种类 + 容量”，核对一列能否无损写入另一种产品的列。
 *
 * <p>每种产品只登记语义明确的常用标量类型：定宽整数、定点小数、IEEE 浮点、字符、日期、不带时区的时间戳和布尔。
 * 未登记的类型、从元数据取不到长度或精度的列一律视为不兼容。规则依据各产品的类型文档整理，尚未逐一在
 * 真实库核对；PostgreSQL、MySQL、MariaDB 之间以及它们写入 Doris 的规则由
 * {@link FullSyncColumnCompatibility} 按产品逐条维护。</p>
 */
final class FullSyncTypeFamilies {

    private enum Category { INTEGER, DECIMAL, FLOAT, STRING, DATE, TIMESTAMP, BOOLEAN, SAME_ONLY }

    /** 字符列长度的计量单位。BYTES 也用于元数据无法区分按字节还是按字符计长的产品，按最不利情况估算。 */
    private enum Unit {
        CHARS(1), UTF16(2), BYTES(4);

        private final int perCharacter;

        Unit(int perCharacter) {
            this.perCharacter = perCharacter;
        }
    }

    /**
     * 一个类型名的登记项。
     *
     * @param size        整数、浮点的位数；字符类型的固定上限，0 表示取元数据长度，-1 表示不限长度
     * @param sourceScale 时间戳作为来源时的小数秒位数，-1 表示取元数据
     * @param targetScale 时间戳作为目标时能保存的小数秒位数，-1 表示取元数据
     * @param tag         只允许同产品同定义的类型的归一名称
     */
    private record Spec(Category category, int size, Unit unit, int sourceScale, int targetScale, String tag) {
    }

    /** 核对时使用的种类与容量：整数和浮点为位数，小数为精度，字符为字符数上限。 */
    private record Kind(Category category, long size, int scale) {
    }

    private static final long UNBOUNDED = Long.MAX_VALUE;

    private static Spec integer(int bits) {
        return new Spec(Category.INTEGER, bits, null, 0, 0, null);
    }

    private static Spec decimal() {
        return new Spec(Category.DECIMAL, 0, null, 0, 0, null);
    }

    private static Spec real(int bits) {
        return new Spec(Category.FLOAT, bits, null, 0, 0, null);
    }

    private static Spec text(Unit unit) {
        return new Spec(Category.STRING, 0, unit, 0, 0, null);
    }

    private static Spec text(Unit unit, int limit) {
        return new Spec(Category.STRING, limit, unit, 0, 0, null);
    }

    private static Spec unbounded() {
        return new Spec(Category.STRING, -1, Unit.CHARS, 0, 0, null);
    }

    private static Spec date() {
        return new Spec(Category.DATE, 0, null, 0, 0, null);
    }

    private static Spec timestamp() {
        return new Spec(Category.TIMESTAMP, 0, null, -1, -1, null);
    }

    private static Spec timestamp(int sourceScale, int targetScale) {
        return new Spec(Category.TIMESTAMP, 0, null, sourceScale, targetScale, null);
    }

    private static Spec bool() {
        return new Spec(Category.BOOLEAN, 0, null, 0, 0, null);
    }

    private static Spec sameOnly(String tag) {
        return new Spec(Category.SAME_ONLY, 0, null, 0, 0, tag);
    }

    private static Map<String, Spec> types(Object... entries) {
        var result = new HashMap<String, Spec>();
        for (int index = 0; index < entries.length; index += 2) {
            for (String name : ((String) entries[index]).split("\\|")) {
                result.put(name, (Spec) entries[index + 1]);
            }
        }
        return Map.copyOf(result);
    }

    /** PostgreSQL 及保持其类型语义的产品：VARCHAR 按字符计长，DATE 只含日期。 */
    private static final Map<String, Spec> POSTGRES = postgres(Unit.CHARS, date());

    /**
     * openGauss、人大金仓有 Oracle 兼容模式：VARCHAR 可能按字节计长，DATE 可能带时间。
     * 字符长度按字节估算，DATE 只允许同产品同定义。
     */
    private static final Map<String, Spec> POSTGRES_COMPATIBLE = postgres(Unit.BYTES, sameOnly("DATE"));

    private static Map<String, Spec> postgres(Unit varchar, Spec date) {
        return types("INT2|SMALLINT|SMALLSERIAL|SERIAL2", integer(16),
                "INT4|INT|INTEGER|SERIAL|SERIAL4", integer(32),
                "INT8|BIGINT|BIGSERIAL|SERIAL8", integer(64),
                "NUMERIC|DECIMAL", decimal(), "FLOAT4|REAL", real(32), "FLOAT8|DOUBLE PRECISION", real(64),
                "VARCHAR|CHARACTER VARYING", text(varchar), "TEXT", unbounded(),
                "DATE", date, "TIMESTAMP|TIMESTAMP WITHOUT TIME ZONE", timestamp(),
                "BOOL|BOOLEAN", bool(),
                "BPCHAR|CHAR|CHARACTER", sameOnly("CHAR"),
                "TIMESTAMPTZ|TIMESTAMP WITH TIME ZONE", sameOnly("TIMESTAMPTZ"));
    }

    /** MySQL 及兼容其类型的产品。TINYINT、BIT 会被驱动按布尔值读取，TIMESTAMP 随会话时区变化，均不跨产品。 */
    private static final Map<String, Spec> MYSQL_LIKE = types("SMALLINT", integer(16), "MEDIUMINT", integer(24),
            "INT|INTEGER", integer(32), "BIGINT", integer(64), "DECIMAL|NUMERIC", decimal(),
            "FLOAT", real(32), "DOUBLE|DOUBLE PRECISION", real(64),
            "VARCHAR", text(Unit.CHARS), "TINYTEXT", text(Unit.BYTES, 255), "TEXT", text(Unit.BYTES, 65_535),
            "MEDIUMTEXT", text(Unit.BYTES, 16_777_215), "LONGTEXT", unbounded(),
            "DATE", date(), "DATETIME", timestamp(),
            "CHAR", sameOnly("CHAR"), "TIMESTAMP", sameOnly("TIMESTAMP"));

    /** Doris、StarRocks：VARCHAR 按 UTF-8 字节计长，STRING 在元数据中也显示为 TEXT。 */
    private static final Map<String, Spec> DORIS_LIKE = types("SMALLINT", integer(16), "INT|INTEGER", integer(32),
            "BIGINT", integer(64), "DECIMAL|DECIMALV3", decimal(), "FLOAT", real(32), "DOUBLE", real(64),
            "VARCHAR", text(Unit.BYTES), "STRING|TEXT", unbounded(),
            "DATE|DATEV2", date(), "DATETIME|DATETIMEV2", timestamp(), "BOOLEAN", bool(),
            "CHAR", sameOnly("CHAR"), "TINYINT", sameOnly("TINYINT"), "LARGEINT", sameOnly("LARGEINT"));

    /** Oracle 的 DATE 精确到秒并带时间；VARCHAR2 的长度可能按字节也可能按字符，元数据无法区分。 */
    private static final Map<String, Spec> ORACLE_TYPES = types("NUMBER", decimal(),
            "VARCHAR2|NVARCHAR2|VARCHAR", text(Unit.BYTES), "CLOB|NCLOB", unbounded(),
            "DATE", timestamp(0, 0), "TIMESTAMP", timestamp(),
            "BINARY_FLOAT", real(32), "BINARY_DOUBLE", real(64),
            "CHAR", sameOnly("CHAR"), "NCHAR", sameOnly("NCHAR"));

    /** 达梦的 DATE 在 Oracle 兼容模式下带时间，只允许同产品同定义。 */
    private static final Map<String, Spec> DM_TYPES = types("TINYINT", integer(8), "SMALLINT", integer(16),
            "INT|INTEGER", integer(32), "BIGINT", integer(64), "DEC|DECIMAL|NUMERIC|NUMBER", decimal(),
            "REAL", real(32), "DOUBLE|DOUBLE PRECISION", real(64),
            "VARCHAR|VARCHAR2", text(Unit.BYTES), "TEXT|CLOB|LONGVARCHAR", unbounded(),
            "DATETIME|TIMESTAMP", timestamp(),
            "DATE", sameOnly("DATE"), "CHAR|CHARACTER", sameOnly("CHAR"));

    private static final Map<String, Spec> OSCAR_TYPES = types("INT2|SMALLINT", integer(16),
            "INT4|INT|INTEGER", integer(32), "INT8|BIGINT", integer(64), "NUMERIC|DECIMAL", decimal(),
            "FLOAT4|REAL", real(32), "FLOAT8|DOUBLE PRECISION", real(64),
            "VARCHAR|VARCHAR2", text(Unit.BYTES), "TEXT|CLOB", unbounded(), "TIMESTAMP", timestamp(),
            "DATE", sameOnly("DATE"), "CHAR|BPCHAR", sameOnly("CHAR"));

    /**
     * SQL Server、Sybase。DATETIME 的精度约为 3.33 毫秒：读出最多 3 位小数秒，写入时只有整秒不会被取整。
     * TINYINT 无符号、BIT 的布尔语义尚未核对，只允许同产品同定义。
     */
    private static final Map<String, Spec> SQLSERVER_LIKE = types("SMALLINT", integer(16), "INT", integer(32),
            "BIGINT", integer(64), "DECIMAL|NUMERIC", decimal(), "REAL", real(32), "FLOAT", real(64),
            "VARCHAR", text(Unit.BYTES), "NVARCHAR", text(Unit.UTF16), "TEXT|NTEXT", unbounded(),
            "DATE", date(), "DATETIME2", timestamp(), "DATETIME", timestamp(3, 0),
            "CHAR", sameOnly("CHAR"), "NCHAR", sameOnly("NCHAR"), "TINYINT", sameOnly("TINYINT"),
            "BIT", sameOnly("BIT"), "SMALLDATETIME", sameOnly("SMALLDATETIME"));

    private static final Map<String, Spec> DB2_TYPES = types("SMALLINT", integer(16), "INTEGER|INT", integer(32),
            "BIGINT", integer(64), "DECIMAL|NUMERIC", decimal(), "REAL", real(32), "DOUBLE", real(64),
            "VARCHAR|CLOB", text(Unit.BYTES), "DATE", date(), "TIMESTAMP", timestamp(),
            "CHAR|CHARACTER", sameOnly("CHAR"));

    /** ClickHouse 的日期和时间类型取值范围窄且越界时静默截断，DateTime 还随时区变化，只允许同产品同定义。 */
    private static final Map<String, Spec> CLICKHOUSE_TYPES = types("INT8", integer(8), "INT16", integer(16),
            "INT32", integer(32), "INT64", integer(64), "DECIMAL", decimal(),
            "FLOAT32", real(32), "FLOAT64", real(64), "STRING", unbounded(),
            "DATE", sameOnly("DATE"), "DATE32", sameOnly("DATE32"), "DATETIME", sameOnly("DATETIME"),
            "DATETIME64", sameOnly("DATETIME64"), "BOOL", sameOnly("BOOL"),
            "UINT8", sameOnly("UINT8"), "UINT16", sameOnly("UINT16"), "UINT32", sameOnly("UINT32"),
            "UINT64", sameOnly("UINT64"), "FIXEDSTRING", sameOnly("FIXEDSTRING"));

    /** Hive 只作为来源；TIMESTAMP 精确到纳秒。 */
    private static final Map<String, Spec> HIVE_TYPES = types("TINYINT", integer(8), "SMALLINT", integer(16),
            "INT|INTEGER", integer(32), "BIGINT", integer(64), "DECIMAL", decimal(),
            "FLOAT", real(32), "DOUBLE", real(64), "STRING", unbounded(), "VARCHAR", text(Unit.CHARS),
            "DATE", date(), "TIMESTAMP", timestamp(9, 9), "BOOLEAN", bool());

    /** SQLite 不强制列类型：来源表需自行保证列值与声明一致；NUMERIC、日期类声明没有无损的存储形式。 */
    private static final Map<String, Spec> SQLITE_TYPES = types("INTEGER|INT|BIGINT", integer(64),
            "REAL|DOUBLE", real(64), "TEXT|VARCHAR|NVARCHAR|CLOB", unbounded());

    /** TDengine 只作为来源：时间戳是时刻，按引擎进程的 UTC 时区读出；元数据给不出精度时拒绝。 */
    private static final Map<String, Spec> TDENGINE_TYPES = types("TINYINT", integer(8), "SMALLINT", integer(16),
            "INT", integer(32), "BIGINT", integer(64), "FLOAT", real(32), "DOUBLE", real(64),
            "BINARY|VARCHAR", text(Unit.BYTES), "NCHAR", text(Unit.CHARS), "BOOL", bool(),
            "TIMESTAMP", timestamp());

    /** InfluxDB 3 只作为来源：time 列精确到纳秒，按 UTC 读出。 */
    private static final Map<String, Spec> INFLUX_TYPES = types("BIGINT|INT64", integer(64),
            "DOUBLE|FLOAT64", real(64), "VARCHAR|UTF8|STRING", unbounded(), "BOOLEAN|BOOL", bool(),
            "TIMESTAMP", timestamp(9, 9));

    /** 日期可早于公元 1 年的产品。 */
    private static final Set<ProductTypeEnum> WIDE_CALENDAR =
            EnumSet.of(POSTGRESQL, GREENPLUM, HIGHGO, UXDB, OPENGAUSS, KINGBASE, ORACLE, DM, OSCAR);
    private static final Set<ProductTypeEnum> MYSQL_FAMILY = EnumSet.of(MYSQL, MARIADB, TIDB, OCEANBASE, GBASE8A);
    /**
     * MySQL 系目标在非严格模式下会把越界日期写成零值。MySQL、TiDB 使用的 MySQL Connector/J 实测默认给会话
     * 加严格模式；其余产品的驱动尚未核对，不接受日期范围更大的来源。
     */
    private static final Set<ProductTypeEnum> LENIENT_CALENDAR = EnumSet.of(MARIADB, OCEANBASE, GBASE8A);

    private static final Map<ProductTypeEnum, Map<String, Spec>> FAMILIES = families();

    private FullSyncTypeFamilies() {
    }

    private static Map<ProductTypeEnum, Map<String, Spec>> families() {
        var result = new EnumMap<ProductTypeEnum, Map<String, Spec>>(ProductTypeEnum.class);
        List.of(POSTGRESQL, GREENPLUM, HIGHGO, UXDB).forEach(product -> result.put(product, POSTGRES));
        List.of(OPENGAUSS, KINGBASE).forEach(product -> result.put(product, POSTGRES_COMPATIBLE));
        MYSQL_FAMILY.forEach(product -> result.put(product, MYSQL_LIKE));
        List.of(DORIS, STARROCKS).forEach(product -> result.put(product, DORIS_LIKE));
        List.of(SQLSERVER, SQLSERVER2000, SYBASE).forEach(product -> result.put(product, SQLSERVER_LIKE));
        result.put(ORACLE, ORACLE_TYPES);
        result.put(DM, DM_TYPES);
        result.put(OSCAR, OSCAR_TYPES);
        result.put(DB2, DB2_TYPES);
        result.put(CLICKHOUSE, CLICKHOUSE_TYPES);
        result.put(HIVE, HIVE_TYPES);
        result.put(SQLITE3, SQLITE_TYPES);
        result.put(TDENGINE, TDENGINE_TYPES);
        result.put(INFLUXDB3, INFLUX_TYPES);
        return result;
    }

    /** 是否登记了该产品的类型规则。 */
    static boolean covers(ProductTypeEnum product) {
        return FAMILIES.containsKey(product);
    }

    /**
     * 来源列的值能否原样保存到目标列。
     *
     * @param sourceType 归一后的来源类型名（大写、去掉参数）
     * @param targetType 归一后的目标类型名
     */
    static boolean fits(DatabaseTableColumnRespVO input, DatabaseTableColumnRespVO output,
                        ProductTypeEnum source, ProductTypeEnum target, String sourceType, String targetType) {
        Spec from = FAMILIES.getOrDefault(source, Map.of()).get(sourceType);
        Spec to = FAMILIES.getOrDefault(target, Map.of()).get(targetType);
        if (from == null || to == null) {
            return false;
        }
        boolean sameProduct = source == target;
        if (sameProduct && from.equals(to) && Objects.equals(input.getLength(), output.getLength())
                && Objects.equals(input.getPrecision(), output.getPrecision())
                && Objects.equals(input.getScale(), output.getScale())) {
            return true;
        }
        boolean sameUnit = sameProduct && from.unit() == to.unit();
        Kind in = kind(from, input, false, sameUnit);
        Kind out = kind(to, output, true, sameUnit);
        if (in == null || out == null) {
            return false;
        }
        boolean calendar = in.category() == Category.DATE || in.category() == Category.TIMESTAMP;
        if (calendar && !sameProduct && LENIENT_CALENDAR.contains(target) && WIDE_CALENDAR.contains(source)) {
            return false;
        }
        return switch (in.category()) {
            case INTEGER -> out.category() == Category.INTEGER && out.size() >= in.size()
                    || out.category() == Category.DECIMAL && out.size() - out.scale() >= digits(in.size());
            case DECIMAL -> out.category() == Category.DECIMAL && out.scale() >= in.scale()
                    && out.size() - out.scale() >= in.size() - in.scale()
                    || out.category() == Category.INTEGER && in.scale() == 0 && in.size() < digits(out.size());
            case FLOAT -> out.category() == Category.FLOAT && out.size() >= in.size();
            case STRING -> out.category() == Category.STRING && out.size() >= in.size();
            case DATE -> out.category() == Category.DATE;
            case TIMESTAMP -> out.category() == Category.TIMESTAMP && out.scale() >= in.scale();
            case BOOLEAN -> out.category() == Category.BOOLEAN;
            case SAME_ONLY -> false;
        };
    }

    private static Kind kind(Spec spec, DatabaseTableColumnRespVO column, boolean target, boolean sameUnit) {
        return switch (spec.category()) {
            case INTEGER, FLOAT -> new Kind(spec.category(), spec.size(), 0);
            case DECIMAL -> {
                Integer precision = column.getPrecision();
                Integer scale = column.getScale();
                yield precision == null || scale == null || precision <= 0 || scale < 0 || scale > precision
                        ? null : new Kind(Category.DECIMAL, precision, scale);
            }
            case STRING -> {
                if (spec.size() < 0) {
                    yield new Kind(Category.STRING, UNBOUNDED, 0);
                }
                Integer length = spec.size() > 0 ? Integer.valueOf(spec.size()) : column.getLength();
                if (length == null || length <= 0) {
                    yield null;
                }
                // 来源按“最多这么多个字符”计，目标按“至少能放这么多个字符”计；计量单位不同时取最不利情况。
                yield new Kind(Category.STRING,
                        target && !sameUnit ? length / spec.unit().perCharacter : length, 0);
            }
            case TIMESTAMP -> {
                int fixed = target ? spec.targetScale() : spec.sourceScale();
                Integer scale = fixed >= 0 ? Integer.valueOf(fixed) : column.getScale();
                yield scale == null || scale < 0 ? null : new Kind(Category.TIMESTAMP, 0, scale);
            }
            case DATE, BOOLEAN -> new Kind(spec.category(), 0, 0);
            case SAME_ONLY -> null;
        };
    }

    /** 该位数的有符号整数最多有几位十进制数字。 */
    private static int digits(long bits) {
        return bits <= 8 ? 3 : bits <= 16 ? 5 : bits <= 24 ? 7 : bits <= 32 ? 10 : 19;
    }
}
