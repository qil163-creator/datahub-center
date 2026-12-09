package cn.iocoder.yudao.framework.dbswitch.dbwriter;

import cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum;
import cn.iocoder.yudao.framework.dbswitch.product.kingbase.KingbaseProductProvider;
import cn.iocoder.yudao.framework.dbswitch.spi.DatabaseOperation;
import cn.iocoder.yudao.framework.dbswitch.spi.OperationCapability;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class KingbaseCopyWriterRefusalTest {
    @Test
    void copyIsDeclaredUnsupported() throws Exception {
        var kingbase = new KingbaseProductProvider().products().stream()
                .filter(product -> product.product() == ProductTypeEnum.KINGBASE)
                .findFirst().orElseThrow();
        var copy = kingbase.capabilities().get(DatabaseOperation.WRITE_COPY);
        assertEquals(OperationCapability.Status.UNSUPPORTED, copy.status());
        assertEquals("OPERATION_NOT_IMPLEMENTED", copy.reason());

        try (var input = KingbaseProductProvider.class.getClassLoader()
                .getResourceAsStream("META-INF/dbswitch/products/kingbase.json")) {
            assertNotNull(input);
            String json = new String(input.readAllBytes(), StandardCharsets.UTF_8);
            int marker = json.indexOf("\"WRITE_COPY\"");
            String block = json.substring(marker, json.indexOf('}', marker));
            assertTrue(block.contains("\"status\": \"UNSUPPORTED\""));
            assertTrue(block.contains("OPERATION_NOT_IMPLEMENTED"));
            assertFalse(block.contains("VERIFIED"));
        }
    }
}
