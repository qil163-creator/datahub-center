package cn.iocoder.yudao.module.dataforge.service.fullsync;

import cn.iocoder.yudao.framework.dbswitch.common.type.ProductTypeEnum;
import cn.iocoder.yudao.framework.dbswitch.data.runtime.DbSwitchRuntime;
import cn.iocoder.yudao.framework.etl.core.connection.EtlConnectionInfo;
import cn.iocoder.yudao.framework.etl.core.connection.EtlTableReference;
import cn.iocoder.yudao.module.dataforge.controller.admin.fullsync.vo.FullSyncWizardConfigVO;
import cn.iocoder.yudao.module.dataforge.service.etl.EtlConnectionResolverAdapter;
import jakarta.annotation.Resource;
import org.springframework.stereotype.Component;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.util.ArrayList;
import java.util.List;

/**
 * 实时同步发布和启动前，只读核对来源库的 CDC 前置条件。
 *
 * <p>日志配置和表级设置不满足时作业一定无法读取变更，直接拦截；复制权限只作提示，
 * 因为实际读取使用 Worker 连接绑定里的账号，可能与平台登记的账号不同。不创建复制槽，也不读取业务行。</p>
 */
@Component
class FullSyncCdcPrecheck {

    private static final int TIMEOUT_SECONDS = 10;
    private static final int LISTED_TABLES = 10;

    @Resource
    private EtlConnectionResolverAdapter connections;

    @Resource
    private DbSwitchRuntime dbSwitch;

    /** problems 阻止发布和启动，notices 只提示。 */
    record Result(List<String> problems, List<String> notices) {
    }

    Result check(FullSyncWizardConfigVO config) {
        EtlConnectionInfo source = connections.resolve(config.getSourceDatabaseId());
        ProductTypeEnum product = source.getProductType();
        var problems = new ArrayList<String>();
        var notices = new ArrayList<String>();
        try (Connection connection = dbSwitch.openConnection(product, null, source.getJdbcUrl(),
                source.getUsername(), source.getPassword())) {
            var database = dbSwitch.products().metadata(product);
            try {
                var readiness = database.probeCdcReadiness(connection, TIMEOUT_SECONDS);
                if (readiness == null) {
                    notices.add("未取得来源库完整的日志配置和复制权限信息，请按部署文档人工确认");
                } else {
                    if (!readiness.logConfigurationReady()) {
                        problems.add(logRequirement(product));
                    }
                    if (!readiness.accountPrivilegeReady()) {
                        notices.add(privilegeNotice(product));
                    }
                }
            } catch (SQLFeatureNotSupportedException unverified) {
                notices.add("未能核对来源库的日志配置和复制权限，请按部署文档人工确认");
            }
            try {
                String schema = null;
                var tables = new ArrayList<String>();
                for (String name : config.getSourceSelectedTables()) {
                    var reference = EtlTableReference.resolve(source, name, null);
                    schema = reference.schema();
                    tables.add(reference.table());
                }
                var missing = database.probeCdcTablesWithoutFullRowImage(connection, schema, tables, TIMEOUT_SECONDS);
                if (!missing.isEmpty()) {
                    problems.add(rowImageRequirement(product, missing));
                }
            } catch (SQLFeatureNotSupportedException none) {
                // 该产品没有需要逐表核对的设置。
            }
        } catch (SQLException failure) {
            // 驱动错误可能回显连接地址或账号，只给出结论。
            problems.add("无法连接来源库核对 CDC 前置条件，请检查来源连接后重试");
        }
        return new Result(List.copyOf(problems), List.copyOf(notices));
    }

    private static String logRequirement(ProductTypeEnum product) {
        return switch (product) {
            case MYSQL -> "来源库未满足 CDC 日志要求：需开启 binlog（log_bin=ON），并设置 binlog_format=ROW、binlog_row_image=FULL";
            case POSTGRESQL -> "来源库未满足 CDC 日志要求：需设置 wal_level=logical，且 max_replication_slots、max_wal_senders 大于 0";
            default -> "来源库未满足 CDC 日志要求，请按部署文档开启变更日志";
        };
    }

    private static String privilegeNotice(ProductTypeEnum product) {
        String grant = switch (product) {
            case MYSQL -> "REPLICATION SLAVE、REPLICATION CLIENT 权限";
            case POSTGRESQL -> "REPLICATION 角色属性";
            default -> "复制权限";
        };
        return "平台登记的来源账号没有" + grant + "；请确认 Worker 连接绑定里的来源账号已授权，否则启动后会失败";
    }

    private static String rowImageRequirement(ProductTypeEnum product, List<String> tables) {
        String names = String.join("、", tables.subList(0, Math.min(tables.size(), LISTED_TABLES)))
                + (tables.size() > LISTED_TABLES ? " 等 " + tables.size() + " 张表" : "");
        if (product == ProductTypeEnum.POSTGRESQL) {
            return "以下来源表需先执行 ALTER TABLE <表名> REPLICA IDENTITY FULL，否则无法同步更新和删除：" + names;
        }
        return "以下来源表的变更日志不包含完整旧行，无法同步更新和删除：" + names;
    }
}
