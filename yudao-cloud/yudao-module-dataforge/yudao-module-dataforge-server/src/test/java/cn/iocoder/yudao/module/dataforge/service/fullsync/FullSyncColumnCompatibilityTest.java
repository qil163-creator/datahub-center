package cn.iocoder.yudao.module.dataforge.service.fullsync;

import cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum;
import cn.iocoder.yudao.module.dataforge.controller.admin.database.vo.DatabaseTableColumnRespVO;
import org.junit.jupiter.api.Test;

import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.DORIS;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.MARIADB;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.MYSQL;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.POSTGRESQL;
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
        assertFalse(compatible(column("date"), column("date"), POSTGRESQL, MYSQL));
        assertTrue(compatible(sized("varchar", 255), column("text"), MYSQL, POSTGRESQL));
        assertTrue(compatible(sized("varchar", 32), sized("varchar", 64), MYSQL, POSTGRESQL));
        assertFalse(compatible(sized("varchar", 32), sized("varchar", 64), POSTGRESQL, MYSQL));
        assertFalse(compatible(column("datetime"), column("timestamp"), MYSQL, POSTGRESQL));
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
    void dorisIsNotASourceAndStillHonoursNullabilityRules() {
        assertFalse(compatible(column("BIGINT"), column("int8"), DORIS, POSTGRESQL));
        assertFalse(compatible(column("BIGINT"), column("BIGINT"), DORIS, DORIS));
        var required = column("BIGINT");
        required.setNullable(false);
        assertFalse(compatible(column("int8"), required, POSTGRESQL, DORIS));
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
