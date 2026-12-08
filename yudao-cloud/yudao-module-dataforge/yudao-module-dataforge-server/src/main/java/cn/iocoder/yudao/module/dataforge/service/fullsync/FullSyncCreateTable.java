package cn.iocoder.yudao.module.dataforge.service.fullsync;

import cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum;
import cn.iocoder.yudao.module.dataforge.controller.admin.database.vo.DatabaseTableColumnRespVO;
import cn.iocoder.yudao.module.dataforge.controller.admin.database.vo.DatabaseTableMetaRespVO;
import cn.iocoder.yudao.module.dataforge.controller.admin.fullsync.vo.FullSyncWizardConfigVO;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Locale;
import java.util.List;
import java.util.Map;

import static cn.iocoder.yudao.framework.common.exception.util.ServiceExceptionUtil.exception;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.CLICKHOUSE;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.DORIS;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.STARROCKS;
import static cn.iocoder.yudao.module.dataforge.enums.ErrorCodeConstants.FULL_SYNC_WIZARD_STEP_INVALID;

/** Worker 建表协议只含平台选定的目标类型和真实来源列；不接受用户 DDL、表达式或列类型。 */
@JsonInclude(JsonInclude.Include.NON_NULL)
record FullSyncCreateTable(List<Column> columns, String partitionColumn, String bucketColumn, Integer bucketCount,
                           Integer replicaCount, @JsonInclude(JsonInclude.Include.NON_EMPTY) List<FixedColumn> appendColumns) {

    record Column(String name, String type, boolean nullable) {}

    record FixedColumn(String name, String type, String value) {}

    static FullSyncCreateTable plan(DatabaseTableMetaRespVO source, ProductTypeEnum from, ProductTypeEnum to,
                                    Map<?, ?> settings, List<FullSyncWizardConfigVO.AppendColumn> additions) {
        var columns = source.getColumns().stream().map(field -> {
            if (field.getFieldName() == null || !field.getFieldName().matches("[A-Za-z_][A-Za-z0-9_]{0,62}")) {
                throw invalid("建表列名须为 63 个字符以内的英文标识符：" + field.getFieldName());
            }
            if (field.getNullable() == null) throw invalid("无法核对字段的可空性：" + field.getFieldName());
            return new Column(field.getFieldName(), type(field, from, to), field.getNullable());
        }).toList();
        if (to != CLICKHOUSE && !columns.getFirst().type().matches(
                "TINYINT|SMALLINT|INT|BIGINT|DATE|DATETIME(\\([0-6]\\))?|VARCHAR\\([0-9]+\\)")) {
            throw invalid("明细表首列须可用作排序键：" + columns.getFirst().name());
        }
        String partition = option(settings, "partitionColumn"), bucket = option(settings, "bucketColumn");
        if (partition != null && columns.stream().noneMatch(c -> c.name().equals(partition) && !c.nullable()
                && c.type().matches("(?i)Date(32)?|DateTime(64)?(\\([0-9]\\))?"))) {
            throw invalid("按月分区须使用非空的日期或时间列：" + partition);
        }
        Integer count = null;
        if (bucket != null || settings.get("bucketCount") != null) {
            if (to == CLICKHOUSE) throw invalid("ClickHouse 不支持配置分桶");
            if (!(settings.get("bucketCount") instanceof Integer buckets) || buckets < 1 || buckets > 1024
                    || bucket == null || columns.stream().noneMatch(c -> c.name().equals(bucket)
                    && c.type().matches("TINYINT|SMALLINT|INT|BIGINT|DATE|VARCHAR\\([0-9]+\\)"))) {
                throw invalid("请指定整数、日期或 VARCHAR 分桶列和 1 至 1024 的桶数");
            }
            count = buckets;
        }
        Integer replicas = null;
        if (settings.get("replicaCount") != null) {
            if (to == CLICKHOUSE || !(settings.get("replicaCount") instanceof Integer n) || n < 1 || n > 100) {
                throw invalid("仅 Doris、StarRocks 可设置 1 至 100 个副本");
            }
            replicas = (Integer) settings.get("replicaCount");
        }
        var names = new HashSet<String>();
        for (var column : columns) {
            if (!names.add(column.name().toLowerCase(Locale.ROOT))) throw invalid("目标字段名不能重复：" + column.name());
        }
        if (additions == null || additions.size() > 100 || additions.size() + columns.size() > 1600) {
            throw invalid("最多可追加 100 个字段，目标表不能超过 1600 列");
        }
        var fixed = new ArrayList<FixedColumn>();
        for (var extra : additions) {
            if (extra == null || extra.getName() == null || !extra.getName().matches("[A-Za-z_][A-Za-z0-9_]{0,62}")
                    || !names.add(extra.getName().toLowerCase(Locale.ROOT)) || extra.getType() == null
                    || extra.getValue() == null) throw invalid("追加字段的名称、类型、固定值须有效，名称不能与已有字段重复");
            String value = extra.getValue();
            if (to == DORIS && "STRING".equals(extra.getType()) && value.indexOf('\'') >= 0 && value.indexOf('"') >= 0) {
                throw invalid("Doris 追加字段 " + extra.getName() + " 的固定值不能同时包含英文单引号和双引号");
            }
            boolean valid = switch (extra.getType()) {
                case "STRING" -> value.getBytes(StandardCharsets.UTF_8).length <= 255 && value.indexOf('\\') < 0
                        && value.chars().noneMatch(c -> c < 32 || c == 127);
                case "BOOLEAN" -> value.equals("true") || value.equals("false");
                case "INTEGER" -> integerLiteral(value);
                default -> false;
            };
            if (!valid) throw invalid("追加字段 " + extra.getName() + " 的固定值不符合所选类型");
            fixed.add(new FixedColumn(extra.getName(), extra.getType(), value));
        }
        return new FullSyncCreateTable(columns, partition, bucket, count, replicas, List.copyOf(fixed));
    }

    private static boolean integerLiteral(String value) {
        try {
            return Integer.toString(Integer.parseInt(value)).equals(value);
        } catch (NumberFormatException invalid) {
            return false;
        }
    }

    static boolean hasRules(Map<?, ?> settings) {
        return option(settings, "partitionColumn") != null || option(settings, "bucketColumn") != null
                || settings.get("bucketCount") != null || settings.get("replicaCount") != null;
    }

    private static String option(Map<?, ?> settings, String key) {
        var value = settings.get(key);
        if (value == null || "".equals(value)) return null;
        if (!(value instanceof String name) || !name.matches("[A-Za-z_][A-Za-z0-9_]{0,62}")) {
            throw invalid("建表列名无效：" + key);
        }
        return name;
    }

    /** 从 Worker 的类型白名单选择整库同步现有值域校验已覆盖的最小容量，再把必要的精度显式写入计划。 */
    private static String type(DatabaseTableColumnRespVO in, ProductTypeEnum from, ProductTypeEnum to) {
        boolean ch = to == CLICKHOUSE;
        if (!ch && to != DORIS && to != STARROCKS) throw invalid("目标产品不支持自动建表");
        var candidates = new ArrayList<>(ch
                ? List.of("Int8", "Int16", "Int32", "Int64", "UInt8", "UInt16", "UInt32", "UInt64",
                        "Bool", "Float32", "Float64", "Date", "Date32", "DateTime")
                : List.of("TINYINT", "SMALLINT", "INT", "BIGINT", "BOOLEAN", "FLOAT", "DOUBLE", "DATE"));
        Integer precision = in.getPrecision(), scale = in.getScale();
        if (precision != null && precision > 0 && precision <= 38 && scale != null && scale >= 0 && scale <= precision) {
            candidates.add((ch ? "Decimal" : "DECIMAL") + "(" + precision + "," + scale + ")");
        }
        if (scale != null && scale >= 0 && scale <= (ch ? 9 : 6)) {
            if (ch) candidates.add("DateTime64(" + scale + ")");
            else if (to == DORIS) candidates.add("DATETIME(" + scale + ")");
            else candidates.add("DATETIME");
        }
        long bytes = in.getLength() == null ? 0 : (long) in.getLength() * (from == DORIS || from == STARROCKS ? 1 : 4);
        if (!ch && bytes > 0 && bytes <= 65533) candidates.add("VARCHAR(" + bytes + ")");
        if (to != STARROCKS) candidates.add(ch ? "String" : "STRING");
        for (String candidate : candidates) {
            var out = new DatabaseTableColumnRespVO();
            out.setFieldName(in.getFieldName());
            out.setFieldTypeName(candidate);
            out.setNullable(in.getNullable());
            out.setPrecision(precision);
            out.setScale(candidate.equals("DATETIME") && to == STARROCKS ? Integer.valueOf(6) : scale);
            out.setLength(candidate.startsWith("VARCHAR(") ? Integer.valueOf((int) bytes) : in.getLength());
            if (FullSyncColumnCompatibility.compatible(in, out, from, to)) return candidate;
        }
        throw invalid("无法为 " + in.getFieldName() + "（" + in.getFieldTypeName() + "）生成可验证的 " + to + " 字段");
    }

    private static RuntimeException invalid(String text) {
        return exception(FULL_SYNC_WIZARD_STEP_INVALID, text);
    }
}
