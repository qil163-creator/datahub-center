package cn.iocoder.yudao.module.dataforge.service.fullsync;

import cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum;
import cn.iocoder.yudao.framework.dbswitch.data.runtime.DbSwitchRuntime;
import cn.iocoder.yudao.framework.dbswitch.spi.DatabaseOperation;
import cn.iocoder.yudao.framework.dbswitch.spi.DbSwitchProductDescriptor;
import cn.iocoder.yudao.framework.dbswitch.spi.OperationCapability;
import cn.iocoder.yudao.module.dataforge.controller.admin.databasetype.vo.DatabaseTypeListReqVO;
import cn.iocoder.yudao.module.dataforge.service.database.ConnectionSettings;
import cn.iocoder.yudao.module.dataforge.service.databasetype.DatabaseTypeService;
import jakarta.annotation.Resource;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiPredicate;
import java.util.stream.Collectors;

/** 按已启用的连接器与真实产品能力公开对应方向。 */
@Component
public class FullSyncProductCatalog {

    private static final Set<String> TABLE_CATEGORIES = Set.of("RELATIONAL", "ANALYTICAL", "TIME_SERIES");

    @Resource
    private DatabaseTypeService databaseTypes;

    @Resource
    private DbSwitchRuntime dbSwitch;

    public record Products(List<String> sourceProducts, List<String> targetProducts,
                           List<String> periodicTargetProducts, Map<String, List<String>> targetsBySource) {
        boolean supports(ProductTypeEnum source, ProductTypeEnum target, boolean repeatable) {
            return source != null && target != null
                    && targetsBySource.getOrDefault(source.name(), List.of()).contains(target.name())
                    && (!repeatable || periodicTargetProducts.contains(target.name()));
        }
    }

    public Products products(String engine) {
        var registry = dbSwitch.products();
        var request = new DatabaseTypeListReqVO();
        request.setStatus((short) 0);
        var connectors = databaseTypes.getDatabaseTypeList(request).stream()
                .filter(type -> TABLE_CATEGORIES.contains(Objects.toString(type.getCategoryCode(), ""))
                        && !ConnectionSettings.external(type))
                .map(type -> registry.resolve(type.getTypeCode()))
                .flatMap(Optional::stream)
                .distinct().sorted().toList();
        if ("DATAX".equals(engine)) {
            var available = connectors.stream().filter(FullSyncDataxAdapter.products()::contains).toList();
            return matrix(available, available,
                    available.stream().filter(product -> product == ProductTypeEnum.POSTGRESQL).toList(),
                    (source, target) -> FullSyncDataxAdapter.supportsPair(source, target, false));
        }
        var descriptors = connectors.stream().map(registry::product)
                .filter(product -> available(product, DatabaseOperation.METADATA)).toList();
        var sources = descriptors.stream().filter(product -> available(product, DatabaseOperation.READ))
                .map(DbSwitchProductDescriptor::product).toList();
        var targets = descriptors.stream().filter(product -> available(product, DatabaseOperation.WRITE_INSERT))
                .map(DbSwitchProductDescriptor::product).toList();
        var periodic = descriptors.stream().filter(product -> available(product, DatabaseOperation.WRITE_UPSERT))
                .map(DbSwitchProductDescriptor::product).filter(targets::contains).toList();
        return matrix(sources, targets, periodic,
                (source, target) -> source == target || registry.typeMappings().supports(source, target));
    }

    private static Products matrix(List<ProductTypeEnum> sources, List<ProductTypeEnum> targets,
            List<ProductTypeEnum> periodic, BiPredicate<ProductTypeEnum, ProductTypeEnum> supported) {
        var pairs = sources.stream().collect(Collectors.toUnmodifiableMap(Enum::name, source ->
                targets.stream().filter(target -> supported.test(source, target)).map(Enum::name).toList()));
        return new Products(sources.stream().map(Enum::name).filter(source -> !pairs.get(source).isEmpty()).toList(),
                targets.stream().map(Enum::name).toList(), periodic.stream().map(Enum::name).toList(), pairs);
    }

    private static boolean available(DbSwitchProductDescriptor product, DatabaseOperation operation) {
        var status = product.capabilities().get(operation).status();
        return status == OperationCapability.Status.DECLARED || status == OperationCapability.Status.VERIFIED;
    }
}
