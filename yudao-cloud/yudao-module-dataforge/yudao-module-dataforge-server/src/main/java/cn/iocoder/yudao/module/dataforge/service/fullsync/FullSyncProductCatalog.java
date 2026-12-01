package cn.iocoder.yudao.module.dataforge.service.fullsync;

import cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum;
import cn.iocoder.yudao.framework.dbswitch.data.runtime.DbSwitchRuntime;
import cn.iocoder.yudao.framework.dbswitch.spi.DatabaseOperation;
import cn.iocoder.yudao.framework.dbswitch.spi.DbSwitchProductDescriptor;
import cn.iocoder.yudao.framework.dbswitch.spi.OperationCapability;
import cn.iocoder.yudao.module.dataforge.controller.admin.databasetype.vo.DatabaseTypeListReqVO;
import cn.iocoder.yudao.module.dataforge.service.database.ConnectionSettings;
import cn.iocoder.yudao.module.dataforge.service.databasetype.DatabaseTypeService;
import cn.iocoder.yudao.module.dataforge.service.integration.IntegrationRuntimeProperties;
import jakarta.annotation.Resource;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiPredicate;
import java.util.stream.Collectors;

import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.DORIS;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.MARIADB;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.MYSQL;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.POSTGRESQL;

/** 按已启用的连接器与真实产品能力公开对应方向。 */
@Component
public class FullSyncProductCatalog {

    private static final Set<String> TABLE_CATEGORIES = Set.of("RELATIONAL", "ANALYTICAL", "TIME_SERIES");
    private static final Set<ProductTypeEnum> DATAX_DORIS_SOURCES = Set.of(POSTGRESQL, MYSQL, MARIADB);
    private static final Set<ProductTypeEnum> SEATUNNEL_JDBC = Set.of(POSTGRESQL, MYSQL, MARIADB);

    @Resource
    private DatabaseTypeService databaseTypes;

    @Resource
    private DbSwitchRuntime dbSwitch;

    @Resource
    private IntegrationRuntimeProperties properties;

    public List<String> dataxDorisWorkerGroups() {
        return properties.eligibleWorkerGroups(properties.getDataxDorisWorkerGroups(), properties.getDataxDorisDatabaseIds());
    }

    public List<String> seaTunnelWorkerGroups() {
        Long environment = properties.getEngineEnvironmentCodes().get("SEATUNNEL");
        if (environment == null || environment <= 0) {
            return List.of();
        }
        return properties.eligibleWorkerGroups(properties.getSeaTunnelWorkerGroups(), properties.getSeaTunnelDatabaseIds());
    }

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
        if ("SEATUNNEL".equals(engine)) {
            var jdbc = connectors.stream().filter(SEATUNNEL_JDBC::contains).toList();
            return matrix(jdbc, jdbc, List.of(), (source, target) -> true);
        }
        if ("DATAX".equals(engine)) {
            var sources = connectors.stream().filter(FullSyncDataxAdapter.sourceProducts()::contains).toList();
            boolean dorisEnabled = !dataxDorisWorkerGroups().isEmpty();
            var targets = connectors.stream().filter(product -> FullSyncDataxAdapter.targetProducts().contains(product)
                    || dorisEnabled && product == DORIS).toList();
            return matrix(sources, targets, targets.stream().filter(product -> product == POSTGRESQL).toList(),
                    (source, target) -> target == DORIS ? DATAX_DORIS_SOURCES.contains(source)
                            : FullSyncDataxAdapter.supportsPair(source, target, false));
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
