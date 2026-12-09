package cn.iocoder.yudao.module.dataforge.service.fullsync;

import cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum;
import cn.iocoder.yudao.module.dataforge.controller.admin.database.vo.DatabaseTableColumnRespVO;

import java.util.EnumSet;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.DORIS;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.MARIADB;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.MYSQL;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.POSTGRESQL;

/**
 * 核对来源列能否经 SeaTunnel 无损写入对应的目标列（JDBC 目标或 Doris Stream Load）；无法确认的类型一律拒绝。
 *
 * <p>PostgreSQL、MySQL、MariaDB 之间以及它们写入 Doris 的规则按产品逐条维护，均已在真实库逐列比对；
 * 其余产品组合按 {@link FullSyncTypeFamilies} 登记的类型种类和容量核对。</p>
 */
final class FullSyncColumnCompatibility {

    /** 规则按产品逐条维护的产品，不走 {@link FullSyncTypeFamilies} 的通用核对。 */
    private static final Set<ProductTypeEnum> PAIRWISE = EnumSet.of(POSTGRESQL, MYSQL, MARIADB);

    /** 同一产品内读写取值域一致的标量类型，键为元数据类型名，值为归一后的类型。 */
    private static final Map<String, String> POSTGRESQL_SCALARS = Map.ofEntries(
            Map.entry("INT2", "SMALLINT"), Map.entry("SMALLINT", "SMALLINT"),
            Map.entry("SMALLSERIAL", "SMALLINT"), Map.entry("SERIAL2", "SMALLINT"),
            Map.entry("INT4", "INTEGER"), Map.entry("INT", "INTEGER"), Map.entry("INTEGER", "INTEGER"),
            Map.entry("SERIAL", "INTEGER"), Map.entry("SERIAL4", "INTEGER"),
            Map.entry("INT8", "BIGINT"), Map.entry("BIGINT", "BIGINT"),
            Map.entry("BIGSERIAL", "BIGINT"), Map.entry("SERIAL8", "BIGINT"),
            Map.entry("BOOL", "BOOLEAN"), Map.entry("BOOLEAN", "BOOLEAN"),
            Map.entry("NUMERIC", "NUMERIC"), Map.entry("DECIMAL", "NUMERIC"),
            Map.entry("FLOAT4", "REAL"), Map.entry("REAL", "REAL"),
            Map.entry("FLOAT8", "DOUBLE"), Map.entry("DOUBLE PRECISION", "DOUBLE"),
            Map.entry("VARCHAR", "VARCHAR"), Map.entry("CHARACTER VARYING", "VARCHAR"),
            Map.entry("BPCHAR", "CHAR"), Map.entry("CHAR", "CHAR"), Map.entry("CHARACTER", "CHAR"),
            Map.entry("TEXT", "TEXT"), Map.entry("DATE", "DATE"),
            Map.entry("TIMESTAMP", "TIMESTAMP"), Map.entry("TIMESTAMP WITHOUT TIME ZONE", "TIMESTAMP"),
            Map.entry("TIMESTAMPTZ", "TIMESTAMPTZ"), Map.entry("TIMESTAMP WITH TIME ZONE", "TIMESTAMPTZ"));

    /**
     * TINYINT 和 BIT 会被驱动按布尔值读取，时间、JSON、二进制等类型尚未核对，均不在此列。
     * FLOAT 经驱动读出只有约 6 位有效数字（实测 MySQL 8.0、MariaDB 11.4），同产品同定义也会失真，同样不在此列。
     */
    private static final Map<String, String> MYSQL_SCALARS = Map.ofEntries(
            Map.entry("SMALLINT", "SMALLINT"), Map.entry("MEDIUMINT", "MEDIUMINT"),
            Map.entry("INT", "INT"), Map.entry("INTEGER", "INT"), Map.entry("BIGINT", "BIGINT"),
            Map.entry("DECIMAL", "DECIMAL"), Map.entry("NUMERIC", "DECIMAL"),
            Map.entry("DOUBLE", "DOUBLE"), Map.entry("DOUBLE PRECISION", "DOUBLE"),
            Map.entry("VARCHAR", "VARCHAR"), Map.entry("CHAR", "CHAR"),
            Map.entry("TINYTEXT", "TINYTEXT"), Map.entry("TEXT", "TEXT"),
            Map.entry("MEDIUMTEXT", "MEDIUMTEXT"), Map.entry("LONGTEXT", "LONGTEXT"),
            Map.entry("DATE", "DATE"), Map.entry("DATETIME", "DATETIME"), Map.entry("TIMESTAMP", "TIMESTAMP"));

    private FullSyncColumnCompatibility() {
    }

    static boolean compatible(DatabaseTableColumnRespVO input, DatabaseTableColumnRespVO output,
                              ProductTypeEnum source, ProductTypeEnum target) {
        if (Boolean.TRUE.equals(output.getAutoIncrement())
                || Boolean.FALSE.equals(output.getNullable()) && !Boolean.FALSE.equals(input.getNullable())) {
            return false;
        }
        String sourceType = type(input);
        String targetType = type(output);
        if (sourceType.isEmpty() || targetType.isEmpty()) {
            return false;
        }
        if (!PAIRWISE.contains(source) || !PAIRWISE.contains(target) && target != DORIS) {
            return FullSyncTypeFamilies.fits(input, output, source, target, sourceType, targetType);
        }
        if (target == DORIS) {
            return compatibleWithDoris(input, output, source, sourceType, targetType);
        }
        if (source == target && sameScalar(input, output, source, sourceType, targetType)) {
            return true;
        }
        if (source == POSTGRESQL && target == POSTGRESQL) {
            // PostgreSQL 同库产品同步只接受定义一致的列，不做隐式放宽。
            return false;
        }
        int sourceBits = signedIntegerBits(sourceType);
        int targetBits = signedIntegerBits(targetType);
        if (sourceBits > 0 && targetBits > 0) {
            return targetBits >= sourceBits;
        }
        if (decimal(sourceType) && decimal(targetType)) {
            return decimalFits(input, output);
        }
        int sourceFloat = floatBits(source, sourceType, null);
        int targetFloat = floatBits(target, targetType, output);
        if (sourceFloat > 0 || targetFloat > 0) {
            // 实测 float8 与 DOUBLE 互写逐位一致，real 写入 FLOAT 后库内值精确；不同位数之间不放宽。
            return sourceFloat == targetFloat;
        }
        // PostgreSQL 的日期范围大于 MySQL、MariaDB。实测 MySQL Connector/J 和 MariaDB Connector/J 都默认给会话
        // 加严格模式，越界的日期和时间让任务失败，不会被改写成零值。
        if ("DATE".equals(sourceType) && "DATE".equals(targetType)) {
            return true;
        }
        if (unzonedTimestamp(source, sourceType) && unzonedTimestamp(target, targetType)) {
            // 实测 PostgreSQL TIMESTAMP 与 MySQL、MariaDB 的 DATETIME 互写不偏移（Worker 地址不带时区参数时）。
            // 目标的小数秒位数不足会被取整；元数据缺少位数时无法确认，一并拒绝。
            return input.getScale() != null && output.getScale() != null
                    && input.getScale() >= 0 && output.getScale() >= input.getScale();
        }
        return compatibleText(input, output, source, target, sourceType, targetType);
    }

    /**
     * IEEE 浮点列的位数，0 表示不是可用的浮点列。
     *
     * @param output 作为目标核对时传入该列；MySQL、MariaDB 的目标列须是不带 (M,D) 的定义。作为来源核对时传 null，
     *               此时 MySQL、MariaDB 的 FLOAT 因读出失真不可用
     */
    private static int floatBits(ProductTypeEnum product, String type, DatabaseTableColumnRespVO output) {
        if (product == POSTGRESQL) {
            return switch (type) {
                case "FLOAT4", "REAL" -> 32;
                case "FLOAT8", "DOUBLE PRECISION" -> 64;
                default -> 0;
            };
        }
        int bits = switch (type) {
            case "FLOAT" -> output == null ? 0 : 32;
            case "DOUBLE", "DOUBLE PRECISION" -> 64;
            default -> 0;
        };
        return bits == 0 || output == null || FullSyncTypeFamilies.plainFloat(output, bits) ? bits : 0;
    }

    private static boolean sameScalar(DatabaseTableColumnRespVO input, DatabaseTableColumnRespVO output,
                                      ProductTypeEnum product, String sourceType, String targetType) {
        Map<String, String> scalars = scalars(product);
        String normalized = scalars.get(sourceType);
        return normalized != null && normalized.equals(scalars.get(targetType))
                && Objects.equals(input.getLength(), output.getLength())
                && Objects.equals(input.getPrecision(), output.getPrecision())
                && Objects.equals(input.getScale(), output.getScale());
    }

    private static Map<String, String> scalars(ProductTypeEnum product) {
        if (product == POSTGRESQL) {
            return POSTGRESQL_SCALARS;
        }
        return product == MYSQL || product == MARIADB ? MYSQL_SCALARS : Map.of();
    }

    private static String type(DatabaseTableColumnRespVO column) {
        String type = Objects.toString(column.getFieldTypeName(), "").strip().toUpperCase(Locale.ROOT);
        // 带 UNSIGNED 的类型名原样保留：只有登记了无符号类型的产品（TDengine）能核对，MySQL 系没有登记，仍被拒绝。
        if (type.contains("ZEROFILL")) {
            return "";
        }
        // ClickHouse 把可空和低基数写成包装类型，取被包装的类型。
        while ((type.startsWith("NULLABLE(") || type.startsWith("LOWCARDINALITY(")) && type.endsWith(")")) {
            type = type.substring(type.indexOf('(') + 1, type.length() - 1).strip();
        }
        // 去掉括号里的长度和精度，保留括号后的修饰词：TIMESTAMP(6) WITH TIME ZONE 仍是带时区的类型。
        type = type.replaceAll("\\s*\\([^)]*\\)", "").replaceAll("\\s+", " ").strip();
        // SQL Server、Sybase 的自增列在类型名后带 IDENTITY。
        return type.endsWith(" IDENTITY") ? type.substring(0, type.length() - " IDENTITY".length()).strip() : type;
    }

    /**
     * Doris 目标按严格模式导入，转换失败会让整次导入失败；这里只放行取值域和精度不会被悄悄改变的组合。
     */
    private static boolean compatibleWithDoris(DatabaseTableColumnRespVO input, DatabaseTableColumnRespVO output,
                                               ProductTypeEnum source, String sourceType, String targetType) {
        int sourceBits = signedIntegerBits(sourceType);
        int targetBits = signedIntegerBits(targetType);
        if (sourceBits > 0 && targetBits > 0) {
            return targetBits >= sourceBits;
        }
        if (decimal(sourceType) && (decimal(targetType) || "DECIMALV3".equals(targetType))) {
            return decimalFits(input, output);
        }
        if ("DATE".equals(sourceType)) {
            return "DATE".equals(targetType) || "DATEV2".equals(targetType);
        }
        if (source == POSTGRESQL && ("BOOL".equals(sourceType) || "BOOLEAN".equals(sourceType))) {
            return "BOOLEAN".equals(targetType);
        }
        int sourceFloat = floatBits(source, sourceType, null);
        if (sourceFloat > 0) {
            // 实测 float8 写入 Doris DOUBLE 后库内值精确；32 位写入 FLOAT 尚未核对。
            return sourceFloat == 64 && "DOUBLE".equals(targetType);
        }
        if (unzonedTimestamp(source, sourceType)) {
            // Doris 按目标列的小数秒位数取整，位数不足会丢精度；元数据缺少位数时无法确认，一并拒绝。
            return ("DATETIME".equals(targetType) || "DATETIMEV2".equals(targetType))
                    && input.getScale() != null && output.getScale() != null
                    && input.getScale() >= 0 && output.getScale() >= input.getScale();
        }
        if (!text(source, sourceType)) {
            return false;
        }
        // Doris 的 STRING 在元数据中也显示为 TEXT。
        if ("STRING".equals(targetType) || "TEXT".equals(targetType)) {
            return true;
        }
        // 来源字符列的上限按字符计算，Doris VARCHAR 的上限按 UTF-8 字节计算。
        Integer sourceLength = input.getLength();
        Integer targetLength = output.getLength();
        return "VARCHAR".equals(targetType) && !sourceType.endsWith("TEXT")
                && sourceLength != null && sourceLength > 0 && targetLength != null && targetLength >= 4L * sourceLength;
    }

    /** 不带时区的时间戳；带时区的类型读出的时刻取决于连接时区，不放行。 */
    private static boolean unzonedTimestamp(ProductTypeEnum product, String type) {
        if (product == POSTGRESQL) {
            return "TIMESTAMP".equals(type) || "TIMESTAMP WITHOUT TIME ZONE".equals(type);
        }
        return (product == MYSQL || product == MARIADB) && "DATETIME".equals(type);
    }

    private static int signedIntegerBits(String type) {
        return switch (type) {
            case "INT2", "SMALLINT" -> 16;
            case "MEDIUMINT" -> 24;
            case "INT4", "INT", "INTEGER" -> 32;
            case "INT8", "BIGINT" -> 64;
            default -> 0;
        };
    }

    private static boolean decimal(String type) {
        return "NUMERIC".equals(type) || "DECIMAL".equals(type);
    }

    private static boolean decimalFits(DatabaseTableColumnRespVO input, DatabaseTableColumnRespVO output) {
        Integer sourcePrecision = input.getPrecision();
        Integer targetPrecision = output.getPrecision();
        Integer sourceScale = input.getScale();
        Integer targetScale = output.getScale();
        return sourcePrecision != null && targetPrecision != null && sourceScale != null && targetScale != null
                && sourcePrecision > 0 && targetPrecision > 0 && sourceScale >= 0 && targetScale >= sourceScale
                && sourcePrecision >= sourceScale && targetPrecision >= targetScale
                && targetPrecision - targetScale >= sourcePrecision - sourceScale;
    }

    private static boolean compatibleText(DatabaseTableColumnRespVO input, DatabaseTableColumnRespVO output,
            ProductTypeEnum source, ProductTypeEnum target, String sourceType, String targetType) {
        if (!text(source, sourceType) || !text(target, targetType)) {
            return false;
        }
        if (source != target && target != POSTGRESQL) {
            // 写入 MySQL、MariaDB：VARCHAR 按字符计长，TEXT 系列按字节计长（每个字符按最多 4 字节估算）。
            // 实测两种驱动都给会话加严格模式，超长的值、目标列字符集存不下的字符都让任务失败，不会被截断或替换。
            return FullSyncTypeFamilies.fits(input, output, source, target, sourceType, targetType);
        }
        if (target == POSTGRESQL && "TEXT".equals(targetType)) {
            return true;
        }
        Integer sourceLength = input.getLength();
        Integer targetLength = output.getLength();
        return sourceLength != null && targetLength != null && sourceLength > 0 && targetLength >= sourceLength;
    }

    private static boolean text(ProductTypeEnum product, String type) {
        if (product == POSTGRESQL) {
            return Set.of("VARCHAR", "CHARACTER VARYING", "TEXT").contains(type);
        }
        return (product == MYSQL || product == MARIADB)
                && Set.of("VARCHAR", "TINYTEXT", "TEXT", "MEDIUMTEXT", "LONGTEXT").contains(type);
    }
}
