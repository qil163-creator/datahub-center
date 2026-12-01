package cn.iocoder.yudao.module.dataforge.service.fullsync;

import cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum;
import cn.iocoder.yudao.framework.dbswitch.core.service.RestrictedSelectGuard;
import cn.iocoder.yudao.framework.dolphinscheduler.model.DataxTaskParameters;
import cn.iocoder.yudao.framework.etl.core.connection.EtlTableReference;
import cn.iocoder.yudao.module.dataforge.controller.admin.database.vo.DatabaseTableColumnRespVO;
import cn.iocoder.yudao.module.dataforge.service.integration.IntegrationRuntimeProperties;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

import static cn.iocoder.yudao.framework.common.exception.util.ServiceExceptionUtil.exception;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.CLICKHOUSE;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.DORIS;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.MARIADB;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.MYSQL;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.ORACLE;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.POSTGRESQL;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.SQLSERVER;
import static cn.iocoder.yudao.module.dataforge.enums.ErrorCodeConstants.FULL_SYNC_WIZARD_STEP_INVALID;

/** 通过 DS 数据源编号编译 DataX 表同步参数，连接信息仅由 Worker 解析。 */
final class FullSyncDataxAdapter {

    private static final Set<ProductTypeEnum> NATIVE_PRODUCTS =
            Set.of(MYSQL, MARIADB, POSTGRESQL, ORACLE, SQLSERVER, CLICKHOUSE);

    private FullSyncDataxAdapter() {
    }

    static Set<ProductTypeEnum> sourceProducts() {
        return NATIVE_PRODUCTS;
    }

    static Set<ProductTypeEnum> targetProducts() {
        return NATIVE_PRODUCTS;
    }

    static String datasourceType(ProductTypeEnum product) {
        // DS 3.4.2 使用 MYSQL 数据源和 MySQL 插件读写 MariaDB，平台仍保留真实产品类型。
        return product == MARIADB ? MYSQL.name() : product.name();
    }

    static boolean supportsPair(ProductTypeEnum source, ProductTypeEnum target, boolean repeatable) {
        if (source == null || target == null) {
            return false;
        }
        return NATIVE_PRODUCTS.contains(source) && NATIVE_PRODUCTS.contains(target) && (!repeatable || target == POSTGRESQL);
    }

    static int datasourceBinding(IntegrationRuntimeProperties properties, Long databaseId, ProductTypeEnum product) {
        var binding = properties.getDatabaseBindings().get(databaseId);
        String expectedType = datasourceType(product);
        if (binding == null || binding.getDsDatasourceId() == null || binding.getDsDatasourceId() <= 0
                || !expectedType.equals(binding.getDsType())) {
            throw exception(FULL_SYNC_WIZARD_STEP_INVALID,
                    "数据连接未登记匹配的受管 DolphinScheduler " + expectedType + " 数据源绑定：" + databaseId);
        }
        return binding.getDsDatasourceId();
    }

    static Map<String, Object> parameters(int sourceBinding, int targetBinding,
            ProductTypeEnum source, ProductTypeEnum target, EtlTableReference input, EtlTableReference output,
            List<String> columns, List<String> keys, int batchSize, boolean repeatable) {
        if (!supportsPair(source, target, repeatable)) {
            throw exception(FULL_SYNC_WIZARD_STEP_INVALID, repeatable
                    ? "DataX 周期同步要求受管来源和 PostgreSQL 目标库"
                    : "所选数据库组合缺少受管 DataX 读写能力");
        }
        String projection = columns.stream().map(column -> projectionColumn(source, column))
                .collect(Collectors.joining(", "));
        String sql = "SELECT " + projection + " FROM " + relation(source, input);
        if (source == POSTGRESQL) {
            // 保留已发布 PostgreSQL 工作流的 SQL 序列化及计划摘要。
            sql = RestrictedSelectGuard.parseBound(source, sql, input.schema()).getNormalizedSql();
        }
        var options = new DataxTaskParameters.Options(sourceBinding, datasourceType(source), targetBinding,
                datasourceType(target), sql, relation(target, output), 1024, 1024, 1, 0, 0, 0, batchSize);
        return repeatable ? DataxTaskParameters.upsert(options, output.schema(), output.table(), keys)
                : DataxTaskParameters.build(options);
    }

    static boolean compatibleColumn(DatabaseTableColumnRespVO input, DatabaseTableColumnRespVO output,
                                    ProductTypeEnum source, ProductTypeEnum target) {
        if (Boolean.TRUE.equals(output.getAutoIncrement())
                || Boolean.FALSE.equals(output.getNullable()) && !Boolean.FALSE.equals(input.getNullable())) {
            return false;
        }
        if (target == DORIS && source != POSTGRESQL && source != MYSQL && source != MARIADB) {
            return false;
        }
        String sourceType = type(input, source);
        String targetType = type(output, target);
        int sourceBits = signedIntegerBits(source, sourceType);
        int targetBits = signedIntegerBits(target, targetType);
        if (sourceBits > 0 && targetBits > 0) {
            return targetBits >= sourceBits;
        }
        if (decimal(source, sourceType) && decimal(target, targetType)) {
            return decimalFits(input, output);
        }
        if (target == DORIS) {
            return varcharFitsDoris(input, output, source, sourceType, targetType);
        }
        if (dayDate(source, sourceType) && dayDate(target, targetType)) {
            return source == target || target == POSTGRESQL && source != CLICKHOUSE;
        }
        if (booleanType(source, sourceType) && booleanType(target, targetType)) {
            return true;
        }
        return compatibleText(input, output, source, target, sourceType, targetType);
    }

    private static String type(DatabaseTableColumnRespVO column, ProductTypeEnum product) {
        String type = Objects.toString(column.getFieldTypeName(), "").strip().toUpperCase(Locale.ROOT);
        if (type.contains("UNSIGNED") || type.contains("ZEROFILL")) {
            return "";
        }
        if (product == CLICKHOUSE && type.startsWith("NULLABLE(") && type.endsWith(")")) {
            type = type.substring("NULLABLE(".length(), type.length() - 1).strip();
        }
        int parameters = type.indexOf('(');
        return parameters < 0 ? type : type.substring(0, parameters).strip();
    }

    private static int signedIntegerBits(ProductTypeEnum product, String type) {
        if (product == CLICKHOUSE) {
            return switch (type) {
                case "INT8" -> 8;
                case "INT16" -> 16;
                case "INT32" -> 32;
                case "INT64" -> 64;
                default -> 0;
            };
        }
        if (product == ORACLE) {
            return 0;
        }
        return switch (type) {
            case "INT2", "SMALLINT" -> 16;
            case "MEDIUMINT" -> 24;
            case "INT4", "INT", "INTEGER" -> 32;
            case "INT8", "BIGINT" -> 64;
            default -> 0;
        };
    }

    private static boolean decimal(ProductTypeEnum product, String type) {
        return "NUMERIC".equals(type) || "DECIMAL".equals(type) || product == ORACLE && "NUMBER".equals(type)
                || product == DORIS && "DECIMALV3".equals(type)
                || product == CLICKHOUSE && Set.of("DECIMAL32", "DECIMAL64", "DECIMAL128").contains(type);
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

    private static boolean varcharFitsDoris(DatabaseTableColumnRespVO input, DatabaseTableColumnRespVO output,
                                           ProductTypeEnum source, String sourceType, String targetType) {
        if (!"VARCHAR".equals(targetType) || !("VARCHAR".equals(sourceType)
                || source == POSTGRESQL && "CHARACTER VARYING".equals(sourceType))) {
            return false;
        }
        // 来源 VARCHAR 的上限按字符计算，Doris VARCHAR 的上限按 UTF-8 字节计算。
        Integer sourceLength = input.getLength();
        Integer targetLength = output.getLength();
        return sourceLength != null && sourceLength > 0 && targetLength != null && targetLength >= 4L * sourceLength;
    }

    private static boolean dayDate(ProductTypeEnum product, String type) {
        // Oracle DATE 还包含时分秒，不能按日历日写入。
        return product != ORACLE && "DATE".equals(type);
    }

    private static boolean booleanType(ProductTypeEnum product, String type) {
        return product == POSTGRESQL && ("BOOL".equals(type) || "BOOLEAN".equals(type))
                || product == SQLSERVER && "BIT".equals(type);
    }

    private static boolean compatibleText(DatabaseTableColumnRespVO input, DatabaseTableColumnRespVO output,
            ProductTypeEnum source, ProductTypeEnum target, String sourceType, String targetType) {
        if (!text(source, sourceType) || !text(target, targetType)) {
            return false;
        }
        // Oracle 的空字符串等于 NULL，SQL Server 和 MySQL 的普通字符列还受连接字符集约束。
        if (source != target && target != POSTGRESQL) {
            return false;
        }
        if (source == target && (target == ORACLE || target == SQLSERVER) && !sourceType.equals(targetType)) {
            return false;
        }
        if (target == POSTGRESQL && "TEXT".equals(targetType)
                || target == CLICKHOUSE && "STRING".equals(targetType)) {
            return true;
        }
        Integer sourceLength = input.getLength();
        Integer targetLength = output.getLength();
        return sourceLength != null && targetLength != null && sourceLength > 0 && targetLength >= sourceLength;
    }

    private static boolean text(ProductTypeEnum product, String type) {
        return switch (product) {
            case POSTGRESQL -> Set.of("VARCHAR", "CHARACTER VARYING", "TEXT").contains(type);
            case MYSQL, MARIADB -> Set.of("VARCHAR", "TINYTEXT", "TEXT", "MEDIUMTEXT", "LONGTEXT").contains(type);
            case ORACLE -> Set.of("VARCHAR2", "NVARCHAR2").contains(type);
            case SQLSERVER -> Set.of("VARCHAR", "NVARCHAR").contains(type);
            case CLICKHOUSE -> "STRING".equals(type);
            default -> false;
        };
    }

    private static String relation(ProductTypeEnum product, EtlTableReference table) {
        requireIdentifier(table.schema());
        requireIdentifier(table.table());
        return RestrictedSelectGuard.qualifiedTableName(product, table.schema(), table.table());
    }

    private static String projectionColumn(ProductTypeEnum product, String name) {
        requireIdentifier(name);
        // DS 会移除列名中的引号，并在 JDBC 元数据回退时去除 t.；不能让实际写入列与已验证名称不同。
        if (name.indexOf('\'') >= 0 || name.indexOf('"') >= 0 || name.indexOf('`') >= 0
                || name.contains("t.") || "*".equals(name)) {
            throw exception(FULL_SYNC_WIZARD_STEP_INVALID, "DataX 列名在调度器解析后无法保持原样");
        }
        String column = RestrictedSelectGuard.quotePhysicalIdentifier(product, name);
        // SQL Server 的解析器会保留列名方括号；显式别名保证 DS 识别到准确的写入列。
        return product == SQLSERVER ? column + " AS \"" + name + "\"" : column;
    }

    private static void requireIdentifier(String name) {
        if (name == null || name.isBlank() || !name.equals(name.trim()) || name.indexOf(';') >= 0
                || name.chars().anyMatch(Character::isISOControl)
                || name.contains("${") || name.contains("$[") || name.contains("!{")) {
            throw exception(FULL_SYNC_WIZARD_STEP_INVALID, "DataX 物理标识符不符合调度器解析要求");
        }
    }
}
