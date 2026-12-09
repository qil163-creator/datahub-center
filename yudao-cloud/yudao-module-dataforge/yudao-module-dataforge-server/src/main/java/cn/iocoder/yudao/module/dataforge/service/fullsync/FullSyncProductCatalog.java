package cn.iocoder.yudao.module.dataforge.service.fullsync;

import cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum;
import cn.iocoder.yudao.framework.dbswitch.data.runtime.DbSwitchRuntime;
import cn.iocoder.yudao.module.dataforge.controller.admin.databasetype.vo.DatabaseTypeListReqVO;
import cn.iocoder.yudao.module.dataforge.service.database.ConnectionSettings;
import cn.iocoder.yudao.module.dataforge.service.databasetype.DatabaseTypeService;
import cn.iocoder.yudao.module.dataforge.service.integration.IntegrationRuntimeProperties;
import jakarta.annotation.Resource;
import org.springframework.stereotype.Component;

import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.CLICKHOUSE;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.DB2;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.DM;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.DORIS;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.GBASE8A;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.GREENPLUM;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.HIGHGO;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.HIVE;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.INFLUXDB3;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.KINGBASE;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.MARIADB;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.MYSQL;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.OCEANBASE;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.OPENGAUSS;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.ORACLE;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.OSCAR;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.POSTGRESQL;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.SQLITE3;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.SQLSERVER;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.SQLSERVER2000;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.STARROCKS;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.SYBASE;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.TDENGINE;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.TIDB;
import static cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum.UXDB;

/** 按已启用的连接器与 SeaTunnel 受管启动器的真实能力公开整库同步方向。 */
@Component
public class FullSyncProductCatalog {

    /** 整库同步唯一的执行引擎，同时是 DS 环境配置 engine-environment-codes 的键。 */
    public static final String ENGINE = "SEATUNNEL";

    private static final Set<String> TABLE_CATEGORIES = Set.of("RELATIONAL", "ANALYTICAL", "TIME_SERIES");
    /**
     * 受管启动器已登记驱动、JDBC 地址形态和标识符引用符的产品，经 SeaTunnel JDBC 连接器读写。
     * DB Switch 登记的 27 种产品中，只有文档存储 MongoDB、Elasticsearch 不在其中。
     */
    private static final Set<ProductTypeEnum> SEATUNNEL_PRODUCTS = EnumSet.of(MYSQL, MARIADB, TIDB, OCEANBASE,
            GBASE8A, DORIS, STARROCKS, CLICKHOUSE, HIVE, TDENGINE, INFLUXDB3, POSTGRESQL, GREENPLUM, KINGBASE,
            HIGHGO, UXDB, OPENGAUSS, OSCAR, DB2, DM, ORACLE, SQLSERVER, SQLSERVER2000, SYBASE, SQLITE3);
    /**
     * 只能读取的产品：Hive、TDengine、InfluxDB 3 没有适合逐行 INSERT 的写入方式；Sybase 的 jConnect 驱动不接受
     * SeaTunnel 写空值的方式（实测 16.0 SP02），含空值的行写不进去。
     */
    private static final Set<ProductTypeEnum> SEATUNNEL_READ_ONLY = EnumSet.of(HIVE, TDENGINE, INFLUXDB3, SYBASE);
    static final Set<ProductTypeEnum> CREATE_TARGETS = Set.of(DORIS, STARROCKS, CLICKHOUSE);
    /**
     * 周期任务可按主键写入的目标。MySQL 系和 PostgreSQL 系由启动器写 ON DUPLICATE KEY、ON CONFLICT 语句；
     * Oracle、达梦、SQL Server、DB2、openGauss 由 SeaTunnel 方言生成 MERGE 等语句；Doris 为 UNIQUE KEY 表。
     * 其余目标只能追加，只用于手动任务。
     */
    private static final Set<ProductTypeEnum> SEATUNNEL_PERIODIC_TARGET = EnumSet.of(MYSQL, MARIADB, TIDB, OCEANBASE,
            POSTGRESQL, KINGBASE, HIGHGO, UXDB, SQLITE3, OPENGAUSS, DB2, DM, ORACLE, SQLSERVER, DORIS);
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

        public List<String> autoCreateTargetProducts() {
            return targetProducts.stream().filter(name -> CREATE_TARGETS.contains(ProductTypeEnum.valueOf(name))).toList();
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
        var sources = enabled.stream()
                .filter(SEATUNNEL_PRODUCTS::contains)
                .map(Enum::name).toList();
        var targets = enabled.stream()
                .filter(product -> SEATUNNEL_PRODUCTS.contains(product) && !SEATUNNEL_READ_ONLY.contains(product))
                .map(Enum::name).toList();
        // 具体表能否周期写入还要由编译器按主键和表模型核对。
        var periodicTargets = enabled.stream().filter(SEATUNNEL_PERIODIC_TARGET::contains).map(Enum::name).toList();
        var realtimeTargets = enabled.stream().filter(SEATUNNEL_CDC_TARGET::contains).map(Enum::name).toList();
        var realtime = realtimeTargets.isEmpty() ? Map.<String, List<String>>of()
                : enabled.stream().filter(SEATUNNEL_CDC_SOURCE::contains).map(Enum::name)
                        .collect(Collectors.toUnmodifiableMap(source -> source, source -> realtimeTargets));
        return new Products(sources, targets, periodicTargets,
                sources.stream().collect(Collectors.toUnmodifiableMap(source -> source, source -> targets)), realtime);
    }
}
