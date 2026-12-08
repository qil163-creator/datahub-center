package cn.iocoder.yudao.module.dataforge.service.fullsync;

import cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum;
import cn.iocoder.yudao.module.dataforge.controller.admin.database.vo.DatabaseTableColumnRespVO;
import org.junit.jupiter.api.Test;

import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.CLICKHOUSE;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.DB2;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.DM;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.DORIS;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.HIVE;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.KINGBASE;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.MARIADB;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.MYSQL;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.MONGODB;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.OCEANBASE;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.OPENGAUSS;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.ORACLE;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.POSTGRESQL;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.SQLITE3;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.SQLSERVER;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.STARROCKS;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.TIDB;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FullSyncColumnCompatibilityTest {

    @Test
    void sameProductAcceptsIdenticalWhitelistedScalarsIncludingAliases() {
        assertTrue(compatible(column("timestamp"), column("timestamp without time zone"), POSTGRESQL, POSTGRESQL));
        assertTrue(compatible(column("timestamptz"), column("timestamp with time zone"), POSTGRESQL, POSTGRESQL));
        assertTrue(compatible(column("bool"), column("boolean"), POSTGRESQL, POSTGRESQL));
        assertTrue(compatible(column("float8"), column("double precision"), POSTGRESQL, POSTGRESQL));
        assertTrue(compatible(column("serial"), column("int4"), POSTGRESQL, POSTGRESQL));
        assertTrue(compatible(column("datetime"), column("DATETIME"), MYSQL, MYSQL));
        assertTrue(compatible(column("double"), column("double"), MARIADB, MARIADB));
        assertTrue(compatible(sized("char", 8), sized("CHAR(8)", 8), MYSQL, MYSQL));
    }

    @Test
    void sameProductRejectsDifferentDefinitionsAndUnverifiedTypes() {
        assertFalse(compatible(column("timestamp"), column("timestamptz"), POSTGRESQL, POSTGRESQL));
        assertFalse(compatible(column("int4"), column("int8"), POSTGRESQL, POSTGRESQL));
        assertFalse(compatible(sized("varchar", 32), sized("varchar", 64), POSTGRESQL, POSTGRESQL));
        assertFalse(compatible(decimal(10, 2), decimal(12, 2), POSTGRESQL, POSTGRESQL));
        assertFalse(compatible(column("jsonb"), column("jsonb"), POSTGRESQL, POSTGRESQL));
        assertFalse(compatible(column("bytea"), column("bytea"), POSTGRESQL, POSTGRESQL));
        assertFalse(compatible(column("tinyint"), column("tinyint"), MYSQL, MYSQL));
        assertFalse(compatible(column("json"), column("json"), MYSQL, MYSQL));
        assertFalse(compatible(column("int unsigned"), column("int unsigned"), MYSQL, MYSQL));
        assertFalse(compatible(column(""), column("int4"), POSTGRESQL, POSTGRESQL));
    }

    @Test
    void crossProductOnlyWidensIntegersDecimalsDatesAndTextIntoPostgres() {
        assertTrue(compatible(column("int"), column("int8"), MYSQL, POSTGRESQL));
        assertFalse(compatible(column("bigint"), column("int4"), MYSQL, POSTGRESQL));
        assertTrue(compatible(decimal(10, 2), decimal(12, 2), MYSQL, POSTGRESQL));
        assertFalse(compatible(decimal(12, 2), decimal(10, 2), POSTGRESQL, MYSQL));
        assertTrue(compatible(column("date"), column("date"), MARIADB, POSTGRESQL));
        // MySQL Connector/J 默认的严格模式让越界日期报错，可以接收范围更大的 PostgreSQL 日期；MariaDB 驱动未核对。
        assertTrue(compatible(column("date"), column("date"), POSTGRESQL, MYSQL));
        assertFalse(compatible(column("date"), column("date"), POSTGRESQL, MARIADB));
        assertTrue(compatible(sized("varchar", 255), column("text"), MYSQL, POSTGRESQL));
        assertTrue(compatible(sized("varchar", 32), sized("varchar", 64), MYSQL, POSTGRESQL));
        assertFalse(compatible(sized("varchar", 32), sized("varchar", 64), POSTGRESQL, MYSQL));
        assertFalse(compatible(column("datetime"), column("timestamp"), MYSQL, POSTGRESQL));
    }

    @Test
    void unzonedTimestampsCrossPostgresAndMysqlWhenTheTargetKeepsEveryFractionalDigit() {
        assertTrue(compatible(scaled("timestamp", 6), scaled("datetime(6)", 6), POSTGRESQL, MYSQL));
        assertTrue(compatible(scaled("datetime", 0), scaled("timestamp", 6), MYSQL, POSTGRESQL));
        assertTrue(compatible(scaled("datetime", 3), scaled("timestamp without time zone", 3), MARIADB, POSTGRESQL));
        assertTrue(compatible(scaled("datetime", 0), scaled("datetime(3)", 3), MYSQL, MYSQL));
        // 位数不足会被取整；带时区的类型读出的时刻取决于会话时区。
        assertFalse(compatible(scaled("timestamp", 6), scaled("datetime", 0), POSTGRESQL, MYSQL));
        assertFalse(compatible(scaled("timestamptz", 6), scaled("datetime(6)", 6), POSTGRESQL, MYSQL));
        assertFalse(compatible(scaled("timestamp(6) with time zone", 6), scaled("datetime(6)", 6), POSTGRESQL, MYSQL));
        assertFalse(compatible(scaled("timestamp", 6), scaled("timestamp", 6), MYSQL, POSTGRESQL));
        // MariaDB 驱动的时区和严格模式行为未核对。
        assertFalse(compatible(scaled("timestamp", 6), scaled("datetime(6)", 6), POSTGRESQL, MARIADB));
        assertFalse(compatible(scaled("datetime", 6), scaled("datetime(6)", 6), MYSQL, MARIADB));
    }

    @Test
    void sameMysqlFamilyProductStillAllowsWideningWhenDefinitionsDiffer() {
        assertTrue(compatible(column("int"), column("bigint"), MYSQL, MYSQL));
        assertTrue(compatible(sized("varchar", 32), sized("varchar", 64), MARIADB, MARIADB));
        assertFalse(compatible(sized("varchar", 64), sized("varchar", 32), MYSQL, MYSQL));
    }

    @Test
    void dorisTargetAcceptsOnlyLosslessIntegersDecimalsDatesAndSizedText() {
        assertTrue(compatible(column("int4"), column("BIGINT"), POSTGRESQL, DORIS));
        assertTrue(compatible(column("mediumint"), column("int"), MYSQL, DORIS));
        assertFalse(compatible(column("int8"), column("INT"), POSTGRESQL, DORIS));
        assertFalse(compatible(column("int4"), column("LARGEINT"), POSTGRESQL, DORIS));
        assertTrue(compatible(decimal(10, 2), typedDecimal("DECIMAL(12,2)", 12, 2), POSTGRESQL, DORIS));
        assertTrue(compatible(decimal(10, 2), typedDecimal("DECIMALV3", 10, 2), MYSQL, DORIS));
        assertFalse(compatible(decimal(12, 2), typedDecimal("DECIMAL", 10, 2), POSTGRESQL, DORIS));
        assertTrue(compatible(column("date"), column("DATE"), MARIADB, DORIS));
        assertTrue(compatible(column("date"), column("DATEV2"), POSTGRESQL, DORIS));
        assertTrue(compatible(column("bool"), column("BOOLEAN"), POSTGRESQL, DORIS));
        assertFalse(compatible(column("tinyint"), column("BOOLEAN"), MYSQL, DORIS));

        // Doris VARCHAR 按字节计长，须为来源字符上限的四倍；STRING（元数据中也显示为 TEXT）不限长度。
        assertTrue(compatible(sized("varchar", 64), sized("VARCHAR(256)", 256), POSTGRESQL, DORIS));
        assertFalse(compatible(sized("varchar", 64), sized("VARCHAR(255)", 255), MYSQL, DORIS));
        assertFalse(compatible(column("text"), sized("VARCHAR(65533)", 65533), POSTGRESQL, DORIS));
        assertTrue(compatible(column("text"), column("STRING"), POSTGRESQL, DORIS));
        assertTrue(compatible(sized("varchar", 64), column("text"), MARIADB, DORIS));
        assertFalse(compatible(column("jsonb"), column("STRING"), POSTGRESQL, DORIS));
    }

    @Test
    void dorisTargetKeepsTimestampPrecisionAndRejectsZonedOrUnknownPrecision() {
        assertTrue(compatible(scaled("timestamp", 6), scaled("DATETIME(6)", 6), POSTGRESQL, DORIS));
        assertTrue(compatible(scaled("datetime", 0), scaled("DATETIMEV2", 3), MYSQL, DORIS));
        assertFalse(compatible(scaled("timestamp", 6), scaled("DATETIME", 0), POSTGRESQL, DORIS));
        assertFalse(compatible(column("timestamp"), scaled("DATETIME(6)", 6), POSTGRESQL, DORIS));
        assertFalse(compatible(scaled("timestamptz", 6), scaled("DATETIME(6)", 6), POSTGRESQL, DORIS));
        assertFalse(compatible(scaled("timestamp", 0), scaled("DATETIME", 0), MYSQL, DORIS));
        assertFalse(compatible(scaled("timestamp", 6), column("DATE"), POSTGRESQL, DORIS));
    }

    @Test
    void dorisCanBeReadAndStillHonoursNullabilityRules() {
        assertTrue(compatible(column("BIGINT"), column("int8"), DORIS, POSTGRESQL));
        assertTrue(compatible(column("BIGINT"), column("BIGINT"), DORIS, DORIS));
        assertTrue(compatible(sized("VARCHAR", 64), sized("varchar", 64), STARROCKS, POSTGRESQL));
        assertFalse(compatible(column("LARGEINT"), column("numeric"), DORIS, POSTGRESQL));
        var required = column("BIGINT");
        required.setNullable(false);
        assertFalse(compatible(column("int8"), required, POSTGRESQL, DORIS));
    }

    @Test
    void otherProductsMapWhitelistedTypesByKindAndCapacity() {
        // 整数与定点小数互转：NUMBER(9) 放得进 32 位整数，NUMBER(10) 放不进。
        assertTrue(compatible(typedDecimal("NUMBER", 9, 0), column("int4"), ORACLE, POSTGRESQL));
        assertFalse(compatible(typedDecimal("NUMBER", 10, 0), column("int4"), ORACLE, POSTGRESQL));
        assertTrue(compatible(typedDecimal("NUMBER", 18, 0), column("BIGINT"), ORACLE, DORIS));
        assertTrue(compatible(column("int"), typedDecimal("NUMBER", 10, 0), MYSQL, ORACLE));
        assertFalse(compatible(column("bigint"), typedDecimal("NUMBER", 18, 0), MYSQL, ORACLE));
        assertTrue(compatible(typedDecimal("NUMBER", 12, 2), typedDecimal("numeric", 14, 2), ORACLE, KINGBASE));
        assertFalse(compatible(typedDecimal("NUMBER", 12, 4), typedDecimal("decimal", 14, 2), ORACLE, TIDB));
        // 未给精度的 NUMBER 无法确认取值域。
        assertFalse(compatible(column("NUMBER"), typedDecimal("numeric", 38, 10), ORACLE, POSTGRESQL));
        assertTrue(compatible(column("INT IDENTITY"), column("int8"), SQLSERVER, POSTGRESQL));
        assertTrue(compatible(column("Nullable(Int32)"), column("bigint"), CLICKHOUSE, MYSQL));
        assertTrue(compatible(typedDecimal("Decimal(10, 2)", 10, 2), typedDecimal("decimal", 10, 2), CLICKHOUSE, TIDB));
        assertFalse(compatible(column("UInt64"), column("bigint"), CLICKHOUSE, MYSQL));
        assertTrue(compatible(column("float"), column("BINARY_DOUBLE"), MYSQL, ORACLE));
        assertFalse(compatible(column("float8"), column("REAL"), KINGBASE, SQLSERVER));
    }

    @Test
    void textCapacityUsesTheWorstCaseWhenLengthUnitsDiffer() {
        // 字符计长的来源写入字节计长（或无法区分）的目标需要 4 倍长度；写入不限长的目标总是可以。
        assertFalse(compatible(sized("varchar", 50), sized("VARCHAR2", 50), MYSQL, ORACLE));
        assertTrue(compatible(sized("varchar", 50), sized("VARCHAR2", 200), MYSQL, ORACLE));
        assertTrue(compatible(sized("VARCHAR2", 50), sized("varchar", 50), ORACLE, POSTGRESQL));
        assertTrue(compatible(sized("VARCHAR2", 4000), column("CLOB"), ORACLE, DM));
        assertTrue(compatible(sized("varchar", 50), sized("NVARCHAR", 100), POSTGRESQL, SQLSERVER));
        assertFalse(compatible(sized("varchar", 50), sized("NVARCHAR", 99), POSTGRESQL, SQLSERVER));
        assertTrue(compatible(sized("VARCHAR2", 50), sized("VARCHAR2", 50), ORACLE, ORACLE));
        assertTrue(compatible(sized("VARCHAR2", 50), sized("VARCHAR2", 80), ORACLE, ORACLE));
        assertFalse(compatible(column("text"), sized("VARCHAR", 65533), POSTGRESQL, STARROCKS));
        assertTrue(compatible(column("String"), column("STRING"), CLICKHOUSE, DORIS));
        assertTrue(compatible(column("STRING"), column("text"), HIVE, POSTGRESQL));
        assertFalse(compatible(sized("char", 8), sized("CHAR", 8), ORACLE, DM));
    }

    @Test
    void datesAndTimestampsOnlyCrossWhereTheirMeaningIsCertain() {
        // Oracle 的 DATE 带时间，按 0 位小数秒的时间戳处理。
        assertTrue(compatible(column("DATE"), scaled("timestamp", 0), ORACLE, POSTGRESQL));
        assertTrue(compatible(column("DATE"), scaled("DATETIME", 0), ORACLE, MYSQL));
        assertFalse(compatible(column("DATE"), column("date"), ORACLE, POSTGRESQL));
        assertTrue(compatible(scaled("TIMESTAMP(6)", 6), scaled("timestamp", 6), ORACLE, POSTGRESQL));
        assertFalse(compatible(scaled("TIMESTAMP(9)", 9), scaled("timestamp", 6), ORACLE, POSTGRESQL));
        assertFalse(compatible(scaled("TIMESTAMP(6) WITH TIME ZONE", 6), scaled("timestamp", 6), ORACLE, POSTGRESQL));
        assertFalse(compatible(scaled("TIMESTAMP(6) WITH LOCAL TIME ZONE", 6), scaled("timestamp", 6), ORACLE, ORACLE));
        // SQL Server 的 DATETIME 只能无损保存整秒；作为来源最多有 3 位小数秒。
        assertTrue(compatible(scaled("timestamp", 0), column("datetime"), POSTGRESQL, SQLSERVER));
        assertFalse(compatible(scaled("timestamp", 3), column("datetime"), POSTGRESQL, SQLSERVER));
        assertTrue(compatible(column("datetime"), scaled("timestamp", 3), SQLSERVER, POSTGRESQL));
        assertTrue(compatible(scaled("datetime2", 7), scaled("TIMESTAMP", 9), SQLSERVER, DB2));
        // Oracle 兼容模式下 DATE 可能带时间，只允许同产品同定义。
        assertFalse(compatible(column("date"), column("date"), OPENGAUSS, POSTGRESQL));
        assertTrue(compatible(column("date"), column("date"), OPENGAUSS, OPENGAUSS));
        assertFalse(compatible(column("DATE"), column("date"), DM, POSTGRESQL));
        // 驱动未核对严格模式的 MySQL 系目标不接收日期范围更大的来源。
        assertTrue(compatible(scaled("timestamp", 6), scaled("datetime", 6), POSTGRESQL, TIDB));
        assertFalse(compatible(scaled("timestamp", 6), scaled("datetime", 6), POSTGRESQL, OCEANBASE));
        assertTrue(compatible(scaled("datetime2", 6), scaled("datetime", 6), SQLSERVER, OCEANBASE));
        // ClickHouse 的日期时间类型只允许同产品同定义。
        assertFalse(compatible(column("date"), column("Date"), POSTGRESQL, CLICKHOUSE));
        assertTrue(compatible(column("Nullable(DateTime64(3))"), column("Nullable(DateTime64(3))"), CLICKHOUSE, CLICKHOUSE));
        assertTrue(compatible(column("TIMESTAMP"), scaled("TIMESTAMP", 9), HIVE, DB2));
        assertFalse(compatible(column("TIMESTAMP"), scaled("timestamp", 6), HIVE, POSTGRESQL));
    }

    @Test
    void unregisteredProductsAndLooselyTypedSourcesAreRejected() {
        assertFalse(compatible(column("int"), column("int"), MONGODB, MYSQL));
        assertFalse(compatible(column("int"), column("int"), MYSQL, MONGODB));
        assertTrue(compatible(column("INTEGER"), column("bigint"), SQLITE3, MYSQL));
        assertFalse(compatible(column("NUMERIC"), typedDecimal("numeric", 20, 4), SQLITE3, POSTGRESQL));
        assertFalse(compatible(column("DATETIME"), scaled("timestamp", 6), SQLITE3, POSTGRESQL));
        assertFalse(compatible(column("jsonb"), column("CLOB"), POSTGRESQL, ORACLE));
        assertFalse(compatible(column("BLOB"), column("bytea"), ORACLE, POSTGRESQL));
    }

    @Test
    void rejectsAutoIncrementTargetsAndNullableSourcesForRequiredTargets() {
        var generated = column("int8");
        generated.setAutoIncrement(true);
        assertFalse(compatible(column("int8"), generated, POSTGRESQL, POSTGRESQL));

        var required = column("int8");
        required.setNullable(false);
        assertFalse(compatible(column("int8"), required, POSTGRESQL, POSTGRESQL));
        var source = column("int8");
        source.setNullable(false);
        assertTrue(compatible(source, required, POSTGRESQL, POSTGRESQL));
    }

    private static boolean compatible(DatabaseTableColumnRespVO input, DatabaseTableColumnRespVO output,
                                      ProductTypeEnum source, ProductTypeEnum target) {
        return FullSyncColumnCompatibility.compatible(input, output, source, target);
    }

    private static DatabaseTableColumnRespVO column(String type) {
        var column = new DatabaseTableColumnRespVO();
        column.setFieldName("value");
        column.setFieldTypeName(type);
        column.setNullable(true);
        return column;
    }

    private static DatabaseTableColumnRespVO sized(String type, int length) {
        var column = column(type);
        column.setLength(length);
        return column;
    }

    private static DatabaseTableColumnRespVO scaled(String type, int scale) {
        var column = column(type);
        column.setScale(scale);
        return column;
    }

    private static DatabaseTableColumnRespVO typedDecimal(String type, int precision, int scale) {
        var column = column(type);
        column.setPrecision(precision);
        column.setScale(scale);
        return column;
    }

    private static DatabaseTableColumnRespVO decimal(int precision, int scale) {
        var column = column("numeric");
        column.setPrecision(precision);
        column.setScale(scale);
        return column;
    }
}
