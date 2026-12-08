package cn.iocoder.yudao.module.dataforge.service.fullsync;

import cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum;
import cn.iocoder.yudao.framework.dbswitch.data.runtime.DbSwitchRuntime;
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
import java.util.stream.Collectors;

import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.DORIS;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.MARIADB;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.MYSQL;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.POSTGRESQL;

/** 按已启用的连接器与 SeaTunnel 受管启动器的真实能力公开整库同步方向。 */
@Component
public class FullSyncProductCatalog {

    /** 整库同步唯一的执行引擎，同时是 DS 环境配置 engine-environment-codes 的键。 */
    public static final String ENGINE = "SEATUNNEL";

    private static final Set<String> TABLE_CATEGORIES = Set.of("RELATIONAL", "ANALYTICAL", "TIME_SERIES");
    /** 受管启动器已适配驱动、标识符引用、追加和按主键写入语句的产品。 */
    private static final Set<ProductTypeEnum> SEATUNNEL_JDBC = Set.of(POSTGRESQL, MYSQL, MARIADB);
    /** 只能作为目标：启动器用 SeaTunnel Doris 写入连接器经 Stream Load 导入，未适配读取。 */
    private static final Set<ProductTypeEnum> SEATUNNEL_SINK_ONLY = Set.of(DORIS);
    /** 官方 CDC 来源连接器覆盖、启动器已适配的产品；MariaDB 不在官方 CDC 支持范围内。 */
    private static final Set<ProductTypeEnum> SEATUNNEL_CDC_SOURCE = Set.of(MYSQL, POSTGRESQL);
    /** 实时同步由 JDBC 写入连接器按主键自动生成写入语句；MariaDB 与 Doris 的实时写入尚未核实。 */
    private static final Set<ProductTypeEnum> SEATUNNEL_CDC_TARGET = Set.of(MYSQL, POSTGRESQL);

    @Resource
    private DatabaseTypeService databaseTypes;

    @Resource
    private DbSwitchRuntime dbSwitch;

    @Resource
    private IntegrationRuntimeProperties properties;

    public List<String> seaTunnelWorkerGroups() {
        Long environment = properties.getEngineEnvironmentCodes().get(ENGINE);
        if (environment == null || environment <= 0) {
            return List.of();
        }
        return properties.eligibleWorkerGroups(properties.getSeaTunnelWorkerGroups(), properties.getSeaTunnelDatabaseIds());
    }

    /** 实时同步另需 Worker 部署 CDC 启动器并能访问常驻 Zeta 服务。 */
    public List<String> seaTunnelCdcWorkerGroups() {
        var deployed = properties.getSeaTunnelCdcWorkerGroups();
        return seaTunnelWorkerGroups().stream().filter(deployed::contains).toList();
    }

    public record Products(List<String> sourceProducts, List<String> targetProducts,
                           List<String> periodicTargetProducts, Map<String, List<String>> targetsBySource,
                           Map<String, List<String>> realtimeTargetsBySource) {

        public Products(List<String> sourceProducts, List<String> targetProducts,
                        List<String> periodicTargetProducts, Map<String, List<String>> targetsBySource) {
            this(sourceProducts, targetProducts, periodicTargetProducts, targetsBySource, Map.of());
        }

        boolean supports(ProductTypeEnum source, ProductTypeEnum target, boolean repeatable) {
            return source != null && target != null
                    && targetsBySource.getOrDefault(source.name(), List.of()).contains(target.name())
                    && (!repeatable || periodicTargetProducts.contains(target.name()));
        }

        boolean supportsRealtime(ProductTypeEnum source, ProductTypeEnum target) {
            return source != null && target != null
                    && realtimeTargetsBySource.getOrDefault(source.name(), List.of()).contains(target.name());
        }
    }

    public Products products() {
        var registry = dbSwitch.products();
        var request = new DatabaseTypeListReqVO();
        request.setStatus((short) 0);
        var enabled = databaseTypes.getDatabaseTypeList(request).stream()
                .filter(type -> TABLE_CATEGORIES.contains(Objects.toString(type.getCategoryCode(), ""))
                        && !ConnectionSettings.external(type))
                .map(type -> registry.resolve(type.getTypeCode()))
                .flatMap(Optional::stream)
                .distinct().sorted().toList();
        var sources = enabled.stream().filter(SEATUNNEL_JDBC::contains).map(Enum::name).toList();
        var targets = enabled.stream()
                .filter(product -> SEATUNNEL_JDBC.contains(product) || SEATUNNEL_SINK_ONLY.contains(product))
                .map(Enum::name).toList();
        // 每种目标都有按主键写入的方式（Doris 为 UNIQUE KEY 表），周期任务与手动任务的可选方向相同；
        // 具体表能否周期写入由编译器按主键和表模型核对。
        var realtimeTargets = enabled.stream().filter(SEATUNNEL_CDC_TARGET::contains).map(Enum::name).toList();
        var realtime = realtimeTargets.isEmpty() ? Map.<String, List<String>>of()
                : enabled.stream().filter(SEATUNNEL_CDC_SOURCE::contains).map(Enum::name)
                        .collect(Collectors.toUnmodifiableMap(source -> source, source -> realtimeTargets));
        return new Products(sources, targets, targets,
                sources.stream().collect(Collectors.toUnmodifiableMap(source -> source, source -> targets)), realtime);
    }
}
