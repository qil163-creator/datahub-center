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
 * 未登记的类型、从元数据取不到长度或精度的列一律视为不兼容。PostgreSQL、MySQL、MariaDB 之间以及它们写入
 * Doris 的规则由 {@link FullSyncColumnCompatibility} 按产品逐条维护。</p>
 *
 * <p>TiDB、OceanBase、Oracle、SQL Server、达梦、DB2、openGauss、SQLite、ClickHouse、Doris、StarRocks 以及只作为
 * 来源的 Hive、TDengine、InfluxDB 3、Sybase 的规则已在真实库逐列比对，注释里标“实测”的限制都来自比对结果；
 * 其余产品的规则依据类型文档整理，尚未核对。</p>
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

    /** 登记项的附加限制。 */
    private enum Trait {
        /** 经驱动读出的值会失真，不能作为来源，同产品同定义也不行。 */
        NOT_SOURCE,
        /** 经驱动写入的值会失真，不能作为目标，同产品同定义也不行。 */
        NOT_TARGET,
        /** 作为目标只接收同产品同定义的列，作为来源仍按种类和容量核对。 */
        SAME_TARGET,
        /** 只接收同产品的列。 */
        LOCAL_TARGET,
        /** 带时间的类型，可以接收只含日期的来源，存为当日零点。 */
        HOLDS_DATE,
        /** 小数秒位数取元数据位数和显示长度推出的位数中较大的一个。 */
        DISPLAY_SCALE,
        /** 作为目标时须是不带 (M,D) 的浮点定义，见 {@link #plainFloat}。 */
        PLAIN_TARGET
    }

    /**
     * 一个类型名的登记项。
     *
     * @param size        整数、浮点的位数；字符类型的固定上限，0 表示取元数据长度，-1 表示不限长度
     * @param sourceScale 时间戳作为来源时的小数秒位数，-1 表示取元数据
     * @param targetScale 时间戳作为目标时能保存的小数秒位数，-1 表示取元数据
     * @param tag         只允许同产品同定义的类型、作为目标只接收同定义列的类型的归一名称
     */
    private record Spec(Category category, int size, Unit unit, int sourceScale, int targetScale, String tag,
                        Set<Trait> traits) {

        private Spec(Category category, int size, Unit unit, int sourceScale, int targetScale, String tag) {
            this(category, size, unit, sourceScale, targetScale, tag, Set.of());
        }

        private Spec marked(Trait... added) {
            var merged = EnumSet.noneOf(Trait.class);
            merged.addAll(traits);
            merged.addAll(List.of(added));
            return new Spec(category, size, unit, sourceScale, targetScale, tag, Set.copyOf(merged));
        }

        /** 加上 {@link Trait#SAME_TARGET}；name 区分种类相同而取值范围不同的类型，使它们不算同一定义。 */
        private Spec sameTarget(String name) {
            return new Spec(category, size, unit, sourceScale, targetScale, name, traits).marked(Trait.SAME_TARGET);
        }

        private boolean is(Trait trait) {
            return traits.contains(trait);
        }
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
     * 人大金仓有 Oracle 兼容模式：VARCHAR 可能按字节计长，DATE 可能带时间，尚未在真实库上核对。
     * 字符长度按字节估算，DATE 只允许同产品同定义。
     */
    private static final Map<String, Spec> POSTGRES_COMPATIBLE = postgres(Unit.BYTES, sameOnly("DATE"));

    /**
     * openGauss，以下为 5.0.3 实测。Oracle 兼容库（DBCOMPATIBILITY 'A'）里建的 DATE 列在字典和元数据里是
     * TIMESTAMP(0)，所以元数据显示为 DATE 的列只含日期。Oracle 兼容库的 VARCHAR 按字节计长，PostgreSQL 兼容库
     * 按字符，元数据无法区分，按字节核对。
     */
    private static final Map<String, Spec> OPENGAUSS_TYPES = postgres(Unit.BYTES, date());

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

    /**
     * MySQL 及兼容其类型的产品。TINYINT、BIT 会被驱动按布尔值读取，TIMESTAMP 随会话时区变化，均不跨产品。
     * FLOAT 库内值精确，但经驱动读出只有约 6 位有效数字（实测 MySQL 8.0、MariaDB 11.4、OceanBase 4.4；
     * TiDB 8.5 的极小值也失真），只作为目标。DATETIME 的小数秒位数同时参考显示长度：DB Switch 读 TiDB 的位数曾恒为 0，
     * 现已改从系统目录读取并与显示长度一致（实测 8.5）；显示长度留作元数据报 0 时的依据。
     */
    private static final Map<String, Spec> MYSQL_LIKE = types("SMALLINT", integer(16), "MEDIUMINT", integer(24),
            "INT|INTEGER", integer(32), "BIGINT", integer(64), "DECIMAL|NUMERIC", decimal(),
            "FLOAT", real(32).marked(Trait.NOT_SOURCE, Trait.PLAIN_TARGET),
            "DOUBLE|DOUBLE PRECISION", real(64).marked(Trait.PLAIN_TARGET),
            "VARCHAR", text(Unit.CHARS), "TINYTEXT", text(Unit.BYTES, 255), "TEXT", text(Unit.BYTES, 65_535),
            "MEDIUMTEXT", text(Unit.BYTES, 16_777_215), "LONGTEXT", unbounded(),
            "DATE", date(), "DATETIME", timestamp().marked(Trait.DISPLAY_SCALE),
            "CHAR", sameOnly("CHAR"), "TIMESTAMP", sameOnly("TIMESTAMP"));

    /**
     * Doris 的 FLOAT、DOUBLE 库内值精确，但经 MySQL 协议读出分别只有 7 位、16 位有效数字（实测 4.0.8），只作为目标。
     */
    private static final Map<String, Spec> DORIS_TYPES =
            olap(real(32).marked(Trait.NOT_SOURCE), real(64).marked(Trait.NOT_SOURCE), timestamp());

    /**
     * StarRocks 的浮点读出与库内值一致（实测 3.5）。DATETIME 固定为微秒精度，不看元数据位数，一律按 6 位处理
     * （DB Switch 读到的位数曾恒为 0，现在是 6）。LARGEINT 不登记：它曾被 DB Switch 报成 BIGINT UNSIGNED 而一直被拒绝，
     * 现在按原名报告，但驱动的 getBigDecimal() 按有符号 64 位整数解码它，超出范围的合法值读不出来，同步没有实测。
     */
    private static final Map<String, Spec> STARROCKS_TYPES = starrocks();

    private static Map<String, Spec> starrocks() {
        var result = new HashMap<>(olap(real(32), real(64), timestamp(6, 6)));
        result.remove("LARGEINT");
        return Map.copyOf(result);
    }

    /** Doris、StarRocks 共有的类型：VARCHAR 按 UTF-8 字节计长，STRING 在元数据中也显示为 TEXT。 */
    private static Map<String, Spec> olap(Spec real32, Spec real64, Spec datetime) {
        return types("SMALLINT", integer(16), "INT|INTEGER", integer(32),
                "BIGINT", integer(64), "DECIMAL|DECIMALV3", decimal(), "FLOAT", real32, "DOUBLE", real64,
                "VARCHAR", text(Unit.BYTES), "STRING|TEXT", unbounded(),
                "DATE|DATEV2", date(), "DATETIME|DATETIMEV2", datetime, "BOOLEAN", bool(),
                "CHAR", sameOnly("CHAR"), "TINYINT", sameOnly("TINYINT"), "LARGEINT", sameOnly("LARGEINT"));
    }

    /**
     * Oracle 的 DATE 精确到秒并带时间，只含日期的来源写入后是当日零点（实测）；VARCHAR2 的长度可能按字节也可能
     * 按字符，元数据无法区分。
     */
    private static final Map<String, Spec> ORACLE_TYPES = types("NUMBER", decimal(),
            "VARCHAR2|NVARCHAR2|VARCHAR", text(Unit.BYTES), "CLOB|NCLOB", unbounded(),
            "DATE", timestamp(0, 0).marked(Trait.HOLDS_DATE), "TIMESTAMP", timestamp(),
            "BINARY_FLOAT", real(32), "BINARY_DOUBLE", real(64),
            "CHAR", sameOnly("CHAR"), "NCHAR", sameOnly("NCHAR"));

    /**
     * 达梦，以下为 DM8 实测。元数据显示为 DATE 的列只含日期：Oracle 兼容模式下建的 DATE 列带时间，但字典和元数据
     * 里是 TIMESTAMP(0)，按时间戳核对。BIT 与布尔值互转一致。VARCHAR 的长度按字节还是按字符取决于实例参数
     * LENGTH_IN_CHAR，元数据无法区分，按字节核对。
     */
    private static final Map<String, Spec> DM_TYPES = types("TINYINT", integer(8), "SMALLINT", integer(16),
            "INT|INTEGER", integer(32), "BIGINT", integer(64), "DEC|DECIMAL|NUMERIC|NUMBER", decimal(),
            "REAL", real(32), "DOUBLE|DOUBLE PRECISION", real(64),
            "VARCHAR|VARCHAR2", text(Unit.BYTES), "TEXT|CLOB|LONGVARCHAR", unbounded(),
            "DATETIME|TIMESTAMP", timestamp(), "DATE", date(), "BIT", bool(),
            "CHAR|CHARACTER", sameOnly("CHAR"));

    private static final Map<String, Spec> OSCAR_TYPES = types("INT2|SMALLINT", integer(16),
            "INT4|INT|INTEGER", integer(32), "INT8|BIGINT", integer(64), "NUMERIC|DECIMAL", decimal(),
            "FLOAT4|REAL", real(32), "FLOAT8|DOUBLE PRECISION", real(64),
            "VARCHAR|VARCHAR2", text(Unit.BYTES), "TEXT|CLOB", unbounded(), "TIMESTAMP", timestamp(),
            "DATE", sameOnly("DATE"), "CHAR|BPCHAR", sameOnly("CHAR"));

    /**
     * SQL Server。以下均为 SQL Server 2022 实测：DATETIME 的精度约为 3.33 毫秒，读出最多 3 位小数秒，
     * 写入时只有整秒不会被取整；VARCHAR、TEXT 受排序规则的代码页限制，存不下的字符被静默替换成问号，
     * 只接收同产品的列（两边排序规则须一致），跨产品的字符列写入 NVARCHAR、NTEXT；BIT 与布尔值互转一致；
     * 只含日期的来源写入 DATETIME2 是当日零点。TINYINT 无符号，只允许同产品同定义。
     */
    private static final Map<String, Spec> SQLSERVER_LIKE = types("SMALLINT", integer(16), "INT", integer(32),
            "BIGINT", integer(64), "DECIMAL|NUMERIC", decimal(), "REAL", real(32), "FLOAT", real(64),
            "VARCHAR", text(Unit.BYTES).marked(Trait.LOCAL_TARGET), "NVARCHAR", text(Unit.UTF16),
            "TEXT", unbounded().marked(Trait.LOCAL_TARGET), "NTEXT", unbounded(),
            "DATE", date(), "DATETIME2", timestamp().marked(Trait.HOLDS_DATE), "DATETIME", timestamp(3, 0),
            "BIT", bool(),
            "CHAR", sameOnly("CHAR"), "NCHAR", sameOnly("NCHAR"), "TINYINT", sameOnly("TINYINT"),
            "SMALLDATETIME", sameOnly("SMALLDATETIME"));

    /**
     * Sybase ASE 只作为来源，以下为 16.0 SP02、jConnect 16.0 SP02 实测。整数、NUMERIC、DECIMAL、REAL、
     * DOUBLE PRECISION、DATE、BIT 和各类字符列读出的值与库内一致。UNIVARCHAR、UNITEXT 是 UTF-16；VARCHAR、
     * NVARCHAR（元数据里也叫 VARCHAR）、TEXT 用服务器字符集，按字节计长。DATETIME、SMALLDATETIME、BIGDATETIME、
     * TIME 不登记：这一版驱动只实现到 JDBC 4.0，没有 SeaTunnel 读时间戳要用的 getObject(列, 类型)，读取即失败。
     * TINYINT 无符号，大于 127 的值读取溢出，不登记。空字符串在库内存成一个空格，读出也是一个空格。
     */
    private static final Map<String, Spec> SYBASE_TYPES = types("SMALLINT", integer(16), "INT|INTEGER", integer(32),
            "BIGINT", integer(64), "DECIMAL|NUMERIC", decimal(), "REAL", real(32), "DOUBLE PRECISION", real(64),
            "VARCHAR", text(Unit.BYTES), "UNIVARCHAR", text(Unit.UTF16), "TEXT|UNITEXT", unbounded(),
            "DATE", date(), "BIT", bool());

    /**
     * Db2，以下为 12.1.6 实测（UTF-8 库，字符串单位 SYSTEM）：VARCHAR 按字节计长；BOOLEAN 与布尔值互转一致；
     * DATE、TIMESTAMP 的年份为 1 至 9999，越界的值让任务失败。
     */
    private static final Map<String, Spec> DB2_TYPES = types("SMALLINT", integer(16), "INTEGER|INT", integer(32),
            "BIGINT", integer(64), "DECIMAL|NUMERIC", decimal(), "REAL", real(32), "DOUBLE", real(64),
            "VARCHAR|CLOB", text(Unit.BYTES), "DATE", date(), "TIMESTAMP", timestamp(), "BOOLEAN", bool(),
            "CHAR|CHARACTER", sameOnly("CHAR"));

    /**
     * ClickHouse，以下为 25.8、clickhouse-jdbc 0.11.3 实测。作为来源：整数（含无符号）、Decimal、浮点、String、
     * Date、Date32、DateTime、DateTime64、Bool 读出的值与库内一致，时间读出的是按列的时区（未指定时为服务器时区）
     * 显示的字面值。作为目标：DateTime、DateTime64 在服务器时区不是 UTC 时整体偏移，不能写入；Date、Date32 的
     * 取值范围窄，无符号整数存不下负数，只接收同产品同定义的列；Bool 与布尔值互转一致。FixedString 读出时去掉
     * 末尾补的零字节，只允许同产品同定义。
     */
    private static final Map<String, Spec> CLICKHOUSE_TYPES = types("INT8", integer(8), "INT16", integer(16),
            "INT32", integer(32), "INT64", integer(64),
            "UINT8", integer(9).sameTarget("UINT8"), "UINT16", integer(17).sameTarget("UINT16"),
            "UINT32", integer(33).sameTarget("UINT32"), "UINT64", integer(65).sameTarget("UINT64"),
            "DECIMAL", decimal(), "FLOAT32", real(32), "FLOAT64", real(64), "STRING", unbounded(),
            "DATE", date().sameTarget("DATE"), "DATE32", date().sameTarget("DATE32"),
            "DATETIME", timestamp(0, 0).marked(Trait.NOT_TARGET), "DATETIME64", timestamp().marked(Trait.NOT_TARGET),
            "BOOL", bool(), "FIXEDSTRING", sameOnly("FIXEDSTRING"));

    /** Hive 只作为来源；TIMESTAMP 精确到纳秒，写入位数更少的目标会被四舍五入（实测），因此按 9 位核对。 */
    private static final Map<String, Spec> HIVE_TYPES = types("TINYINT", integer(8), "SMALLINT", integer(16),
            "INT|INTEGER", integer(32), "BIGINT", integer(64), "DECIMAL", decimal(),
            "FLOAT", real(32), "DOUBLE", real(64), "STRING", unbounded(), "VARCHAR", text(Unit.CHARS),
            "DATE", date(), "TIMESTAMP", timestamp(9, 9), "BOOLEAN", bool());

    /**
     * TDengine 只作为来源，以下为 3.3.8.8、taos-jdbcdriver 3.10.0 实测。TIMESTAMP 的小数秒位数由库的时间精度决定
     * （毫秒 3、微秒 6、纳秒 9），取元数据，读出的是 UTC 字面值；写入位数更少的目标会被四舍五入。NCHAR 按字符
     * 计长，VARCHAR（元数据里叫 BINARY）按字节。无符号整数读出的值与库内一致。VARBINARY、GEOMETRY 没有核对。
     */
    private static final Map<String, Spec> TDENGINE_TYPES = types("TINYINT", integer(8), "SMALLINT", integer(16),
            "INT", integer(32), "BIGINT", integer(64), "TINYINT UNSIGNED", integer(9),
            "SMALLINT UNSIGNED", integer(17), "INT UNSIGNED", integer(33), "BIGINT UNSIGNED", integer(65),
            "DECIMAL", decimal(), "FLOAT", real(32), "DOUBLE", real(64),
            "NCHAR", text(Unit.CHARS), "BINARY|VARCHAR", text(Unit.BYTES),
            "BOOL", bool(), "TIMESTAMP", timestamp());

    /**
     * InfluxDB 3 只作为来源，以下为 Core 3.12.3、Arrow Flight SQL 驱动 20.0.0 实测。time 是纳秒精度的 UTC 时刻，
     * 写入位数更少的目标会被四舍五入，按 9 位核对。无符号整数字段（uinteger）被驱动按有符号 64 位读出，
     * 超过 2^63-1 的值变成负数，不登记。
     */
    private static final Map<String, Spec> INFLUXDB3_TYPES = types("TAG|STRING", unbounded(),
            "INTEGER", integer(64), "FLOAT", real(64), "BOOLEAN", bool(), "TIME", timestamp(9, 9));

    /**
     * SQLite 不强制列类型：来源表需自行保证列值与声明一致；NUMERIC、日期类声明没有无损的存储形式。
     * 声明为 INTEGER、INT 的列被 SeaTunnel 按 32 位读取，超出范围的值被静默截断（实测），只作为目标；
     * 来源的整数列须声明为 BIGINT。
     */
    private static final Map<String, Spec> SQLITE_TYPES = types("INTEGER|INT", integer(64).marked(Trait.NOT_SOURCE),
            "BIGINT", integer(64), "REAL|DOUBLE", real(64), "TEXT|VARCHAR|NVARCHAR|CLOB", unbounded());

    /** 日期可早于公元 1 年的产品。 */
    private static final Set<ProductTypeEnum> WIDE_CALENDAR =
            EnumSet.of(POSTGRESQL, GREENPLUM, HIGHGO, UXDB, OPENGAUSS, KINGBASE, ORACLE, DM, OSCAR);
    private static final Set<ProductTypeEnum> MYSQL_FAMILY = EnumSet.of(MYSQL, MARIADB, TIDB, OCEANBASE, GBASE8A);
    /**
     * MySQL 系目标在非严格模式下会把越界日期写成零值。实测 MySQL Connector/J（MySQL、TiDB）、MariaDB Connector/J
     * 和 OceanBase 的驱动都默认给会话加严格模式，越界的值让任务失败；GBase 8a 的驱动尚未核对，不接受日期范围
     * 更大的来源。
     */
    private static final Set<ProductTypeEnum> LENIENT_CALENDAR = EnumSet.of(GBASE8A);

    private static final Map<ProductTypeEnum, Map<String, Spec>> FAMILIES = families();

    private FullSyncTypeFamilies() {
    }

    private static Map<ProductTypeEnum, Map<String, Spec>> families() {
        var result = new EnumMap<ProductTypeEnum, Map<String, Spec>>(ProductTypeEnum.class);
        List.of(POSTGRESQL, GREENPLUM, HIGHGO, UXDB).forEach(product -> result.put(product, POSTGRES));
        result.put(OPENGAUSS, OPENGAUSS_TYPES);
        result.put(KINGBASE, POSTGRES_COMPATIBLE);
        MYSQL_FAMILY.forEach(product -> result.put(product, MYSQL_LIKE));
        result.put(DORIS, DORIS_TYPES);
        result.put(STARROCKS, STARROCKS_TYPES);
        List.of(SQLSERVER, SQLSERVER2000).forEach(product -> result.put(product, SQLSERVER_LIKE));
        result.put(SYBASE, SYBASE_TYPES);
        result.put(ORACLE, ORACLE_TYPES);
        result.put(DM, DM_TYPES);
        result.put(OSCAR, OSCAR_TYPES);
        result.put(DB2, DB2_TYPES);
        result.put(CLICKHOUSE, CLICKHOUSE_TYPES);
        result.put(HIVE, HIVE_TYPES);
        result.put(TDENGINE, TDENGINE_TYPES);
        result.put(INFLUXDB3, INFLUXDB3_TYPES);
        result.put(SQLITE3, SQLITE_TYPES);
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
        if (from == null || to == null || from.is(Trait.NOT_SOURCE) || to.is(Trait.NOT_TARGET)) {
            return false;
        }
        boolean sameProduct = source == target;
        if (!sameProduct && to.is(Trait.LOCAL_TARGET)) {
            return false;
        }
        if (sameProduct && from.equals(to) && Objects.equals(input.getLength(), output.getLength())
                && Objects.equals(input.getPrecision(), output.getPrecision())
                && Objects.equals(input.getScale(), output.getScale())) {
            return true;
        }
        if (to.is(Trait.SAME_TARGET)) {
            return false;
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
            case DATE -> out.category() == Category.DATE
                    || out.category() == Category.TIMESTAMP && to.is(Trait.HOLDS_DATE);
            case TIMESTAMP -> out.category() == Category.TIMESTAMP && out.scale() >= in.scale();
            case BOOLEAN -> out.category() == Category.BOOLEAN;
            case SAME_ONLY -> false;
        };
    }

    private static Kind kind(Spec spec, DatabaseTableColumnRespVO column, boolean target, boolean sameUnit) {
        return switch (spec.category()) {
            case INTEGER -> new Kind(Category.INTEGER, spec.size(), 0);
            case FLOAT -> target && spec.is(Trait.PLAIN_TARGET) && !plainFloat(column, spec.size())
                    ? null : new Kind(Category.FLOAT, spec.size(), 0);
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
                Integer displayed = fixed < 0 && spec.is(Trait.DISPLAY_SCALE) ? displayScale(column.getLength()) : null;
                if (displayed != null && (scale == null || scale < displayed)) {
                    scale = displayed;
                }
                yield scale == null || scale < 0 ? null : new Kind(Category.TIMESTAMP, 0, scale);
            }
            case DATE, BOOLEAN -> new Kind(spec.category(), 0, 0);
            case SAME_ONLY -> null;
        };
    }

    /**
     * MySQL 系的 FLOAT(M,D)、DOUBLE(M,D) 把写入的值按 D 位小数取整后保存，作为目标会改写数据。
     * 不带 (M,D) 的定义在元数据里精度固定：FLOAT 为 12，DOUBLE 为 22（实测 MySQL 8.0、MariaDB 11.4、TiDB 8.5）
     * 或 23（实测 OceanBase 4.4）；小数位数为 0 或 31。FLOAT(12,0)、DOUBLE(22,0) 与之无法区分。
     */
    static boolean plainFloat(DatabaseTableColumnRespVO column, int bits) {
        Integer precision = column.getPrecision();
        Integer scale = column.getScale();
        if (precision == null || scale != null && scale != 0 && scale != 31) {
            return false;
        }
        return bits == 32 ? precision == 12 : precision == 22 || precision == 23;
    }

    /** “yyyy-MM-dd HH:mm:ss[.f…]” 的显示长度对应的小数秒位数；长度不是这种形式时返回 null。 */
    private static Integer displayScale(Integer length) {
        if (length == null) {
            return null;
        }
        return length == 19 ? Integer.valueOf(0) : length >= 21 && length <= 26 ? Integer.valueOf(length - 20) : null;
    }

    /**
     * 该位数的有符号整数最多有几位十进制数字。无符号整数登记为多一位的有符号整数（9、17、33、65 位），
     * 十进制位数与少一位的有符号整数相同，只有 64 位无符号整数多到 20 位。
     */
    private static int digits(long bits) {
        return bits <= 9 ? 3 : bits <= 17 ? 5 : bits <= 24 ? 7 : bits <= 33 ? 10 : bits <= 64 ? 19 : 20;
    }
}
