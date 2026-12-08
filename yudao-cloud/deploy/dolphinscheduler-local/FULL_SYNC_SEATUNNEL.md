# DolphinScheduler 的 SeaTunnel Worker

整库同步使用 SeaTunnel Zeta，由 DolphinScheduler 3.4.2 的原生 `SEATUNNEL` 节点调度，在实例中记录任务开始、成功、失败和停止。默认写入已建目标表。手动同步到 ClickHouse、Doris、StarRocks 时可以开启[自动建目标表](#自动建目标表)。

- **手动和周期任务**是批任务。DS Worker 以本机模式运行 SeaTunnel Zeta 3.0.0，逐表经 JDBC 读取来源库。Doris 目标使用 Stream Load，其余目标使用 JDBC。手动任务追加，周期任务按主键写入。各产品的读写能力见[支持的数据库产品](#支持的数据库产品)。
- **实时同步（CDC）**把 MySQL 或 PostgreSQL 的数据变更持续写入 MySQL 或 PostgreSQL。作业运行在常驻的 Zeta 服务上，DS 实例负责提交、守护和停止。安装和运维见[实时同步（CDC）](#实时同步cdc)。

## 安装整库同步 Worker

1. 在 Linux Worker 准备 Python 3.10 以上版本、`/opt/java17` 下的 Java 17 运行环境，以及可写的 `/dev/shm`。仓库本地 DS 镜像已包含 Python 和 Java 17。
2. 下载并验证 Apache SeaTunnel 3.0.0 发行包，解压到 Worker 的 `/opt/seatunnel`。用发行包的插件安装器安装 `connector-jdbc`，把实际用到的数据库的 JDBC 驱动放到发行包的 `lib/` 下，驱动类见[支持的数据库产品](#支持的数据库产品)。商业数据库和国产数据库的驱动从厂商获取，内网环境从制品库离线拷贝。需要写入 Doris 时再安装 `connector-doris`，并保留 MySQL Connector/J（连接器用它经 FE 查询端口核对目标表）。 [SeaTunnel Zeta 安装文档](https://seatunnel.apache.org/docs/3.0.0/engines/zeta/download-seatunnel/) · [JDBC 驱动要求](https://seatunnel.apache.org/docs/3.0.0/connectors/sink/Jdbc/) · [Doris 写入连接器](https://seatunnel.apache.org/docs/3.0.0/connectors/sink/Doris/)
3. 把仓库的 `seatunnel-full-sync-run.py` 以 `0755` 安装到 `/opt/datahub/seatunnel/bin/seatunnel.sh`。独立部署时，在制品构建机用 JDK 17 执行 `javac --release 8 -encoding UTF-8 -d . TargetTableJdbc.java`，将生成的 `TargetTableJdbc.class` 以 `0644` 安装到启动器同目录。Worker 使用 Java 17 和 `/opt/seatunnel/lib/` 里的目标库驱动运行该辅助程序。在整库同步使用的 DS 环境设置 `SEATUNNEL_HOME=/opt/datahub/seatunnel`。DS 的原生任务识别 `seatunnel.sh` 文件名，受管入口调用位于 `/opt/seatunnel` 的官方发行包。将运行入口、辅助程序、发行包和驱动设置为 DS 执行用户只读。
4. 把数据连接绑定文件以只读方式放到 `/opt/datahub/seatunnel/conf/connections.json`。仅限指定执行用户或其专用用户组读取文件，使用来源只读账号和目标必要写权限。

使用现有本地 Compose 时，设置 `DS_SEATUNNEL_HOME` 为已准备的发行包目录，`DS_SEATUNNEL_CONNECTIONS_FILE` 为绑定文件绝对路径。使用 `-f compose.yaml -f compose.seatunnel.yaml` 和 `up -d --build` 重新构建 Worker 镜像，镜像会编译并安装辅助类，Compose 只读挂载启动器。部署集群时为所选 Worker 分组内的每个 Worker 安装同一版本和绑定。

## 数据连接绑定

JSON 对象的键是数据中台连接编号，`product` 填产品代码，`jdbcUrl` 按该产品的地址形态填写，用户名和密码单独填入绑定文件。`schemas` 声明该连接允许访问的库或模式，须包含平台连接上登记的那一个：

- 库即模式的产品（MySQL、MariaDB、TiDB、OceanBase、GBase 8a、Doris、StarRocks、ClickHouse、Hive）填库名，JDBC 地址也须指向同一个库。
- 库内另有模式的产品，库名写在 JDBC 地址里（达梦的地址可以不带库名），`schemas` 填模式或属主：PostgreSQL、Greenplum、人大金仓、瀚高、优炫、openGauss 填模式名（如 `public`），Oracle、达梦、神通、DB2 填属主（通常是大写），SQL Server、Sybase 填 `dbo` 等模式，SQLite 填 `main`。

JDBC 地址不能带账号、口令或令牌参数。MySQL 协议的地址（MySQL、MariaDB、TiDB、OceanBase、GBase 8a、Doris、StarRocks）还不能带 `serverTimezone`、`connectionTimeZone`、`timezone`、`sessionVariables`、`jdbcCompliantTruncation` 等参数：实测 `serverTimezone=GMT%2B8` 会让写入 MySQL 的 `DATETIME` 整体偏移 8 小时，`jdbcCompliantTruncation=false` 会去掉驱动给会话加的严格模式，越界的值不再报错。平台连接的地址模板默认带有 `serverTimezone=GMT%2B8`，抄到绑定文件时要去掉。

```json
{
  "101": {
    "product": "POSTGRESQL",
    "schemas": ["public"],
    "jdbcUrl": "jdbc:postgresql://postgres.internal:5432/source_db",
    "username": "sync_read",
    "password": "replace-with-source-password"
  },
  "102": {
    "product": "MARIADB",
    "schemas": ["target_db"],
    "jdbcUrl": "jdbc:mariadb://mariadb.internal:3306/target_db",
    "username": "sync_write",
    "password": "replace-with-target-password"
  }
}
```

Doris 目标的绑定多一个 `dorisFeNodes`，填同一集群 FE 的 HTTP `host:port`（1 至 16 个）。`jdbcUrl` 使用 MySQL 协议指向 FE 查询端口和目标库，库名须与 `schemas` 一致。目标账号需要查表和 Stream Load 权限。Worker 要能访问 FE 的 HTTP 端口、查询端口，以及 FE 重定向到的每个 BE 的 HTTP 端口。

```json
{
  "103": {
    "product": "DORIS",
    "schemas": ["ods"],
    "jdbcUrl": "jdbc:mysql://doris-fe.internal:9030/ods",
    "username": "sync_load",
    "password": "replace-with-doris-password",
    "dorisFeNodes": ["doris-fe.internal:8030"]
  }
}
```

## 支持的数据库产品

DB Switch 登记的 27 种产品中，整库同步支持 23 种：22 种可以选作来源（ClickHouse 除外），22 种可以选作手动追加的目标（Hive 除外）。MongoDB 和 Elasticsearch 是文档存储，没有固定的表和字段，不在整库同步的范围内。TDengine 和 InfluxDB 3 暂不支持，原因见表后。

「核对情况」中的**已实测**表示在列出的数据库版本上，用含中文、表情符号、空字符串、空值、日期和时间边界值、64 位整数和浮点极端值的表跑过表中标为支持的读取、追加和按主键写入，并逐列比对过结果。**待验收**表示规则只依据产品文档整理，仍需在部署环境用一张小表跑通同步并核对数据。

| 产品（代码） | 读取 | 手动追加 | 周期按主键写入 | JDBC 地址形态 | 驱动类 | 核对情况 |
| --- | --- | --- | --- | --- | --- | --- |
| MySQL（`MYSQL`） | 支持 | 支持 | `ON DUPLICATE KEY UPDATE` | `jdbc:mysql://主机:端口/库` | `com.mysql.cj.jdbc.Driver` | 已实测（8.0） |
| PostgreSQL（`POSTGRESQL`） | 支持 | 支持 | `ON CONFLICT` | `jdbc:postgresql://主机:端口/库` | `org.postgresql.Driver` | 已实测（16） |
| MariaDB（`MARIADB`） | 支持 | 支持 | `ON DUPLICATE KEY UPDATE` | `jdbc:mariadb://主机:端口/库` | `org.mariadb.jdbc.Driver` | 已实测（11.4，驱动 3.5.10） |
| TiDB（`TIDB`） | 支持 | 支持 | `ON DUPLICATE KEY UPDATE` | `jdbc:mysql://主机:端口/库` | `com.mysql.cj.jdbc.Driver` | 已实测（8.5） |
| OceanBase（`OCEANBASE`，仅 MySQL 租户） | 支持 | 支持 | `ON DUPLICATE KEY UPDATE` | `jdbc:oceanbase://主机:端口/库` | `com.oceanbase.jdbc.Driver` | 已实测（社区版 4.4，驱动 2.4.12） |
| GBase 8a（`GBASE8A`） | 支持 | 支持 | 不支持 | `jdbc:gbase://主机:端口/库` | `com.gbase.jdbc.Driver` | 待验收 |
| Doris（`DORIS`） | 支持 | Stream Load | UNIQUE KEY 表按键覆盖 | `jdbc:mysql://FE主机:查询端口/库` | `com.mysql.cj.jdbc.Driver` | 已实测（4.0.8）；另已验证 SeaTunnel 手动建表、Stream Load 写入及固定字段回读 |
| StarRocks（`STARROCKS`） | 支持 | DUPLICATE KEY 表 JDBC 追加 | 不支持 | `jdbc:mysql://FE主机:查询端口/库` | `com.mysql.cj.jdbc.Driver` | 读取、追加已实测（3.5）；Worker 建表和固定值已实测。平台核对受元数据缺口限制，见表后 |
| ClickHouse（`CLICKHOUSE`） | 不支持 | 支持 | 不支持 | `jdbc:clickhouse://主机:端口/库` | `com.clickhouse.jdbc.ClickHouseDriver` | 追加已实测（25.8，驱动 0.5.0）；Worker 建表和固定值已实测 |
| Hive（`HIVE`） | 支持 | 不支持 | 不支持 | `jdbc:hive2://主机:端口/库` | `org.apache.hive.jdbc.HiveDriver` | 读取已实测（4.1，hive-jdbc 4.1.0 standalone） |
| Greenplum（`GREENPLUM`） | 支持 | 支持 | 不支持 | `jdbc:postgresql://主机:端口/库` | `org.postgresql.Driver` | 待验收 |
| 人大金仓（`KINGBASE`） | 支持 | 支持 | `ON CONFLICT` | `jdbc:kingbase8://主机:端口/库` | `com.kingbase8.Driver` | 待验收 |
| 瀚高（`HIGHGO`） | 支持 | 支持 | `ON CONFLICT` | `jdbc:highgo://主机:端口/库` | `com.highgo.jdbc.Driver` | 待验收 |
| 优炫（`UXDB`） | 支持 | 支持 | `ON CONFLICT` | `jdbc:uxdb://主机:端口/库` | `com.uxsino.uxdb.Driver` | 待验收 |
| openGauss（`OPENGAUSS`） | 支持 | 支持 | SeaTunnel 生成 `ON DUPLICATE KEY UPDATE` | `jdbc:opengauss://主机:端口/库` | `org.opengauss.Driver` | 待验收 |
| 神通（`OSCAR`） | 支持 | 支持 | 不支持 | `jdbc:oscar://主机:端口/库` | `com.oscar.Driver` | 待验收 |
| DB2（`DB2`） | 支持 | 支持 | SeaTunnel 生成 `MERGE` | `jdbc:db2://主机:端口/库` | `com.ibm.db2.jcc.DB2Driver` | 待验收 |
| 达梦（`DM`） | 支持 | 支持 | SeaTunnel 生成 `MERGE` | `jdbc:dm://主机:端口` | `dm.jdbc.driver.DmDriver` | 待验收 |
| Oracle（`ORACLE`） | 支持 | 支持 | SeaTunnel 生成 `MERGE` | `jdbc:oracle:thin:@主机:端口:SID` 或 `jdbc:oracle:thin:@//主机:端口/服务名` | `oracle.jdbc.driver.OracleDriver` | 已实测（Free 23.26，ojdbc11 23.26） |
| SQL Server（`SQLSERVER`） | 支持 | 支持 | SeaTunnel 生成 `MERGE` | `jdbc:sqlserver://主机:端口;databaseName=库` | `com.microsoft.sqlserver.jdbc.SQLServerDriver` | 已实测（2022，mssql-jdbc 13.4） |
| SQL Server 2000/2005（`SQLSERVER2000`） | 支持 | 支持 | 不支持（没有 `MERGE`） | 同上 | 同上 | 待验收 |
| Sybase（`SYBASE`） | 支持 | 支持 | 不支持 | `jdbc:sybase:Tds:主机:端口/库` | `com.sybase.jdbc4.jdbc.SybDriver` | 待验收 |
| SQLite（`SQLITE3`） | 支持 | 支持 | `ON CONFLICT` | `jdbc:sqlite:/绝对路径` | `org.sqlite.JDBC` | 已实测（sqlite-jdbc 3.49） |

暂不支持的产品（向导里不可选，启动器也不接受）：

- **TDengine**：`taos-jdbcdriver` 3.10.0（WebSocket）在语句执行前给不出结果集结构，SeaTunnel 的 Jdbc 来源启动即失败；它又没有适合逐行 `INSERT` 的写入方式。
- **InfluxDB 3**：Arrow Flight SQL 驱动 18.1.0 需要给引擎 JVM 加 `--add-opens=java.base/java.nio=ALL-UNNAMED`；加上后 `time` 列读取仍失败（SeaTunnel 通用方言按 `LocalDateTime` 取值，驱动不支持），而且作业失败后引擎进程不退出。
- **ClickHouse 作为来源**：`clickhouse-jdbc` 0.5.0 与 TDengine 的驱动有同样的问题，所以 ClickHouse 只作为目标。

要支持这三项，需要换用 SeaTunnel 各自的专用连接器或更新的驱动，并重新验收。

各产品的补充说明（标「实测」的来自上表所列版本的比对结果）：

- **OceanBase** 只适配 MySQL 租户，Oracle 租户的任务会因为标识符引用方式不同而执行失败。实测它的驱动默认把写入的时间从引擎进程的时区换算到服务端时区（服务端为东八区时 `DATETIME` 整体多 8 小时），启动器已固定附带 `serverTimezone=UTC` 使读写都按字面值，绑定文件里不需要也不能再写时区参数。
- **StarRocks** 手动写入前须能读取 `information_schema.tables_config` 并确认目标是 DUPLICATE KEY 明细表。DB Switch 读 StarRocks 的元数据有三处缺口：非空字段被报成可空、`DATETIME` 的小数秒位数报成 0、明细表的排序键被报成主键。整库同步因此把 StarRocks 的 `DATETIME` 固定按 6 位小数秒核对；StarRocks 作为来源时字段都按可空处理，不能写入目标的非空字段（含主键），也就不能用于周期任务；`BOOLEAN` 被报成 `TINYINT`，不能同步。
- **Hive** 只作为来源。Hive 的字段都是可空的，不能写入目标的非空字段。实测用的是 hive-jdbc 的 standalone 包，放在单独一份引擎目录里，没有和其他驱动放在同一个 `lib` 下验证共存。
- **Greenplum、GBase 8a、ClickHouse、神通、SQL Server 2000/2005、Sybase** 作为目标时只能追加，只用于手动任务；向导会在选择周期执行时提示。
- **Oracle、SQL Server** 的按主键写入由 SeaTunnel 的方言生成 `MERGE`，已实测。**达梦、DB2、openGauss** 的方言生成的语句尚未在真实库上执行过。
- **SQLite** 的库文件须放在每台 Worker 的同一路径上。SQLite 不强制列类型，来源表要自行保证列值与声明的类型一致。实测声明为 `INTEGER`、`INT` 的列被按 32 位读取，超出范围的值被静默截断，所以来源表的整数列须声明为 `BIGINT`；作为目标时三种声明都能完整保存 64 位整数。SQLite 里除 `INTEGER PRIMARY KEY` 外的主键字段默认可空，来源表的主键要显式写 `NOT NULL`，否则不能写入目标的非空字段。
- **ClickHouse、Hive、Sybase、优炫、神通** 在 SeaTunnel 3.0.0 的 JDBC 连接器里没有专用方言，按通用方言读写。

在 DataForge 的 `dataforge.integration` 中配置 `sea-tunnel-worker-groups` 和 `sea-tunnel-database-ids`。设置 `engine-environment-codes.SEATUNNEL` 指向上一步创建的整库同步专用 DS 环境编号。执行发布前，确保连接编号与绑定文件对应。能运行实时同步的 Worker 分组另外登记到 `sea-tunnel-cdc-worker-groups`，这些分组须同时列在 `sea-tunnel-worker-groups` 中；未登记时向导的「实时同步（CDC）」不可选。

## 运行与核对

DS 工作流参数保存连接编号、库表名、字段列表和写入键。Worker 将凭据写入 `/dev/shm` 中当前用户专用的临时任务文件，固定生成 JDBC 查询和参数化写入语句。DS 任务日志记录包装程序输出。停止或失败后，可在目标库核对已提交的数据批次。

写入方式由任务的执行方式决定：

| 执行方式 | 目标 | 写入方式 | 约束 |
| --- | --- | --- | --- |
| 手动 | Doris 以外的可写目标 | `INSERT` 追加 | 只能发起一次，失败不自动重试，避免部分成功后重复写入。StarRocks 只接受 DUPLICATE KEY 表 |
| 手动 | Doris | Stream Load 追加 | 目标须是 DUPLICATE KEY 表；其余同上 |
| 周期（Cron） | MySQL、MariaDB、TiDB、OceanBase | `INSERT … ON DUPLICATE KEY UPDATE` | 来源表和目标表须有相同的非空主键；可以配置失败重试 |
| 周期（Cron） | PostgreSQL、人大金仓、瀚高、优炫、SQLite | `INSERT … ON CONFLICT (主键) DO UPDATE` | 同上 |
| 周期（Cron） | Oracle、达梦、SQL Server、DB2、openGauss | 由 SeaTunnel 按目标字段名和主键生成（`MERGE`；openGauss 为 `ON DUPLICATE KEY UPDATE`） | 同上 |
| 周期（Cron） | Doris | Stream Load，由 Doris 按键覆盖 | 目标须是 UNIQUE KEY 表，键列与来源主键一致；可以配置失败重试 |

周期任务保留目标表中来源已不存在的行，不做删除。Doris 的 AGGREGATE KEY 表和无法从建表语句确认模型的表不能作为目标。

写入 Doris 时启动器为每张表开启两阶段提交的 Stream Load，数据在 SeaTunnel 提交后才对查询可见。标签前缀每次运行唯一。失败或停止后，请在 Doris 核对该表是否已有本次运行提交的数据，再决定是否重跑。大表受 Doris 事务超时和 BE 导入限制约束，首次使用请先用小表验收。MySQL 和 MariaDB 的 `ON DUPLICATE KEY UPDATE` 对任意唯一索引冲突都会触发更新。目标表若在主键之外还有唯一索引，请先确认这符合预期。

### 批任务的异常处理策略

表级错误策略同时适用于手动运行和 Cron 调度。默认按映射顺序执行，某表失败后停止。选择「错误继续执行」时，平台将各表发布为独立调度节点，其他表可以并行运行。失败表的状态保留，工作流会报告失败。实时 CDC 使用一个多表作业，预检要求选择错误后停止。

脏数据策略默认停止。写入 Doris 的 Stream Load 使用 JSON 和严格类型转换，默认允许的拒绝行比例为 0。手动或 Cron 批任务显式选择「忽略」时，该比例设为 1，Doris 可以跳过该批全部被拒绝的行，合格行仍通过两阶段提交。来源读取失败、连接中断和建表错误仍是表级错误。需要逐行留存错误明细的「继续执行」策略可保存草稿，发布预检会提示当前运行环境缺少逐行留存通道。[Doris 数据质量处理](https://doris.apache.org/docs/4.x/data-operate/import/handling-messy-data/)

启用 Doris「忽略」前，在该任务可能使用的每台 Worker 上先部署配套的 `seatunnel-full-sync-run.py`，再升级 DataForge。旧 Worker 会拒绝含 `dirtyDataStrategy` 的新计划。已发布的默认策略任务沿用原冻结计划及严格导入行为。策略随草稿 JSON 存储，本次策略扩展无需迁移表结构。

在 SeaTunnel 3.0.0 的 Zeta 和 Doris 连接器、Doris 4.0.8 上，用一条合格记录和一条超过目标 VARCHAR 长度的记录验证了两种策略。「停止任务」作业失败，目标表为空。「忽略」作业成功，目标表仅有合格记录。

### 自动建目标表

手动任务将 `autoCreateTargetTables` 设为 `true` 后，平台在预检和发布时读取数据库元数据。映射到已建目标表的来源仍按原有规则核对和追加。映射到缺失目标表的来源会生成结构化建表计划，Worker 在实际运行时建表并复核，再写入来源数据。目标数据库须已存在，Worker 的目标账号需要读元数据、建表和写入权限。周期和 CDC 任务仍须预建目标表。

| 新表设置 | 支持范围与行为 |
| --- | --- |
| 月分区 `partitionColumn` | 在三种目标库中均可从来源选择一个非空日期或时间戳列，省略时不分区。ClickHouse 使用 MergeTree，Doris 和 StarRocks 使用 DUPLICATE KEY 模型，并取第一个来源字段作排序键。 |
| 分桶 `bucketColumn`、`bucketCount` | Doris、StarRocks 可选择整数、日期或有界 VARCHAR 列做哈希分桶，同时指定 1 至 1024 个桶。省略两项时采用随机分布。 |
| 副本 `replicaCount` | Doris、StarRocks 支持 1 至 100，省略时使用目标库默认值。实际可用的副本数取决于目标集群。 |
| 固定字段 `appendColumns` | 任务级设置，只追加到新表末尾。每个字段填写 `name`、`type`、`value`，写入时由数据库填充非空常量默认值。最多追加 100 个字段，含来源字段共不超过 1600 列。字段名遵循下文标识符规则，与所有来源字段和其他追加字段忽略大小写后均须互异。 |

分区、分桶和副本设置保存在各来源表的 `tableProperties` 中，仅适用于新建目标表。数据库中已有的表不会因这些设置或固定字段而改表。来源类型无法安全映射到目标库，或 Worker 发现同名表的结构与建表计划不符时，任务会在写入该表前失败。

固定值通过字符串传递。`STRING` 允许空串，最多 255 个 UTF-8 字节，不接受反斜杠或 ASCII 控制字符。Doris 的同一个值内不能同时出现英文单引号和双引号。`INTEGER` 使用 32 位有符号整数的标准十进制表示。`BOOLEAN` 仅接受小写的 `true` 或 `false`。

### 字段和类型核对

对于预先建好的目标表，平台在预检、发布和每次运行前按位置逐个核对来源表和目标表的字段，任何一项不满足都会拒绝并指出字段名。

- **字段名**：两张表的字段数相同，同一位置上的字段名相同。批任务允许只有大小写不同（Oracle、DB2、达梦把未加引号的名称存成大写，PostgreSQL 存成小写），启动器分别按两边的原名读写。实时同步要求完全同名。
- **标识符**：库名、模式名、表名和字段名须是 63 个字符以内的字母、数字、下划线，且不以数字开头。
- **可空性和自增**：来源可空的字段不能写入非空的目标字段；目标的自增字段不能作为写入目标。
- **类型**：只接受下表登记的类型，按种类和容量比较。未登记的类型、取不到长度或精度的字段一律拒绝。下文的「PostgreSQL 系」指 PostgreSQL、Greenplum、瀚高、优炫、openGauss、人大金仓，「MySQL 系」指 MySQL、MariaDB、TiDB、OceanBase、GBase 8a。

| 种类 | 登记的类型 | 通过条件 |
| --- | --- | --- |
| 定宽整数 | 各产品的 `SMALLINT`、`INT`、`BIGINT`，MySQL 系的 `MEDIUMINT`，ClickHouse 的 `Int8` 至 `Int64`，达梦、Hive 的 `TINYINT`，SQLite 的 `BIGINT`（`INTEGER`、`INT` 只作为目标） | 目标位宽不小于来源；也可写入整数位足够的定点小数 |
| 定点小数 | `NUMERIC`、`DECIMAL`，Oracle、达梦的 `NUMBER(p,s)` | 目标的整数位和小数位都不少于来源；小数位为 0 且位数放得进时也可写入整数列（如 `NUMBER(9)` 写入 32 位整数）。未指定精度的 `NUMBER` 拒绝 |
| 浮点 | `REAL`、`FLOAT4`、`DOUBLE`、`FLOAT8`，Oracle 的 `BINARY_FLOAT`、`BINARY_DOUBLE`，ClickHouse 的 `Float32`、`Float64`，MySQL 系、Doris 的 `FLOAT`（只作为目标），Doris 的 `DOUBLE`（只作为目标） | 目标位宽不小于来源；限制见下 |
| 字符 | `VARCHAR`、`VARCHAR2`、`NVARCHAR`、各类 `TEXT`、`CLOB`、`STRING` | 不限长度的目标（PostgreSQL 系 `TEXT`，MySQL 系 `LONGTEXT`，Oracle、达梦、神通的 `CLOB`，Doris、StarRocks、ClickHouse 的 `STRING`，SQL Server、Sybase 的 `NTEXT`，SQLite 的 `TEXT`）总能写入；否则比较字符容量，见下 |
| 日期 | PostgreSQL、Greenplum、瀚高、优炫、MySQL 系、Doris、StarRocks、SQL Server、Sybase、DB2、Hive 的 `DATE` | 两边都是只含日期的类型；也可写入 Oracle 的 `DATE`、SQL Server 的 `DATETIME2`，存为当日零点 |
| 时间戳（不带时区） | PostgreSQL 系 `TIMESTAMP`，MySQL 系、Doris、StarRocks 的 `DATETIME`，Oracle 的 `DATE` 和 `TIMESTAMP`，达梦的 `DATETIME`、`TIMESTAMP`，SQL Server 的 `DATETIME2`，SQL Server、Sybase 的 `DATETIME`，神通、DB2、Hive 的 `TIMESTAMP` | 目标的小数秒位数不少于来源；取不到位数时拒绝 |
| 布尔 | PostgreSQL 系、Doris、Hive 的 `BOOLEAN`，SQL Server、Sybase 的 `BIT` | 两边都是布尔类型 |

字符长度的计量单位因产品而异。跨产品时，来源按「最多这么多个字符」计，目标按「至少放得下这么多个字符」计：

- 按字符计长的目标（PostgreSQL、Greenplum、瀚高、优炫的 `VARCHAR`，MySQL 系的 `VARCHAR`）：目标长度不小于来源长度。
- 按字节计长或元数据无法区分的目标（Oracle、达梦、神通的 `VARCHAR2`/`VARCHAR`，openGauss、人大金仓、DB2 的 `VARCHAR`，Doris、StarRocks 的 `VARCHAR`）：目标长度不小于来源长度的 4 倍。
- SQL Server、Sybase 的 `NVARCHAR` 按 UTF-16 码元计长：目标长度不小于来源长度的 2 倍。
- MySQL 系的 `TINYTEXT`、`TEXT`、`MEDIUMTEXT` 有固定的字节上限（255、65 535、16 777 215）：作为目标按上限的四分之一计算能放下的字符数。
- 同一产品、同一计量单位的两个字段，目标长度不小于来源长度即可。

几类容易误判的类型按下面的方式处理，标「实测」的是在上表所列版本上比对出来的：

- **读出会失真的浮点列不能作为来源**（实测）：MySQL、MariaDB、OceanBase 的 `FLOAT` 经驱动读出只有约 6 位有效数字（1234567 读成 1234570），TiDB 的极小值也失真；Doris 的 `FLOAT`、`DOUBLE` 库内值精确，但读出分别只有 7 位、16 位有效数字（0.30000000000000004 读成 0.3）。这些列同产品同定义也不能同步，只能作为目标。MySQL 系的 `DOUBLE` 和 StarRocks 的 `FLOAT`、`DOUBLE` 读写都精确。
- MySQL 系的 `FLOAT(M,D)`、`DOUBLE(M,D)` 把写入的值按 D 位小数取整后保存，作为目标只接收同产品同定义的字段；其他浮点来源要写入不带 `(M,D)` 的 `FLOAT`、`DOUBLE`。
- Oracle 的 `DATE` 带时间，按 0 位小数秒的时间戳处理：作为来源时目标要用时间戳类型，作为目标时可以接收只含日期的来源。达梦、神通、openGauss、人大金仓的 `DATE` 在 Oracle 兼容模式下也可能带时间，只允许同产品同定义。
- SQL Server 和 Sybase 的 `DATETIME` 精度约为 3.33 毫秒：作为来源按 3 位小数秒处理，作为目标只接收整秒的来源（实测 `.123456` 被取整成 `.123`，`23:59:59.999` 进位到次日）。
- SQL Server、Sybase 的 `VARCHAR`、`TEXT` 受排序规则的代码页限制，存不下的字符被静默替换成问号（实测中文写入默认排序规则的 `VARCHAR` 变成 `????`）。跨产品的字符字段只能写入 `NVARCHAR`、`NTEXT`；同产品的 `VARCHAR` 之间可以同步，两边的排序规则须一致，平台从元数据看不到排序规则，需要自行确认。
- TiDB 的 `DATETIME` 小数秒位数在元数据里恒为 0，平台改按显示长度判断（19 为整秒，26 为 6 位）。
- PostgreSQL 系、Oracle、达梦、神通的日期可以早于公元 1 年。MySQL、TiDB、MariaDB、OceanBase 的驱动实测都默认给会话加严格模式（服务端关闭严格模式也一样），越界的日期和超长的值让任务失败，可以接收这些来源；目标字段的字符集存不下的字符在 MySQL、MariaDB、OceanBase 上同样让任务失败，TiDB 不强制字段字符集，原样保存。GBase 8a 的驱动尚未核对，不接收这些来源的日期和时间戳。
- ClickHouse 的 `Date`、`DateTime` 等类型取值范围窄，只允许同产品同定义，无符号整数同样如此；因为 ClickHouse 不能作为来源，这些类型目前无法写入。
- Oracle 把空字符串存成 `NULL`（实测）：写入 Oracle 的非空字段时空字符串会让任务失败，写入可空字段时变成 `NULL`。
- 带时区的时间戳、MySQL 的 `TIMESTAMP`/`TINYINT`/`BIT`/`TIME`、定长 `CHAR`（跨产品）、JSON、二进制、数组等类型不接受。同一产品内，登记为「只允许同产品同定义」的类型在两边定义完全一致时可以同步。

平台放行、但运行时会失败的值（任务失败，目标不写入，不会写错）：

- 写入 Oracle `BINARY_DOUBLE` 的浮点数绝对值超出约 1e-130 至 1e126（驱动按 `NUMBER` 绑定），报 Overflow 或 Underflow。
- 写入 MySQL、TiDB `FLOAT` 的 32 位最大值 3.4028235e38，报 Out of range。
- 超出目标字段长度的文本、超出目标日期范围的日期和时间戳。

所有产品共有的一个边界：1582-10-05 至 1582-10-14（历法切换时不存在的 10 天）的日期和时间戳会被写成 10 天之后（实测 1582-10-10 变成 1582-10-20，PostgreSQL 到 PostgreSQL 也一样），这是 SeaTunnel 的日期转换造成的，平台无法拦截。来源表含这段日期时不要用整库同步。

PostgreSQL、MySQL、MariaDB 三者之间的规则单独维护：PostgreSQL 到 PostgreSQL 只接受定义完全一致的字段；浮点只在位宽相同时放行（`FLOAT8` 与 `DOUBLE`、`REAL` 到 `FLOAT`）。PostgreSQL 16 与 MySQL 8.0、MariaDB 11.4 互写的整数、定点小数、浮点、含中文和表情符号的字符、日期、6 位和 0 位小数秒的时间戳及空值已在真实库逐列比对一致。

写入 Doris 时接受的组合：

| 来源类型 | Doris 目标类型 | 条件 |
| --- | --- | --- |
| `SMALLINT`、`MEDIUMINT`、`INT`、`BIGINT` | `SMALLINT`、`INT`、`BIGINT` | 目标位宽不小于来源 |
| `NUMERIC`、`DECIMAL` | `DECIMAL` | 目标的整数位和小数位都不少于来源 |
| PostgreSQL `FLOAT8`、MySQL/MariaDB `DOUBLE` | `DOUBLE` | — |
| `DATE` | `DATE` | — |
| PostgreSQL `TIMESTAMP`（不带时区）、MySQL/MariaDB `DATETIME` | `DATETIME` | 目标小数秒位数不少于来源，例如 PostgreSQL 默认的 6 位对应 `DATETIME(6)` |
| PostgreSQL `BOOLEAN` | `BOOLEAN` | — |
| `VARCHAR` | `VARCHAR` | 目标长度不少于来源长度的 4 倍（Doris 按 UTF-8 字节计长） |
| `VARCHAR`、各类 `TEXT` | `STRING` | — |

上表适用于 PostgreSQL、MySQL、MariaDB 来源。32 位浮点、带时区的时间戳和 MySQL `TIMESTAMP` 不能从这三种来源写入 Doris。其他来源写入 Doris 按「字段和类型核对」的通用规则。

## 实时同步（CDC）

向导第四步选择「实时同步（CDC）」后，一个任务对应一个多表流作业，方向为 MySQL、PostgreSQL 到 MySQL、PostgreSQL，每个任务 1 至 100 张表。DS 工作流只有一个 `SEATUNNEL` 节点：Worker 上的启动器通过 REST 把作业提交给常驻的 Zeta 服务，然后守护作业，直到作业结束或实例被停止。读写数据库的是 Zeta 节点，Worker 只负责提交、守护和停止。批任务仍在 Worker 本机运行，不经过 Zeta 服务。

### 安装常驻 Zeta 服务

先用单机，负载增加后再加节点。

1. 准备 JDK 17 和 SeaTunnel 3.0.0 发行包，安装 `connector-cdc-mysql`、`connector-cdc-postgres` 和 `connector-jdbc`，把 MySQL Connector/J、PostgreSQL JDBC 驱动放到发行包的 `lib/` 下。内网环境从制品库离线拷贝连接器和驱动。每个 Zeta 节点使用相同的版本、连接器和驱动。 [MySQL CDC 连接器](https://seatunnel.apache.org/docs/3.0.0/connectors/source/MySQL-CDC/) · [PostgreSQL CDC 连接器](https://seatunnel.apache.org/docs/3.0.0/connectors/source/PostgreSQL-CDC)
2. 在 `config/seatunnel.yaml` 开启 REST 接口和基本认证，并把断点保存到服务重启后仍然存在的目录。

   ```yaml
   seatunnel:
     engine:
       http:
         enable-http: true
         port: 8080
         enable-basic-auth: true
         basic-auth-username: "datahub_worker"
         basic-auth-password: "replace-with-zeta-password"
       checkpoint:
         storage:
           type: hdfs
           max-retained: 3
           plugin-config:
             namespace: /data/seatunnel/checkpoint/
             storage.type: hdfs
             fs.defaultFS: file:///
   ```

   `namespace` 须以 `/` 结尾，目录对 Zeta 运行用户可写。多节点部署改用各节点都能访问的共享存储。 [REST 接口](https://seatunnel.apache.org/docs/3.0.0/engines/zeta/rest-api-v2/) · [认证与 HTTPS](https://seatunnel.apache.org/docs/3.0.0/engines/zeta/security/) · [断点存储](https://seatunnel.apache.org/docs/3.0.0/engines/zeta/checkpoint-storage/)
3. 提交作业的请求带有来源库和目标库的账号口令。REST 端口只对实时同步的 Worker 放行；Worker 与 Zeta 不在同一主机时启用 HTTPS（`enable-https`、`https-port`、`key-store-path`、`key-store-password`、`key-manager-password`）。
4. 启动服务，并登记为开机自启。日志在 `$SEATUNNEL_HOME/logs/seatunnel-engine-server.log`。

   ```bash
   mkdir -p "$SEATUNNEL_HOME/logs"
   "$SEATUNNEL_HOME/bin/seatunnel-cluster.sh" -d
   ```

5. 建议为 IMap 配置持久化（`map-store`），Zeta 重启后会自动恢复正在运行的作业。未配置时，Zeta 重启后查不到原作业，DS 实例以失败结束，需要在平台「恢复运行」。 [集群部署与 IMap 持久化](https://seatunnel.apache.org/docs/3.0.0/engines/zeta/hybrid-cluster-deployment)
6. 确认 Zeta 节点能访问每个实时任务的来源库和目标库。

### 准备实时同步的 Worker

实时同步使用的 Worker 分组里，每台 Worker 都要完成下面四步。

1. 安装本版本的 `seatunnel-full-sync-run.py`，位置、权限和 DS 环境与批任务相同。实时任务只访问 Zeta 的 REST 接口，不调用本机发行包；同一分组还要运行批任务时，仍按上文安装发行包。
2. 在 `connections.json` 登记实时任务的来源和目标连接。连接地址、账号和口令随作业提交给 Zeta，由 Zeta 节点建立连接，所以地址要填 Zeta 节点可达的地址。PostgreSQL 来源的 JDBC 地址里，库名须由字母、数字、下划线组成。来源库时区不是 UTC 时，在来源绑定中增加 `serverTimeZone`，例如 `Asia/Shanghai`。
3. 新建 `/opt/datahub/seatunnel/conf/cluster.json`，仅 DS 执行用户可读。

   ```json
   {
     "restUrl": "https://zeta.internal:8443",
     "username": "datahub_worker",
     "password": "replace-with-zeta-password",
     "caFile": "/opt/datahub/seatunnel/conf/zeta-ca.pem"
   }
   ```

   | 字段 | 说明 |
   | --- | --- |
   | `restUrl` | 必填。http 或 https 地址，不含账号、查询参数和片段；Zeta 配置了 `context-path` 时一并写入 |
   | `username`、`password` | Zeta 开启基本认证时填写，两项同时填写或同时省略 |
   | `caFile` | 只用于 https。Zeta 证书由内部 CA 签发时填 CA 证书路径，省略时使用系统信任的证书 |

   文件只接受这四个字段。启动器直连 `restUrl`，不使用 Worker 环境里的代理设置，也不跟随跳转。
4. 在平台的 `dataforge.integration.sea-tunnel-cdc-worker-groups` 登记该分组。

使用本地 Compose 时，设置 `DS_SEATUNNEL_CLUSTER_FILE` 为 `cluster.json` 的绝对路径。

### 来源库准备

平台在执行预检、发布和启动时核对来源库的日志配置，不满足时直接拦截。复制权限只作提示，因为 Worker 绑定的来源账号可以与平台登记的账号不同。

**MySQL**

- 开启 binlog（`log_bin`），并设置 `binlog_format=ROW`、`binlog_row_image=FULL`。
- binlog 的保留时间要长于任务可能停止的最长时间，否则停止期间的变更无法续读。
- 来源账号授权：

  ```sql
  GRANT SELECT, RELOAD, SHOW DATABASES, REPLICATION SLAVE, REPLICATION CLIENT ON *.* TO '<来源账号>'@'<Zeta 节点地址>';
  ```

- 作业以 `1500000000 + 任务编号 % 1000000000` 作为 `server-id`。该值不能与同一实例的其他从库或 CDC 读取端重复。

**PostgreSQL**

- 设置 `wal_level=logical`，`max_replication_slots` 和 `max_wal_senders` 大于 0，并在 `pg_hba.conf` 允许 Zeta 节点用来源账号连接来源库。
- 来源账号需要 `REPLICATION` 属性和所选表的 `SELECT` 权限。
- 每张来源表执行一次下面的语句。缺少时预检会列出表名。

  ```sql
  ALTER TABLE <模式>.<表> REPLICA IDENTITY FULL;
  ```

- 每个任务占用一个复制槽和一个发布，名称都是 `dh_full_sync_<任务编号>`，任务详情页会显示。首次启动时作业创建只包含本任务所选表的发布，这要求来源账号是这些表的属主，并有该库的 `CREATE` 权限。账号达不到要求时，由 DBA 预先创建同名发布，并先在验收环境确认作业能直接使用它。

  ```sql
  CREATE PUBLICATION dh_full_sync_<任务编号> FOR TABLE <模式>.<表1>, <模式>.<表2>;
  ```

- 任务停止期间，复制槽会让 PostgreSQL 一直保留 WAL。请监控 `pg_replication_slots`，长期不用的任务按「永久下线后的清理」处理。

### 同步范围与边界

- 来源表和目标表须有相同的非空主键，写入时按主键插入或更新。从断点恢复后会重放一小段变更，按主键写入保证不产生重复行。
- 目标表须预先建好，字段类型规则与批任务相同。MySQL 目标表在主键之外还有唯一索引时，注意事项同周期任务。
- 向导的「启动方式」决定首次启动读什么：先同步现有数据再持续同步变更，或只同步启动之后的变更。
- 向导的「删除处理」决定来源删除数据时是否删除目标数据。选择保留时，目标表会留下来源已删除的行。
- 来源表的结构变更和清空表（`TRUNCATE`）不会同步到目标表。
- 任务发布后不能修改。来源表或目标表结构变化后，原任务再次启动会提示运行配置已变更：请停止并下线原任务，调整目标表，再新建任务发布。
- 向导的失败重试次数和间隔交给 Zeta：读写出错时，Zeta 在作业内从最近的断点重试。DS 节点自身不重试。

### 启动、停止与恢复

实时任务在「整库同步」列表用开关启停。每次启动产生一个 DS 实例和一个 Zeta 作业：

- 作业名是 `dh_full_sync_<任务编号>`，作业编号是 `任务编号 × 1000000 + 启动序号`。启动序号每次启动加一，不复用。任务详情页显示当前的作业编号。
- **启动**：启动器先确认之前各次启动的作业都已停止，仍在运行的会先停掉，一个任务任何时刻只有一个作业。然后从最近一次留有断点的作业继续；找不到断点时，按任务的启动方式重新读取，并在实例日志里写明。
- **运行中**：启动器每 5 秒查询一次作业状态，状态变化或每 5 分钟在实例日志输出一行。作业结束、连续 5 分钟访问不到 Zeta，或在 Zeta 上查不到作业时，实例以失败结束，列表的运行状态显示「已中断」。
- **停止**：DS 向启动器发停止信号，启动器让 Zeta 带保存点停止作业，等待过半仍未结束就直接取消，取消后保留的断点同样可以恢复。15 秒内没有确认结束时，启动器先退出，下次启动前会再次确认。
- **恢复运行**：对「已中断」的任务再次启动，从最近的断点继续。
- **重新同步**：仅在停止后可用。放弃已有断点，按启动方式重新读取。先同步现有数据的任务会重新读取全部现有数据并按主键覆盖，目标表中来源已删除的行不会被清掉；只同步变更的任务会丢弃停止期间的变更。

「只同步启动之后的变更」的任务如果在启动时找不到断点（例如启动后还没产生断点就被停止），同样会跳过停止期间的变更。实例日志里出现「没有找到可恢复的断点」时，请核对目标数据。

实例日志只输出作业编号、状态和脱敏后的错误首行。完整的引擎日志在 Zeta 节点上。

### 运维

查看作业状态，把地址和账号换成 `cluster.json` 中的值：

```bash
curl -sS -u '<账号>' 'https://zeta.internal:8443/job-info/<作业编号>'
```

实测 Zeta 3.0.0 的 `job-info` 返回作业名、运行参数、表名、连接器文件路径和指标，不含连接地址、账号和口令。提交作业的请求体带有口令，所以 REST 端口仍要按上文限制访问。

**永久下线后的清理**

任务不再使用时，先在平台停止并下线，再做下面的清理。

- PostgreSQL 来源：删除该任务的复制槽和发布。不删除复制槽会让 WAL 持续堆积。

  ```sql
  SELECT pg_drop_replication_slot('dh_full_sync_<任务编号>');
  DROP PUBLICATION IF EXISTS dh_full_sync_<任务编号>;
  ```

- Zeta 断点存储：按作业编号删除该任务各次启动留下的断点目录。

### 验收清单

下面的行为已在本机用真实组件核对：Zeta 3.0.0 单机服务、MySQL 8.0、PostgreSQL 16，启动器在 DS Worker 镜像里按 Worker 的方式运行，停止时按 DS 的顺序发信号。

- Zeta REST 开启基本认证后，不带账号的请求返回 401。
- 两个方向（MySQL 到 PostgreSQL、PostgreSQL 到 MySQL）都先同步现有数据，再同步插入、更新和删除。
- 目标表名与来源表名不同的映射按表改名写入；选择「保留目标数据」时，来源删除的行留在目标表。
- 停止后启动器以 143 退出，Zeta 作业以带保存点的方式结束，断点保留。再次启动从上一个作业的断点继续，停止期间的变更同步到目标。
- 直接在 Zeta 取消作业后，启动器以失败退出，再次启动从断点继续。
- 没有配置 IMap 持久化时重启 Zeta：启动器报告在 Zeta 上找不到作业并以失败退出，再次启动从磁盘上的断点继续。
- 同一启动序号的第二个启动器接管已在运行的作业，不重复提交。
- PostgreSQL 来源：作业创建的发布 `dh_full_sync_<任务编号>` 只包含所选的表；恢复和「重新同步」都复用同名复制槽，没有多出新的复制槽。

下面的行为依赖你的环境，上线前请在验收环境确认：

1. 从平台列表启动、停止一个小任务，确认 DS 实例和 Zeta 作业的状态与列表一致；直接取消 Zeta 作业后列表显示「已中断」，「恢复运行」和「重新同步」可用。本机核对没有经过平台和 DS 的调度。
2. 来源账号不是表的属主时，由 DBA 预建发布，确认作业能直接使用。
3. 从 Worker 以外的主机访问 Zeta REST 端口，确认不可达。Worker 与 Zeta 不在同一主机时确认 HTTPS 和 `caFile` 生效。
4. 配置了 IMap 持久化或多节点时，重启一个 Zeta 节点，确认作业自动恢复、DS 实例不中断，断点目录各节点都能读写。
5. 来源库版本、字符集或时区与本机核对的环境不同时，各方向先用小表核对一次。

## 升级已有部署

1. 按上文在目标 Worker 分组安装 SeaTunnel 和连接绑定，并登记 `sea-tunnel-worker-groups`、`sea-tunnel-database-ids` 和 `engine-environment-codes.SEATUNNEL`。DataForge、每台 Worker 的 `seatunnel-full-sync-run.py` 和已编译的 `TargetTableJdbc.class` 应使用同一发布版本。所有 Worker 更新完成后再发布自动建表任务。早于来源字段名功能发布的批任务若提示运行配置已变更，请停用调度并下线，再用原映射新建任务发布。
2. 升级平台，并按编号顺序在平台库执行迁移 `0321_dataforge_full-sync-seatunnel-only.sql`、`0322_dataforge_full-sync-seatunnel-cleanup.sql`、`0323_dataforge_full-sync-realtime-cdc.sql`。
3. `0322` 会物理删除执行引擎不是 SeaTunnel 的整库同步任务，平台不再提供这些引擎，也不保留这类任务的查看入口。若它们在 DS 中还有上线的工作流或周期调度，先在 DS 停用并下线；迁移不访问 DS。需要保留的同步请用同样的来源表和目标表新建 SeaTunnel 任务。
4. 整库同步不再使用 DataX、DB Switch 的 Worker 程序、插件和连接绑定，可以按需回收。「数据集成」使用的 DataX 不受影响。

本地校验 Worker 参数、写入 SQL、连接绑定和实时同步提交流程的单元测试可以在 `deploy/dolphinscheduler-local` 运行。

```bash
python3 -B test_seatunnel_full_sync_run.py
```

## 数据同步原文作业

「数据同步」中的 SeaTunnel 实时、一次性和周期任务都由 DS 原生 `SEATUNNEL` 节点运行。该节点使用任务中保存的 SeaTunnel 配置。整库同步的受管启动器只接受逐表 JDBC 计划，因此请为原文作业单独创建一个 DS 环境。

1. 在目标 Worker 分组的每台机器上安装官方 SeaTunnel 客户端，在 DS 环境中将 `SEATUNNEL_HOME` 指向发行包根目录（例如 `/opt/seatunnel`）。为执行租户配置 Java 运行环境和 Zeta 集群连接，并在引擎端安装作业使用的连接器及驱动。
2. 在 DataForge 的 `dataforge.access.seatunnel` 下设置 `ds-project-code`（DS 项目编号）、`worker-group`（Worker 分组）、`tenant-code`（DS 执行租户）与 `environment-code`（该原生客户端环境编号）。为 DataForge 的 DS 账号授予该项目的工作流管理权限，以及在 DS 资源中心创建和读取作业配置文件的权限。Worker 的执行租户需要能读取这些资源。JSON/HOCON 原文可能含连接凭据，请限制资源文件和 Worker 工作目录的读取权限。
3. 发布一项可核对输出的小型批作业，在 DS 工作流实例中打开 `SEATUNNEL` 节点，并对照目标端的结果。在使用实时任务前，再提交一项测试流作业，从 DataForge 请求停止，确认 DS 实例与 Zeta 作业均已退出。

已有部署切换前，请先在旧 Zeta 集群结束仍运行的直连作业，并核对已写入的数据。历史执行记录保留 Zeta 作业编号供人工核查。切换后，DataForge 按 DS 工作流实例跟踪和停止新作业。
