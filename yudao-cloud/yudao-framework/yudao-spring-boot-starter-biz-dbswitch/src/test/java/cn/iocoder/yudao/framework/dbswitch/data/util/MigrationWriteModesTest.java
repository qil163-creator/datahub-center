package cn.iocoder.yudao.framework.dbswitch.data.util;

import cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum;
import cn.iocoder.yudao.framework.dbswitch.core.schema.mapping.LogicalColumn;
import cn.iocoder.yudao.framework.dbswitch.core.schema.mapping.LogicalType;
import cn.iocoder.yudao.framework.dbswitch.core.schema.mapping.TypeFidelity;
import cn.iocoder.yudao.framework.dbswitch.core.schema.mapping.TypeMappingIssue;
import cn.iocoder.yudao.framework.dbswitch.spi.DbSwitchProductRegistry;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

class MigrationWriteModesTest {

    @Test
    void legacyDefaultsKeepTruncateAndDrop() {
        assertThat(MigrationWriteModes.allowTruncate(Boolean.TRUE, null)).isTrue();
        assertThat(MigrationWriteModes.allowDrop(Boolean.TRUE, "")).isTrue();
        assertThat(MigrationWriteModes.failIfTargetExists(null)).isFalse();
        assertThat(MigrationWriteModes.failOnFieldReadError(null, Boolean.FALSE)).isTrue();
        assertThat(MigrationWriteModes.failOnFieldReadError(null, null)).isTrue();
    }

    @Test
    void createNewNeverTruncatesOrDropsAndFailsIfTargetExists() {
        assertThat(MigrationWriteModes.allowTruncate(Boolean.TRUE, MigrationWriteModes.CREATE_NEW)).isFalse();
        assertThat(MigrationWriteModes.allowDrop(Boolean.TRUE, MigrationWriteModes.CREATE_NEW)).isFalse();
        assertThat(MigrationWriteModes.failIfTargetExists(MigrationWriteModes.CREATE_NEW)).isTrue();
        assertThat(MigrationWriteModes.failOnMissingSource(MigrationWriteModes.CREATE_NEW)).isTrue();
        assertThat(MigrationWriteModes.failOnFieldReadError(MigrationWriteModes.CREATE_NEW, Boolean.FALSE)).isTrue();
    }

    @Test
    void strictCopyFailsOnFieldReadAndMissingColumns() {
        assertThat(MigrationWriteModes.failOnFieldReadError(MigrationWriteModes.STRICT_COPY, Boolean.FALSE)).isTrue();
        assertThat(MigrationWriteModes.failOnUnmatchedColumns(MigrationWriteModes.STRICT_COPY)).isTrue();
        assertThat(MigrationWriteModes.allowTruncate(Boolean.TRUE, MigrationWriteModes.STRICT_COPY)).isFalse();
    }

    @Test
    void existingDorisTableUsesScalarTypesWithoutGeneratedDuplicateKeySemantics() {
        var mapper = DbSwitchProductRegistry.discover().typeMappings().mapper(ProductTypeEnum.DORIS).orElseThrow();
        var generated = mapper.toNative(new LogicalColumn("id", new LogicalType.IntegerType(32, false), false,
                true, ProductTypeEnum.POSTGRESQL, "integer"));
        assertThat(generated.fidelity()).isEqualTo(TypeFidelity.LOSSY);
        assertThat(generated.value().typeSql()).isEqualTo("int");
        var losses = generated.issues().stream().filter(issue -> issue.severity() == TypeMappingIssue.Severity.LOSS)
                .map(TypeMappingIssue::code).collect(Collectors.toSet());
        assertThat(losses).containsExactly("KEY_UNIQUENESS_NOT_ENFORCED");
        for (String mode : List.of(MigrationWriteModes.APPEND_EXISTING, MigrationWriteModes.UPSERT_EXISTING)) {
            assertThat(MigrationWriteModes.acceptsGeneratedKeyLoss(ProductTypeEnum.DORIS, mode, losses)).isTrue();
            assertThat(MigrationWriteModes.acceptsGeneratedKeyLoss(ProductTypeEnum.DORIS, mode,
                    Set.of("KEY_UNIQUENESS_NOT_ENFORCED", "TEXT_KEY_EQUALITY_UNPROVEN"))).isFalse();
        }
        assertThat(MigrationWriteModes.acceptsGeneratedKeyLoss(ProductTypeEnum.DORIS,
                MigrationWriteModes.CREATE_NEW, losses)).isFalse();
        assertThat(MigrationWriteModes.acceptsGeneratedKeyLoss(ProductTypeEnum.POSTGRESQL,
                MigrationWriteModes.UPSERT_EXISTING, losses)).isFalse();
    }

}
