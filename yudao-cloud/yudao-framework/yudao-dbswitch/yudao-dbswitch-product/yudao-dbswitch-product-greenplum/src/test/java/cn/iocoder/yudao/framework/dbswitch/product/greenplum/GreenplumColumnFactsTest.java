package cn.iocoder.yudao.framework.dbswitch.product.greenplum;

import cn.iocoder.yudao.framework.dbswitch.core.model.ColumnDescription;
import org.junit.jupiter.api.Test;

import java.sql.SQLException;
import java.util.List;

import static cn.iocoder.yudao.framework.dbswitch.product.greenplum.ScriptedCatalog.row;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 用回放的目录行核对可空性和自增的补正，不代表实库验证；实库核对见 {@code GreenplumLegacyTablesGreenplum6Test}。 */
class GreenplumColumnFactsTest {

    private static final String GP6 = "PostgreSQL 9.4.24 (Greenplum Database 6.8.1 build commit:7118e8a) on x86_64-unknown-linux-gnu";

    private static final String GP7 = "PostgreSQL 12.12 (Greenplum Database 7.1.0 build dev) on x86_64-pc-linux-gnu";

    @Test
    void greenplum6NullabilityAndAutoIncrementComeFromTheCatalog() {
        // 驱动在 GPORCA 下把三个字段都报成「未知」，上层按可空、非自增记录。
        var columns = List.of(column("id"), column("name"), column("note"));
        var catalog = new ScriptedCatalog().on("SELECT pg_catalog.version()", row(GP6))
                .on("a.attnotnull OR (t.typtype='d' AND t.typnotnull)", row("note", false, false),
                        row("id", true, true), row("name", true, false));

        var result = GreenplumColumnFacts.apply(catalog.connection(), "app", "orders", columns, 30);

        assertSame(columns, result);
        assertFalse(columns.get(0).isNullable());
        assertTrue(columns.get(0).isAutoIncrement());
        assertFalse(columns.get(1).isNullable());
        assertFalse(columns.get(1).isAutoIncrement());
        assertTrue(columns.get(2).isNullable());
        assertEquals(2, catalog.issued().size());
        assertFalse(catalog.issued().get(1).contains("attidentity"));
    }

    @Test
    void greenplum7KeepsWhatTheDriverReported() {
        var columns = List.of(column("id"), column("name"));
        columns.get(0).setNullable(false);
        var catalog = new ScriptedCatalog().on("SELECT pg_catalog.version()", row(GP7));

        GreenplumColumnFacts.apply(catalog.connection(), "app", "orders", columns, 30);

        assertFalse(columns.get(0).isNullable());
        assertTrue(columns.get(1).isNullable());
        assertEquals(List.of("SELECT pg_catalog.version()"), catalog.issued());
    }

    @Test
    void greenplum6RefusesToGuessWhenTheCatalogDisagreesWithTheResultSet() {
        var catalog = new ScriptedCatalog().on("SELECT pg_catalog.version()", row(GP6))
                .on("a.attnotnull OR (t.typtype='d' AND t.typnotnull)", row("id", true, false));

        var failure = assertThrows(IllegalStateException.class, () -> GreenplumColumnFacts.apply(catalog.connection(),
                "app", "orders", List.of(column("id"), column("name")), 30));

        assertEquals("Greenplum 6 的表 app.orders 的字段与系统目录对不上（结果集 2 个，目录 1 个），无法确认可空性",
                failure.getMessage());
    }

    @Test
    void catalogFailureIsReportedWithItsSqlState() {
        var catalog = new ScriptedCatalog().on("SELECT pg_catalog.version()", row(GP6))
                .fail("a.attnotnull OR (t.typtype='d' AND t.typnotnull)",
                        new SQLException("ERROR: canceling statement due to statement timeout", "57014"));

        var failure = assertThrows(IllegalStateException.class, () -> GreenplumColumnFacts.apply(catalog.connection(),
                "app", "orders", List.of(column("id")), 30));

        assertEquals("读取 Greenplum 6.8 的表 app.orders 的字段可空性失败（SQLSTATE 57014）："
                + "ERROR: canceling statement due to statement timeout", failure.getMessage());
    }

    private static ColumnDescription column(String name) {
        var column = new ColumnDescription();
        column.setFieldName(name);
        column.setNullable(true);
        column.setAutoIncrement(false);
        return column;
    }
}
