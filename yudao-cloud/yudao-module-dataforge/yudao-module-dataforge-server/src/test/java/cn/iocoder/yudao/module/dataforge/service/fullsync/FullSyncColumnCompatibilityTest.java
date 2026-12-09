package cn.iocoder.yudao.module.dataforge.service.fullsync;

import cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum;
import cn.iocoder.yudao.module.dataforge.controller.admin.database.vo.DatabaseTableColumnRespVO;
import org.junit.jupiter.api.Test;

import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.CLICKHOUSE;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.DB2;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.DM;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.DORIS;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.GBASE8A;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.HIVE;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.INFLUXDB3;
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
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.SYBASE;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.TDENGINE;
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
        // 实测 MySQL、MariaDB 的 FLOAT 经驱动读出只有约 6 位有效数字，同产品同定义也会失真。
        assertFalse(compatible(precise("float", 12), precise("float", 12), MYSQL, MYSQL));
        assertFalse(compatible(precise("float", 12), precise("float", 12), MARIADB, MARIADB));
        assertFalse(compatible(column("json"), column("json"), MYSQL, MYSQL));
        assertFalse(compatible(column("int unsigned"), column("int unsigned"), MYSQL, MYSQL));
        assertFalse(compatible(column(""), column("int4"), POSTGRESQL, POSTGRESQL));
    }

    @Test
    void crossProductWidensIntegersDecimalsDatesAndText() {
        assertTrue(compatible(column("int"), column("int8"), MYSQL, POSTGRESQL));
        assertFalse(compatible(column("bigint"), column("int4"), MYSQL, POSTGRESQL));
        assertTrue(compatible(decimal(10, 2), decimal(12, 2), MYSQL, POSTGRESQL));
        assertFalse(compatible(decimal(12, 2), decimal(10, 2), POSTGRESQL, MYSQL));
        assertTrue(compatible(column("date"), column("date"), MARIADB, POSTGRESQL));
        // 实测 MySQL Connector/J、MariaDB Connector/J 默认的严格模式让越界日期报错，可以接收范围更大的 PostgreSQL 日期。
        assertTrue(compatible(column("date"), column("date"), POSTGRESQL, MYSQL));
        assertTrue(compatible(column("date"), column("date"), POSTGRESQL, MARIADB));
        assertTrue(compatible(column("date"), column("date"), MYSQL, MARIADB));
        assertTrue(compatible(sized("varchar", 255), column("text"), MYSQL, POSTGRESQL));
        assertTrue(compatible(sized("varchar", 32), sized("varchar", 64), MYSQL, POSTGRESQL));
        assertFalse(compatible(column("datetime"), column("timestamp"), MYSQL, POSTGRESQL));
    }

    @Test
    void textCrossesIntoMysqlAndMariadbWhenTheTargetHoldsEveryCharacter() {
        // 实测严格模式下超长的值、目标字符集存不下的字符都让任务失败；VARCHAR 按字符计长。
        assertTrue(compatible(sized("varchar", 32), sized("varchar", 64), POSTGRESQL, MYSQL));
        assertTrue(compatible(sized("varchar", 32), sized("varchar", 32), MYSQL, MARIADB));
        assertFalse(compatible(sized("varchar", 64), sized("varchar", 32), POSTGRESQL, MARIADB));
        // TEXT 系列按字节计长，每个字符按最多 4 字节估算；PostgreSQL 的 text 不限长度，只能进 LONGTEXT。
        assertTrue(compatible(sized("varchar", 16383), column("text"), POSTGRESQL, MARIADB));
        assertFalse(compatible(sized("varchar", 16384), column("text"), POSTGRESQL, MARIADB));
        assertFalse(compatible(column("text"), column("mediumtext"), POSTGRESQL, MYSQL));
        assertTrue(compatible(column("text"), column("longtext"), POSTGRESQL, MYSQL));
        assertFalse(compatible(column("varchar"), sized("varchar", 255), POSTGRESQL, MYSQL));
        assertFalse(compatible(column("jsonb"), column("longtext"), POSTGRESQL, MYSQL));
    }

    @Test
    void floatsKeepTheirWidthAndLossyReadsAreNeverSources() {
        // 实测 float8 与 DOUBLE 互写逐位一致，real 写入 FLOAT 后库内值精确。
        assertTrue(compatible(column("float8"), precise("double", 22), POSTGRESQL, MYSQL));
        assertTrue(compatible(precise("double", 22), column("double precision"), MARIADB, POSTGRESQL));
        assertTrue(compatible(precise("double", 22), precise("double", 22), MYSQL, MARIADB));
        assertTrue(compatible(column("real"), precise("float", 12), POSTGRESQL, MARIADB));
        assertTrue(compatible(column("float8"), precise("double", 22), POSTGRESQL, TIDB));
        assertFalse(compatible(column("real"), precise("double", 22), POSTGRESQL, MYSQL));
        assertFalse(compatible(column("float8"), precise("float", 12), POSTGRESQL, MYSQL));
        assertFalse(compatible(column("float8"), column("numeric"), POSTGRESQL, MYSQL));
        // MySQL 系的 FLOAT 不能作为来源。
        assertFalse(compatible(precise("float", 12), column("real"), MARIADB, POSTGRESQL));
        assertFalse(compatible(precise("float", 12), precise("double", 22), MYSQL, MARIADB));
        assertFalse(compatible(precise("float", 12), column("BINARY_DOUBLE"), TIDB, ORACLE));
        assertTrue(compatible(precise("double", 22), column("BINARY_DOUBLE"), MYSQL, ORACLE));
        // FLOAT(M,D)、DOUBLE(M,D) 按 D 位小数取整保存，只接收同产品同定义的列；元数据缺少精度时无法确认。
        assertFalse(compatible(column("float8"), typedDecimal("double", 10, 2), POSTGRESQL, MYSQL));
        assertFalse(compatible(column("float8"), typedDecimal("double", 10, 2), POSTGRESQL, TIDB));
        assertFalse(compatible(precise("double", 22), typedDecimal("double", 10, 2), MYSQL, MYSQL));
        assertFalse(compatible(column("float8"), column("double"), POSTGRESQL, MYSQL));
        assertFalse(compatible(column("float8"), typedDecimal("double", 22, 5), POSTGRESQL, MYSQL));
        // 不带 (M,D) 的 DOUBLE：MariaDB 的小数位数报 31，OceanBase 的精度报 23。
        assertTrue(compatible(column("float8"), typedDecimal("double", 22, 31), POSTGRESQL, MARIADB));
        assertTrue(compatible(column("float8"), typedDecimal("double", 23, 31), POSTGRESQL, OCEANBASE));
        assertTrue(compatible(column("real"), typedDecimal("float", 12, 31), POSTGRESQL, OCEANBASE));
        assertTrue(compatible(typedDecimal("double", 10, 2), typedDecimal("double", 10, 2), MYSQL, MYSQL));
        assertTrue(compatible(typedDecimal("double", 10, 2), column("float8"), MYSQL, POSTGRESQL));
        // Doris 的浮点库内值精确、读出失真：只作为目标，且只核对过 64 位写入。StarRocks 读出精确。
        assertTrue(compatible(column("float8"), column("DOUBLE"), POSTGRESQL, DORIS));
        assertTrue(compatible(precise("double", 22), column("DOUBLE"), MYSQL, DORIS));
        assertTrue(compatible(column("BINARY_DOUBLE"), column("DOUBLE"), ORACLE, DORIS));
        assertFalse(compatible(column("real"), column("FLOAT"), POSTGRESQL, DORIS));
        assertFalse(compatible(precise("float", 12), column("FLOAT"), MYSQL, DORIS));
        assertFalse(compatible(column("DOUBLE"), column("float8"), DORIS, POSTGRESQL));
        assertFalse(compatible(column("FLOAT"), column("FLOAT"), DORIS, DORIS));
        assertFalse(compatible(column("DOUBLE"), column("DOUBLE"), DORIS, STARROCKS));
        assertTrue(compatible(column("DOUBLE"), column("float8"), STARROCKS, POSTGRESQL));
        assertTrue(compatible(column("FLOAT"), column("real"), STARROCKS, POSTGRESQL));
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
        // 实测 MariaDB Connector/J 与 MySQL Connector/J 一样不偏移时间、默认严格模式。
        assertTrue(compatible(scaled("timestamp", 6), scaled("datetime(6)", 6), POSTGRESQL, MARIADB));
        assertTrue(compatible(scaled("datetime", 6), scaled("datetime(6)", 6), MYSQL, MARIADB));
        assertFalse(compatible(scaled("timestamp", 6), scaled("datetime(3)", 3), POSTGRESQL, MARIADB));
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
    void starrocksBooleanFollowsTheBooleanRuleAndLargeintStaysRejected() {
        // DB Switch 现在按原名报告 StarRocks 的 BOOLEAN、LARGEINT（此前是 TINYINT、BIGINT UNSIGNED）。
        // BOOLEAN 与自动建表选出的 BOOLEAN 字段按同一条布尔规则核对。
        assertTrue(compatible(column("bool"), column("BOOLEAN"), POSTGRESQL, STARROCKS));
        assertTrue(compatible(column("BOOLEAN"), column("bool"), STARROCKS, POSTGRESQL));
        assertTrue(compatible(column("BOOLEAN"), column("BOOLEAN"), STARROCKS, STARROCKS));
        assertFalse(compatible(column("BOOLEAN"), column("TINYINT"), STARROCKS, STARROCKS));
        assertFalse(compatible(column("tinyint"), column("BOOLEAN"), MYSQL, STARROCKS));
        // LARGEINT 和修正前一样不接受：驱动按有符号 64 位整数解码它，同步没有实测。
        assertFalse(compatible(column("LARGEINT"), column("LARGEINT"), STARROCKS, STARROCKS));
        assertFalse(compatible(column("LARGEINT"), column("numeric"), STARROCKS, POSTGRESQL));
        assertFalse(compatible(column("int8"), column("LARGEINT"), POSTGRESQL, STARROCKS));
        assertFalse(compatible(column("BIGINT UNSIGNED"), column("BIGINT UNSIGNED"), STARROCKS, STARROCKS));
        // Doris 的规则不变。
        assertTrue(compatible(column("BOOLEAN"), column("bool"), DORIS, POSTGRESQL));
        assertTrue(compatible(column("LARGEINT"), column("LARGEINT"), DORIS, DORIS));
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
        // ClickHouse 的可空和低基数的包装类型取被包装的类型。
        assertTrue(compatible(column("int"), column("Nullable(Int64)"), MYSQL, CLICKHOUSE));
        assertTrue(compatible(typedDecimal("decimal", 10, 2), typedDecimal("Nullable(Decimal(10, 2))", 10, 2),
                TIDB, CLICKHOUSE));
        assertTrue(compatible(column("float8"), column("Float64"), POSTGRESQL, CLICKHOUSE));
        assertFalse(compatible(column("bigint"), column("UInt64"), MYSQL, CLICKHOUSE));
        assertFalse(compatible(column("float8"), column("REAL"), KINGBASE, SQLSERVER));
        // 实测 SQL Server 的 BIT 与布尔值互转一致。
        assertTrue(compatible(column("bool"), column("bit"), POSTGRESQL, SQLSERVER));
        assertTrue(compatible(column("bit"), column("boolean"), SQLSERVER, POSTGRESQL));
        assertFalse(compatible(column("bit"), column("int4"), SQLSERVER, POSTGRESQL));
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
        assertTrue(compatible(column("STRING"), column("LowCardinality(Nullable(String))"), DORIS, CLICKHOUSE));
        // 实测 SQL Server 的 VARCHAR、TEXT 存不下的字符被静默替换成问号：跨产品只能写入 NVARCHAR、NTEXT。
        assertFalse(compatible(sized("varchar", 50), sized("VARCHAR", 400), POSTGRESQL, SQLSERVER));
        assertFalse(compatible(column("text"), column("TEXT"), POSTGRESQL, SQLSERVER));
        assertTrue(compatible(column("text"), column("NTEXT"), POSTGRESQL, SQLSERVER));
        assertTrue(compatible(sized("VARCHAR", 50), sized("VARCHAR", 80), SQLSERVER, SQLSERVER));
        assertTrue(compatible(sized("VARCHAR", 50), sized("varchar", 50), SQLSERVER, POSTGRESQL));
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
        // 实测只含日期的来源写入 Oracle DATE、SQL Server DATETIME2 是当日零点；其余带时间的类型未核对。
        assertTrue(compatible(column("date"), column("DATE"), POSTGRESQL, ORACLE));
        assertTrue(compatible(column("date"), scaled("datetime2", 0), MYSQL, SQLSERVER));
        assertFalse(compatible(column("date"), scaled("TIMESTAMP(6)", 6), POSTGRESQL, ORACLE));
        assertFalse(compatible(column("date"), column("datetime"), POSTGRESQL, SQLSERVER));
        assertFalse(compatible(column("date"), scaled("datetime", 0), POSTGRESQL, TIDB));
        // 实测 openGauss 的 Oracle 兼容库把 DATE 列报为 TIMESTAMP(0)，元数据里的 DATE 只含日期。
        assertTrue(compatible(column("date"), column("date"), OPENGAUSS, POSTGRESQL));
        assertTrue(compatible(column("date"), column("date"), POSTGRESQL, OPENGAUSS));
        assertFalse(compatible(scaled("timestamp", 0), column("date"), OPENGAUSS, POSTGRESQL));
        // 人大金仓的 Oracle 兼容模式尚未核对，DATE 只允许同产品同定义。
        assertFalse(compatible(column("date"), column("date"), KINGBASE, POSTGRESQL));
        assertTrue(compatible(column("date"), column("date"), KINGBASE, KINGBASE));
        // 实测达梦元数据里的 DATE 只含日期（Oracle 兼容模式下建的 DATE 列报为 TIMESTAMP），BIT 与布尔值互转一致。
        assertTrue(compatible(column("DATE"), column("date"), DM, POSTGRESQL));
        assertTrue(compatible(column("date"), column("DATE"), POSTGRESQL, DM));
        assertFalse(compatible(scaled("timestamp", 0), column("DATE"), POSTGRESQL, DM));
        assertTrue(compatible(column("bool"), column("BIT"), POSTGRESQL, DM));
        assertTrue(compatible(column("BIT"), column("bool"), DM, POSTGRESQL));
        // 实测 Db2 12.1 的 BOOLEAN 与布尔值互转一致。
        assertTrue(compatible(column("bool"), column("BOOLEAN"), POSTGRESQL, DB2));
        assertTrue(compatible(column("BOOLEAN"), column("bool"), DB2, POSTGRESQL));
        // 实测 TiDB、OceanBase 的驱动默认严格模式；GBase 8a 未核对，不接收日期范围更大的来源。
        assertTrue(compatible(scaled("timestamp", 6), scaled("datetime", 6), POSTGRESQL, TIDB));
        assertTrue(compatible(scaled("timestamp", 6), scaled("datetime", 6), POSTGRESQL, OCEANBASE));
        assertFalse(compatible(scaled("timestamp", 6), scaled("datetime", 6), POSTGRESQL, GBASE8A));
        assertTrue(compatible(scaled("datetime2", 6), scaled("datetime", 6), SQLSERVER, GBASE8A));
        // MySQL 系的小数秒位数取元数据位数和显示长度（19 为整秒，26 为 6 位）推出的位数中较大的一个：
        // 元数据位数报成 0 时（DB Switch 修正前的 TiDB）仍以显示长度为准。
        assertFalse(compatible(displayed("datetime", 26), scaled("timestamp", 0), TIDB, POSTGRESQL));
        assertTrue(compatible(displayed("datetime", 26), scaled("timestamp", 6), TIDB, POSTGRESQL));
        assertTrue(compatible(displayed("datetime", 19), scaled("timestamp", 0), TIDB, POSTGRESQL));
        assertTrue(compatible(scaled("timestamp", 6), displayed("datetime", 26), POSTGRESQL, TIDB));
        assertFalse(compatible(scaled("timestamp", 6), displayed("datetime", 23), POSTGRESQL, TIDB));
        // DB Switch 现在读到的 TiDB 位数与显示长度一致（实测 8.5：DATETIME(3) 为 3 位、长度 23），结论不变。
        var millis = displayed("datetime", 23);
        millis.setScale(3);
        assertTrue(compatible(millis, scaled("timestamp", 3), TIDB, POSTGRESQL));
        assertFalse(compatible(millis, scaled("timestamp", 0), TIDB, POSTGRESQL));
        assertTrue(compatible(scaled("timestamp", 3), millis, POSTGRESQL, TIDB));
        assertFalse(compatible(scaled("timestamp", 6), millis, POSTGRESQL, TIDB));
        // StarRocks 的 DATETIME 固定微秒精度，不看元数据位数，一律按 6 位核对
        // （DB Switch 修正前报 0，现在报 6，实测 3.5）。
        assertFalse(compatible(scaled("DATETIME", 0), scaled("timestamp", 0), STARROCKS, POSTGRESQL));
        assertTrue(compatible(scaled("DATETIME", 0), scaled("timestamp", 6), STARROCKS, POSTGRESQL));
        assertTrue(compatible(scaled("timestamp", 6), scaled("DATETIME", 0), POSTGRESQL, STARROCKS));
        assertFalse(compatible(scaled("DATETIME", 6), scaled("timestamp", 3), STARROCKS, POSTGRESQL));
        assertTrue(compatible(scaled("DATETIME", 6), scaled("timestamp", 6), STARROCKS, POSTGRESQL));
        assertTrue(compatible(scaled("timestamp", 6), scaled("DATETIME", 6), POSTGRESQL, STARROCKS));
        // ClickHouse 的日期类型作为目标只接收同产品同定义的列，见 clickhouseSourcesKeepValuesAndItsTimeColumnsAreNeverTargets。
        assertFalse(compatible(column("date"), column("Date"), POSTGRESQL, CLICKHOUSE));
        assertTrue(compatible(column("TIMESTAMP"), scaled("TIMESTAMP", 9), HIVE, DB2));
        assertFalse(compatible(column("TIMESTAMP"), scaled("timestamp", 6), HIVE, POSTGRESQL));
    }

    @Test
    void clickhouseSourcesKeepValuesAndItsTimeColumnsAreNeverTargets() {
        // 实测 ClickHouse 25.8、clickhouse-jdbc 0.11.3：下列类型读出的值与库内一致。
        assertTrue(compatible(column("Nullable(Int64)"), column("int8"), CLICKHOUSE, POSTGRESQL));
        assertTrue(compatible(column("Int32"), column("bigint"), CLICKHOUSE, MYSQL));
        assertFalse(compatible(column("Int64"), column("int4"), CLICKHOUSE, POSTGRESQL));
        // 无符号整数要放进多一位的有符号整数；UInt64 只能放进整数部分至少 20 位的定点小数。
        assertTrue(compatible(column("UInt8"), column("int2"), CLICKHOUSE, POSTGRESQL));
        assertTrue(compatible(column("UInt16"), column("int4"), CLICKHOUSE, POSTGRESQL));
        assertFalse(compatible(column("UInt16"), column("int2"), CLICKHOUSE, POSTGRESQL));
        assertTrue(compatible(column("Nullable(UInt32)"), column("int8"), CLICKHOUSE, POSTGRESQL));
        assertFalse(compatible(column("UInt32"), column("int4"), CLICKHOUSE, POSTGRESQL));
        assertTrue(compatible(column("UInt32"), decimal(10, 0), CLICKHOUSE, POSTGRESQL));
        assertFalse(compatible(column("UInt64"), column("int8"), CLICKHOUSE, POSTGRESQL));
        assertTrue(compatible(column("UInt64"), decimal(20, 0), CLICKHOUSE, POSTGRESQL));
        assertFalse(compatible(column("UInt64"), decimal(19, 0), CLICKHOUSE, POSTGRESQL));
        assertTrue(compatible(typedDecimal("Nullable(Decimal(12, 4))", 12, 4), decimal(12, 4), CLICKHOUSE, POSTGRESQL));
        assertFalse(compatible(typedDecimal("Decimal(38, 10)", 38, 10), decimal(38, 4), CLICKHOUSE, POSTGRESQL));
        assertTrue(compatible(column("Float32"), column("float4"), CLICKHOUSE, POSTGRESQL));
        assertTrue(compatible(column("Float64"), column("float8"), CLICKHOUSE, POSTGRESQL));
        assertFalse(compatible(column("Float64"), column("float4"), CLICKHOUSE, POSTGRESQL));
        assertTrue(compatible(column("LowCardinality(Nullable(String))"), column("text"), CLICKHOUSE, POSTGRESQL));
        assertFalse(compatible(column("String"), sized("varchar", 255), CLICKHOUSE, POSTGRESQL));
        assertTrue(compatible(column("Bool"), column("bool"), CLICKHOUSE, POSTGRESQL));
        assertTrue(compatible(column("bool"), column("Nullable(Bool)"), POSTGRESQL, CLICKHOUSE));
        // 日期和时间读出的是字面值，写入能保存全部小数秒位数的目标。
        assertTrue(compatible(column("Date"), column("date"), CLICKHOUSE, POSTGRESQL));
        assertTrue(compatible(column("Date32"), column("DATE"), CLICKHOUSE, MYSQL));
        assertTrue(compatible(scaled("DateTime", 0), scaled("timestamp", 0), CLICKHOUSE, POSTGRESQL));
        assertTrue(compatible(scaled("DateTime('Asia/Shanghai')", 0), scaled("DATETIME", 0), CLICKHOUSE, MYSQL));
        assertTrue(compatible(scaled("Nullable(DateTime64(6))", 6), scaled("timestamp", 6), CLICKHOUSE, POSTGRESQL));
        assertFalse(compatible(scaled("DateTime64(9)", 9), scaled("timestamp", 6), CLICKHOUSE, POSTGRESQL));
        assertFalse(compatible(column("DateTime64(3)"), scaled("timestamp", 6), CLICKHOUSE, POSTGRESQL));
        // 实测服务器时区不是 UTC 时，写入的 DateTime、DateTime64 整体偏移：不能作为目标，同产品同定义也不行。
        assertFalse(compatible(scaled("Nullable(DateTime64(3))", 3), scaled("Nullable(DateTime64(3))", 3),
                CLICKHOUSE, CLICKHOUSE));
        assertFalse(compatible(scaled("DateTime", 0), scaled("DateTime", 0), CLICKHOUSE, CLICKHOUSE));
        assertFalse(compatible(scaled("timestamp", 3), scaled("DateTime64(3)", 3), POSTGRESQL, CLICKHOUSE));
        // Date、Date32 取值范围窄，无符号整数存不下负数：作为目标只接收同产品同定义的列。
        assertTrue(compatible(column("Date"), column("Date"), CLICKHOUSE, CLICKHOUSE));
        assertTrue(compatible(column("Date32"), column("Nullable(Date32)"), CLICKHOUSE, CLICKHOUSE));
        assertFalse(compatible(column("Date32"), column("Date"), CLICKHOUSE, CLICKHOUSE));
        assertFalse(compatible(column("Date"), column("Date32"), CLICKHOUSE, CLICKHOUSE));
        assertTrue(compatible(column("UInt64"), column("UInt64"), CLICKHOUSE, CLICKHOUSE));
        assertFalse(compatible(column("UInt8"), column("UInt16"), CLICKHOUSE, CLICKHOUSE));
        assertTrue(compatible(column("UInt8"), column("Int16"), CLICKHOUSE, CLICKHOUSE));
        assertFalse(compatible(column("Int8"), column("UInt8"), CLICKHOUSE, CLICKHOUSE));
        assertFalse(compatible(column("smallint"), column("UInt32"), MYSQL, CLICKHOUSE));
        // FixedString 读出时去掉末尾补的零字节，只允许同产品同定义。
        assertTrue(compatible(sized("FixedString(6)", 6), sized("FixedString(6)", 6), CLICKHOUSE, CLICKHOUSE));
        assertFalse(compatible(sized("FixedString(6)", 6), sized("FixedString(8)", 8), CLICKHOUSE, CLICKHOUSE));
        assertFalse(compatible(sized("FixedString(6)", 6), column("text"), CLICKHOUSE, POSTGRESQL));
    }

    @Test
    void tdengineSourcesFollowTheDatabaseTimePrecisionAndUnsignedRanges() {
        // 实测 TDengine 3.3.8.8：TIMESTAMP 的小数秒位数是库的时间精度（毫秒 3、微秒 6、纳秒 9），由元数据给出。
        assertTrue(compatible(scaled("TIMESTAMP", 3), scaled("timestamp", 6), TDENGINE, POSTGRESQL));
        assertTrue(compatible(scaled("TIMESTAMP", 3), scaled("DATETIME", 3), TDENGINE, MYSQL));
        assertFalse(compatible(scaled("TIMESTAMP", 3), scaled("DATETIME", 0), TDENGINE, MYSQL));
        assertTrue(compatible(scaled("TIMESTAMP", 3), scaled("DATETIME", 3), TDENGINE, DORIS));
        assertTrue(compatible(scaled("TIMESTAMP", 3), scaled("DATETIME", 6), TDENGINE, STARROCKS));
        assertTrue(compatible(scaled("TIMESTAMP", 6), scaled("timestamp", 6), TDENGINE, POSTGRESQL));
        assertFalse(compatible(scaled("TIMESTAMP", 9), scaled("timestamp", 6), TDENGINE, POSTGRESQL));
        assertTrue(compatible(scaled("TIMESTAMP", 9), scaled("TIMESTAMP", 9), TDENGINE, ORACLE));
        // 读不到库的时间精度时位数未知，不能当成 0 位。
        assertFalse(compatible(column("TIMESTAMP"), scaled("timestamp", 6), TDENGINE, POSTGRESQL));
        assertTrue(compatible(column("TINYINT"), column("int2"), TDENGINE, POSTGRESQL));
        assertTrue(compatible(column("BIGINT"), column("BIGINT"), TDENGINE, DORIS));
        assertFalse(compatible(column("BIGINT"), column("int4"), TDENGINE, POSTGRESQL));
        // 无符号整数要放进多一位的有符号整数；BIGINT UNSIGNED 只能放进整数部分至少 20 位的定点小数。
        assertTrue(compatible(column("TINYINT UNSIGNED"), column("int2"), TDENGINE, POSTGRESQL));
        assertTrue(compatible(column("SMALLINT UNSIGNED"), column("int4"), TDENGINE, POSTGRESQL));
        assertFalse(compatible(column("SMALLINT UNSIGNED"), column("int2"), TDENGINE, POSTGRESQL));
        assertTrue(compatible(column("INT UNSIGNED"), column("int8"), TDENGINE, POSTGRESQL));
        assertFalse(compatible(column("INT UNSIGNED"), column("int4"), TDENGINE, POSTGRESQL));
        assertFalse(compatible(column("BIGINT UNSIGNED"), column("int8"), TDENGINE, POSTGRESQL));
        assertTrue(compatible(column("BIGINT UNSIGNED"), decimal(20, 0), TDENGINE, POSTGRESQL));
        assertFalse(compatible(column("BIGINT UNSIGNED"), decimal(19, 0), TDENGINE, POSTGRESQL));
        // MySQL 系没有登记无符号类型，仍被拒绝。
        assertFalse(compatible(column("BIGINT UNSIGNED"), decimal(20, 0), MYSQL, POSTGRESQL));
        assertFalse(compatible(column("INT UNSIGNED"), column("INT UNSIGNED"), MYSQL, MYSQL));
        assertFalse(compatible(column("INT UNSIGNED"), column("BIGINT"), TIDB, TIDB));
        assertFalse(compatible(column("INT(10) UNSIGNED ZEROFILL"), column("bigint"), MYSQL, MYSQL));
        assertTrue(compatible(typedDecimal("DECIMAL", 18, 4), decimal(18, 4), TDENGINE, POSTGRESQL));
        assertTrue(compatible(column("FLOAT"), column("float4"), TDENGINE, POSTGRESQL));
        assertTrue(compatible(column("DOUBLE"), column("float8"), TDENGINE, POSTGRESQL));
        assertFalse(compatible(column("DOUBLE"), column("float4"), TDENGINE, POSTGRESQL));
        assertTrue(compatible(column("BOOL"), column("bool"), TDENGINE, POSTGRESQL));
        // NCHAR 按字符计长，VARCHAR（元数据里叫 BINARY）按字节；按字节计长的目标按每个字符 4 字节估算。
        assertTrue(compatible(sized("NCHAR", 20), sized("varchar", 20), TDENGINE, POSTGRESQL));
        assertFalse(compatible(sized("NCHAR", 20), sized("varchar", 19), TDENGINE, POSTGRESQL));
        assertTrue(compatible(sized("BINARY", 40), sized("varchar", 40), TDENGINE, POSTGRESQL));
        assertTrue(compatible(sized("NCHAR", 20), column("text"), TDENGINE, POSTGRESQL));
        assertFalse(compatible(sized("NCHAR", 20), sized("VARCHAR", 40), TDENGINE, DORIS));
        assertTrue(compatible(sized("NCHAR", 20), sized("VARCHAR", 80), TDENGINE, DORIS));
        assertFalse(compatible(column("VARBINARY"), column("bytea"), TDENGINE, POSTGRESQL));
        assertFalse(compatible(column("GEOMETRY"), column("text"), TDENGINE, POSTGRESQL));
    }

    @Test
    void influxdbSourcesNeedNanosecondTargetsForTimeAndNeverReadUnsignedFields() {
        // 实测 InfluxDB 3 Core 3.12.3：标签和字符串字段不限长度，integer 是 64 位整数，float 是双精度浮点。
        assertTrue(compatible(column("tag"), column("text"), INFLUXDB3, POSTGRESQL));
        assertTrue(compatible(column("string"), column("LONGTEXT"), INFLUXDB3, MYSQL));
        assertFalse(compatible(column("string"), sized("varchar", 255), INFLUXDB3, POSTGRESQL));
        assertTrue(compatible(column("integer"), column("int8"), INFLUXDB3, POSTGRESQL));
        assertFalse(compatible(column("integer"), column("int4"), INFLUXDB3, POSTGRESQL));
        assertTrue(compatible(column("float"), column("float8"), INFLUXDB3, POSTGRESQL));
        assertFalse(compatible(column("float"), column("float4"), INFLUXDB3, POSTGRESQL));
        assertTrue(compatible(column("boolean"), column("bool"), INFLUXDB3, POSTGRESQL));
        // time 是纳秒精度：写入 6 位小数秒的目标会被四舍五入，只接收能保存 9 位的目标。
        assertFalse(compatible(column("time"), scaled("timestamp", 6), INFLUXDB3, POSTGRESQL));
        assertFalse(compatible(column("time"), scaled("DATETIME", 6), INFLUXDB3, MYSQL));
        assertTrue(compatible(column("time"), scaled("TIMESTAMP", 9), INFLUXDB3, ORACLE));
        assertTrue(compatible(column("time"), scaled("TIMESTAMP", 9), INFLUXDB3, DB2));
        assertFalse(compatible(column("time"), scaled("DateTime64(9)", 9), INFLUXDB3, CLICKHOUSE));
        // uinteger 被驱动按有符号 64 位读出，超过 2^63-1 的值变成负数。
        assertFalse(compatible(column("uinteger"), decimal(20, 0), INFLUXDB3, POSTGRESQL));
        assertFalse(compatible(column("uinteger"), column("int8"), INFLUXDB3, POSTGRESQL));
    }

    @Test
    void unregisteredProductsAndLooselyTypedSourcesAreRejected() {
        assertFalse(compatible(column("int"), column("int"), MONGODB, MYSQL));
        assertFalse(compatible(column("int"), column("int"), MYSQL, MONGODB));
        // 实测 SQLite 声明为 INTEGER、INT 的列按 32 位读出并静默截断：来源只接受 BIGINT，三种声明都可以写入。
        assertFalse(compatible(column("INTEGER"), column("bigint"), SQLITE3, MYSQL));
        assertFalse(compatible(column("INT"), column("INT"), SQLITE3, SQLITE3));
        assertTrue(compatible(column("BIGINT"), column("bigint"), SQLITE3, MYSQL));
        assertTrue(compatible(column("int8"), column("INTEGER"), POSTGRESQL, SQLITE3));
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

    @Test
    void sybaseIsReadWithItsOwnTypesAndWithoutTimeColumns() {
        // 实测 Sybase ASE 16.0 SP02、jConnect 16.0 SP02：UNIVARCHAR 是 UTF-16，VARCHAR 用服务器字符集按字节计长。
        assertTrue(compatible(sized("univarchar", 50), sized("varchar", 50), SYBASE, POSTGRESQL));
        assertFalse(compatible(sized("univarchar", 51), sized("varchar", 50), SYBASE, POSTGRESQL));
        assertTrue(compatible(sized("varchar", 50), sized("varchar", 50), SYBASE, POSTGRESQL));
        assertTrue(compatible(column("unitext"), column("text"), SYBASE, POSTGRESQL));
        assertTrue(compatible(column("double precision"), column("float8"), SYBASE, POSTGRESQL));
        assertTrue(compatible(column("date"), column("date"), SYBASE, POSTGRESQL));
        assertTrue(compatible(column("bit"), column("bool"), SYBASE, POSTGRESQL));
        // 这一版驱动读不出时间类型，无符号 TINYINT 的大值读取溢出，都不登记。
        assertFalse(compatible(scaled("datetime", 3), scaled("timestamp", 6), SYBASE, POSTGRESQL));
        assertFalse(compatible(scaled("bigdatetime", 6), scaled("timestamp", 6), SYBASE, POSTGRESQL));
        assertFalse(compatible(column("smalldatetime"), scaled("timestamp", 6), SYBASE, POSTGRESQL));
        assertFalse(compatible(column("tinyint"), column("int2"), SYBASE, POSTGRESQL));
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

    /** 只带元数据精度的列：MySQL 系不带 (M,D) 的 FLOAT、DOUBLE 精度分别是 12、22。 */
    private static DatabaseTableColumnRespVO precise(String type, int precision) {
        var column = column(type);
        column.setPrecision(precision);
        return column;
    }

    /** 元数据小数秒位数为 0、只有显示长度的时间列。 */
    private static DatabaseTableColumnRespVO displayed(String type, int length) {
        var column = scaled(type, 0);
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
