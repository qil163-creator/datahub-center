# DolphinScheduler 的 SeaTunnel Worker

整库同步使用 SeaTunnel Zeta，由 DolphinScheduler 3.4.2 的原生 `SEATUNNEL` 节点调度，在实例中记录任务开始、成功、失败和停止。默认写入已建目标表。手动同步到 ClickHouse、Doris、StarRocks 时可以开启[自动建目标表](#自动建目标表)。

- **手动和周期任务**是批任务。DS Worker 以本机模式运行 SeaTunnel Zeta 3.0.0，逐表经 JDBC 读取来源库。Doris 目标使用 Stream Load，其余目标使用 JDBC。手动任务追加，周期任务按主键写入。各产品的读写能力见[支持的数据库产品](#支持的数据库产品)。
- **实时同步（CDC）**把 MySQL 或 PostgreSQL 的数据变更持续写入 MySQL 或 PostgreSQL。作业运行在常驻的 Zeta 服务上，DS 实例负责提交、守护和停止。安装和运维见[实时同步（CDC）](#实时同步cdc)。

## 安装整库同步 Worker

1. 在 Linux Worker 准备 Python 3.10 以上版本、`/opt/java17` 下的 Java 17 运行环境，以及可写的 `/dev/shm`。仓库本地 DS 镜像已包含 Python 和 Java 17。
2. 下载并验证 Apache SeaTunnel 3.0.0 发行包，解压到 Worker 的 `/opt/seatunnel`。用发行包的插件安装器安装 `connector-jdbc`，把实际用到的数据库的 JDBC 驱动放到发行包的 `lib/` 下，驱动类见[支持的数据库产品](#支持的数据库产品)。商业数据库和国产数据库的驱动从厂商获取，内网环境从制品库离线拷贝。需要写入 Doris 时再安装 `connector-doris`，并保留 MySQL Connector/J（连接器用它经 FE 查询端口核对目标表）。 [SeaTunnel Zeta 安装文档](https://seatunnel.apache.org/docs/3.0.0/engines/zeta/download-seatunnel/) · [JDBC 驱动要求](https://seatunnel.apache.org/docs/3.0.0/connectors/sink/Jdbc/) · [Doris 写入连接器](https://seatunnel.apache.org/docs/3.0.0/connectors/sink/Doris/)
3. 把仓库的 `seatunnel-full-sync-run.py` 以 `0755` 安装到 `/opt/datahub/seatunnel/bin/seatunnel.sh`。独立部署时，在制品构建机用 JDK 17 执行 `javac --release 8 -encoding UTF-8 -d . TargetTableJdbc.java`，将生成的 `TargetTableJdbc.class` 以 `0644` 安装到启动器同目录。Worker 使用 Java 17 和 `/opt/seatunnel/lib/` 里的目标库驱动运行该辅助程序。在整库同步使用的 DS 环境设置 `SEATUNNEL_HOME=/opt/datahub/seatunnel`。DS 的原生任务识别 `seatunnel.sh` 文件名，受管入口调用位于 `/opt/seatunnel` 的官方发行包。将运行入口、辅助程序、发行包和驱动设置为 DS 执行用户只读。
4. 把数据连接绑定文件以只读方式放到 `/opt/datahub/seatunnel/conf/connections.json`。仅限指定执行用户或其专用用户组读取文件，使用来源只读账号和目标必要写权限。

ClickHouse、TDengine、InfluxDB 3 要用下表的驱动版本（已实测）。三个驱动包都在 Maven 中央仓库，内网环境在外网下载、核对 SHA-256 后拷入制品库，再放到发行包的 `lib/` 下：

| 用于 | 文件 | 大小（字节） | 来源 | SHA-256 |
| --- | --- | --- | --- | --- |
| ClickHouse | `clickhouse-jdbc-0.11.3-all.jar` | 13 767 454 | `com.clickhouse:clickhouse-jdbc:0.11.3`，classifier `all` | `23ec70e651d69b6e761a1a3fed2fcff749c99a97c39696087d7ca8177ef2a2a2` |
| TDengine | `taos-jdbcdriver-3.10.0.jar` | 575 087 | `com.taosdata.jdbc:taos-jdbcdriver:3.10.0` | `710f6fd867697f43450ef2c9eba3b3c522bfb7ced518cec75991daffe62e43cb` |
| TDengine | `datahub-tdengine-source.jar` | 约 4 000 | 用仓库的 `TdengineSourceDriver.java` 编译，见下 | 不适用 |
| InfluxDB 3 | `flight-sql-jdbc-driver-20.0.0.jar` | 48 750 695 | `org.apache.arrow:flight-sql-jdbc-driver:20.0.0` | `dcab7a551324d02bda3ebf2e4e5e29ec62f40d12eb561b8991e144a6bcc7a2a9` |

- **ClickHouse**：`lib/` 里只留 0.11.3 这一个 `clickhouse-jdbc`，原来的 0.5.0 要删掉，两个版本的驱动类同名。
- **TDengine**：官方驱动在语句执行前给不出结果集结构，SeaTunnel 的 Jdbc 来源启动即失败。`TdengineSourceDriver.java` 是只有一个类的适配驱动，把取结构这一步改成执行带 `LIMIT 0` 的同一条查询，其余都交给官方驱动。在制品构建机编译打包后，把 `datahub-tdengine-source.jar` 和官方驱动一起放进 `lib/`（JDK 8 去掉 `--release 8`；已用 JDK 8 和 JDK 25 编译）：

  ```bash
  mkdir -p build
  javac --release 8 -encoding UTF-8 -d build TdengineSourceDriver.java
  jar cf datahub-tdengine-source.jar -C build .
  ```

  官方驱动依赖的 netty、jackson、guava、httpclient 由 SeaTunnel 3.0.0 发行包自带（`lib/seatunnel-transforms-v2.jar` 和 `starter/seatunnel-starter.jar`），不用另外准备。
- **InfluxDB 3**：驱动要求引擎 JVM 带 `--add-opens=java.base/java.nio=ALL-UNNAMED`。来源是 InfluxDB 3 时启动器自动加上，不用改发行包的配置。

使用现有本地 Compose 时，设置 `DS_SEATUNNEL_HOME` 为已准备的发行包目录，`DS_SEATUNNEL_CONNECTIONS_FILE` 为绑定文件绝对路径。上面的驱动和 `datahub-tdengine-source.jar` 同样放在这个发行包目录的 `lib/` 下，镜像不负责编译适配驱动。使用 `-f compose.yaml -f compose.seatunnel.yaml` 和 `up -d --build` 重新构建 Worker 镜像，镜像会编译并安装辅助类，Compose 只读挂载启动器。部署集群时为所选 Worker 分组内的每个 Worker 安装同一版本和绑定。

## 数据连接绑定

JSON 对象的键是数据中台连接编号，`product` 填产品代码，`jdbcUrl` 按该产品的地址形态填写，用户名和密码单独填入绑定文件。`schemas` 声明该连接允许访问的库或模式，须包含平台连接上登记的那一个：

- 库即模式的产品（MySQL、MariaDB、TiDB、OceanBase、GBase 8a、Doris、StarRocks、ClickHouse、Hive、TDengine）填库名，JDBC 地址也须指向同一个库。
- InfluxDB 3 的库名写在 JDBC 地址的 `database=` 参数里，`schemas` 固定填 `iox`。令牌填在 `password`，`username` 填任意非空值。
- 库内另有模式的产品，库名写在 JDBC 地址里（达梦的地址可以不带库名），`schemas` 填模式或属主：PostgreSQL、Greenplum、人大金仓、瀚高、优炫、openGauss 填模式名（如 `public`），Oracle、达梦、神通、DB2 填属主（通常是大写），SQL Server、Sybase 填 `dbo` 等模式，SQLite 填 `main`。

JDBC 地址不能带账号、口令或令牌参数。MySQL 协议的地址（MySQL、MariaDB、TiDB、OceanBase、GBase 8a、Doris、StarRocks）还不能带 `serverTimezone`、`connectionTimeZone`、`timezone`、`sessionVariables`、`jdbcCompliantTruncation` 等参数：实测 `serverTimezone=GMT%2B8` 会让写入 MySQL 的 `DATETIME` 整体偏移 8 小时，`jdbcCompliantTruncation=false` 会去掉驱动给会话加的严格模式，越界的值不再报错。平台连接的地址模板默认带有 `serverTimezone=GMT%2B8`，抄到绑定文件时要去掉。

ClickHouse 和 TDengine 的地址不能带时区参数，ClickHouse 的地址也不能指定驱动的实现版本：参数里出现 `time_zone`、`timezone` 或 `clickhouse.jdbc.v` 即拒绝。实测 ClickHouse 的 `use_time_zone=Asia/Shanghai&use_server_time_zone=false` 和 TDengine 的 `timezone=Asia/Shanghai` 都让读出的时间整体多 8 小时。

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

DB Switch 登记的 27 种产品中，整库同步支持 25 种：25 种都可以选作来源，21 种可以选作手动追加的目标（Hive、Sybase、TDengine、InfluxDB 3 除外）。MongoDB 和 Elasticsearch 是文档存储，没有固定的表和字段，不在整库同步的范围内。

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
| StarRocks（`STARROCKS`） | 支持 | DUPLICATE KEY 表 JDBC 追加 | 不支持 | `jdbc:mysql://FE主机:查询端口/库` | `com.mysql.cj.jdbc.Driver` | 读取（含 PRIMARY KEY 表作为周期任务的来源）、追加已实测（3.5）；Worker 建表和固定值已实测。平台核对所依据的元数据已修正，见表后 |
| ClickHouse（`CLICKHOUSE`） | 支持 | 支持 | 不支持 | `jdbc:clickhouse://主机:端口/库` | `com.clickhouse.jdbc.ClickHouseDriver` | 读取、追加已实测（25.8，服务端时区为 UTC 和东八区各一台，驱动 0.11.3 的 all 包）；Worker 建表和固定值已在这个驱动上实测。时间类型不能作为目标，见表后 |
| Hive（`HIVE`） | 支持 | 不支持 | 不支持 | `jdbc:hive2://主机:端口/库` | `org.apache.hive.jdbc.HiveDriver` | 读取已实测（4.1，hive-jdbc 4.1.0 standalone） |
| TDengine（`TDENGINE`） | 支持 | 不支持 | 不支持 | `jdbc:TAOS-WS://主机:端口/库` | `cn.iocoder.yudao.datahub.seatunnel.TdengineSourceDriver`（仓库的适配驱动，内部使用官方驱动） | 读取已实测（3.3.8.8，taos-jdbcdriver 3.10.0，毫秒、微秒、纳秒精度的库各一个） |
| InfluxDB 3（`INFLUXDB3`） | 支持 | 不支持 | 不支持 | `jdbc:arrow-flight-sql://主机:端口/?useEncryption=0&database=库` | `org.apache.arrow.driver.jdbc.ArrowFlightJdbcDriver` | 读取已实测（Core 3.12.3，flight-sql-jdbc-driver 20.0.0，未启用 TLS）。`time` 字段对目标有要求，见表后 |
| Greenplum（`GREENPLUM`） | 支持 | 支持 | 不支持 | `jdbc:postgresql://主机:端口/库` | `org.postgresql.Driver` | 读取、追加已在 Worker 一层实测（6.8）；平台读表结构已在 6.8.1 上对照数据库字典实测，Greenplum 7 未复核，限制见表后 |
| 人大金仓（`KINGBASE`） | 支持 | 支持 | `ON CONFLICT` | `jdbc:kingbase8://主机:端口/库` | `com.kingbase8.Driver` | 待验收 |
| 瀚高（`HIGHGO`） | 支持 | 支持 | `ON CONFLICT` | `jdbc:highgo://主机:端口/库` | `com.highgo.jdbc.Driver` | 待验收 |
| 优炫（`UXDB`） | 支持 | 支持 | `ON CONFLICT` | `jdbc:uxdb://主机:端口/库` | `com.uxsino.uxdb.Driver` | 待验收 |
| openGauss（`OPENGAUSS`） | 支持 | 支持 | SeaTunnel 生成 `ON DUPLICATE KEY UPDATE` | `jdbc:opengauss://主机:端口/库` | `org.opengauss.Driver` | 已实测（轻量版 5.0.3 的 PostgreSQL 兼容库和 Oracle 兼容库，驱动 7.0.0） |
| 神通（`OSCAR`） | 支持 | 支持 | 不支持 | `jdbc:oscar://主机:端口/库` | `com.oscar.Driver` | 待验收 |
| DB2（`DB2`） | 支持 | 支持 | SeaTunnel 生成 `MERGE` | `jdbc:db2://主机:端口/库` | `com.ibm.db2.jcc.DB2Driver` | 已实测（12.1.6，驱动 4.39.19）；驱动版本有要求，见表后 |
| 达梦（`DM`） | 支持 | 支持 | SeaTunnel 生成 `MERGE` | `jdbc:dm://主机:端口` | `dm.jdbc.driver.DmDriver` | 已实测（DM8 2024 年 10 月版，驱动 8.1.3.140） |
| Oracle（`ORACLE`） | 支持 | 支持 | SeaTunnel 生成 `MERGE` | `jdbc:oracle:thin:@主机:端口:SID` 或 `jdbc:oracle:thin:@//主机:端口/服务名` | `oracle.jdbc.driver.OracleDriver` | 已实测（Free 23.26，ojdbc11 23.26） |
| SQL Server（`SQLSERVER`） | 支持 | 支持 | SeaTunnel 生成 `MERGE` | `jdbc:sqlserver://主机:端口;databaseName=库` | `com.microsoft.sqlserver.jdbc.SQLServerDriver` | 已实测（2022，mssql-jdbc 13.4） |
| SQL Server 2000/2005（`SQLSERVER2000`） | 支持 | 支持 | 不支持（没有 `MERGE`） | 同上 | 同上 | 待验收 |
| Sybase（`SYBASE`） | 支持 | 不支持 | 不支持 | `jdbc:sybase:Tds:主机:端口/库` | `com.sybase.jdbc4.jdbc.SybDriver` | 读取已实测（ASE 16.0 SP02，jConnect 16.0 SP02）；时间类型读不出，见表后 |
| SQLite（`SQLITE3`） | 支持 | 支持 | `ON CONFLICT` | `jdbc:sqlite:/绝对路径` | `org.sqlite.JDBC` | 已实测（sqlite-jdbc 3.49） |

ClickHouse、TDengine、InfluxDB 3 仍然关闭的部分（都是实测后关闭的，向导会拒绝对应的目标或字段）：

- **TDengine、InfluxDB 3 作为目标**：两者都没有适合逐行 `INSERT` 的 JDBC 写入方式，只作为来源，启动器也不接受它们作为目标。
- **ClickHouse 的 `DateTime`、`DateTime64` 作为目标**：服务端时区为东八区时，驱动把写入的时间整体多写 8 小时，服务端为 UTC 时结果正确。平台从连接上看不到服务端时区，这两种类型一律不能作为目标，同产品同定义也不行。自动建 ClickHouse 目标表时，来源的时间戳字段没有可用的目标类型，该表会被拒绝。
- **InfluxDB 3 的 `uinteger` 字段**：驱动按有符号 64 位读出，超过 9223372036854775807 的值读成负数。平台不接受这种字段，含这种字段的表不能同步。
- **纳秒时间戳写入小数秒不足 9 位的目标**：InfluxDB 3 的 `time` 和纳秒精度 TDengine 库的 `TIMESTAMP` 写入 6 位小数秒的字段时，第 7 至 9 位被四舍五入（`.123456789` 写成 `.123457`，PostgreSQL 和 Oracle 的 `TIMESTAMP(6)` 都是这样）。平台要求目标字段存得下 9 位小数秒，与 Hive 的 `TIMESTAMP` 相同。PostgreSQL 系、MySQL 系、Doris、StarRocks 最多 6 位，SQL Server 最多 7 位，都不能接收这类字段。InfluxDB 3 的每张表都有 `time`，所以它的表目前只能写入 Oracle、DB2 这类能建 `TIMESTAMP(9)` 的目标，其中只有 Oracle 实测过。

各产品的补充说明（标「实测」的来自上表所列版本的比对结果）：

- **OceanBase** 只适配 MySQL 租户，Oracle 租户的任务会因为标识符引用方式不同而执行失败。实测它的驱动默认把写入的时间从引擎进程的时区换算到服务端时区（服务端为东八区时 `DATETIME` 整体多 8 小时），启动器已固定附带 `serverTimezone=UTC` 使读写都按字面值，绑定文件里不需要也不能再写时区参数。
- **StarRocks** 手动写入前须能读取 `information_schema.tables_config` 并确认目标是 DUPLICATE KEY 明细表。DB Switch 读 StarRocks 元数据的缺口已修正，并在 3.5 上与 `information_schema`、`DESC` 逐项比对：非空字段不再被报成可空，`DATETIME` 的小数秒位数报 6，只有 PRIMARY KEY 表的键算主键（明细表的排序键不算），`BOOLEAN`、`LARGEINT` 按原名报告。整库同步仍把 `DATETIME` 固定按 6 位小数秒核对。随之变化的核对结果：来源可空的字段不能再写入 StarRocks 的非空字段；StarRocks 的非空字段可以写入目标的非空字段，PRIMARY KEY 表可以作为周期任务的来源；`BOOLEAN` 按布尔类型核对。这两类任务已在 3.5 上实测：`BOOLEAN` 与 PostgreSQL 16 的 `BOOLEAN` 互写，StarRocks 作为来源、写入 DUPLICATE KEY 表、写入后再读回，true、false 和空值都逐行一致；PRIMARY KEY 表（联合主键，含非空字段和 `BOOLEAN`）作为周期任务的来源，按主键写入 MySQL 8.0 和 PostgreSQL 16，首次写入、来源更新后重跑、来源不变再跑的结果都与来源一致，来源已删除的行留在目标表。`LARGEINT` 不能同步。
- **ClickHouse**（实测 25.8，驱动 0.11.3）：
  - 读取和写入分别用驱动里的两套实现。读取用默认的新实现，它在语句执行前给得出结果集结构（0.5.0 给不出，这是此前不能作为来源的原因）。新实现写入时浮点极值和带时区的时间字段会被改写，它的二进制写入选项又不按 `INSERT` 的字段清单对位，所以写入时启动器给地址加上 `clickhouse.jdbc.v1=true`，改用同一个包里的旧实现。绑定文件里不用写这个参数。
  - `DateTime`、`DateTime64` 读出的是这个字段在 ClickHouse 里显示的时间：字段带时区的按字段的时区，不带的按服务端时区，原样写入目标，不做换算。在 UTC 和东八区各一台服务端上核对过，含 `DateTime64(3, 'UTC')`、`DateTime('America/New_York')` 和 `DateTime64(3, 'Asia/Shanghai')`。
  - 逐列比对一致的值：`Int8` 至 `Int64`、`UInt8` 至 `UInt64` 的边界值（`UInt64` 最大值写入 PostgreSQL 的 `NUMERIC(20)`），`Decimal(12,4)`、`Decimal(38,10)`、`Decimal(76,20)`，`Float32`、`Float64` 的极值、`NaN`、正负无穷，`Date`（至 2149-06-06）、`Date32`（1900-01-01 至 2299-12-31）、`DateTime`（至 2106-02-07 06:28:15）、`DateTime64(6)` 的边界值，`Bool`，含中文和表情符号的 `String`，空串和空值。20 万行的表行数和汇总一致。`Nullable(...)`、`LowCardinality(...)` 不影响核对。
  - `FixedString` 读出时末尾补的零字节被去掉，只允许同产品同定义。
  - 作为目标：`Date`、`Date32` 和无符号整数只接收 ClickHouse 来源里同定义的字段，`Bool` 接收各产品的布尔字段，时间类型见上。所以其他产品含日期或时间戳字段的表目前写不进 ClickHouse，自动建表也建不出来；ClickHouse 到 ClickHouse 的表不含 `DateTime`、`DateTime64` 时可以。PostgreSQL 写入 ClickHouse 的手动追加和自动建表（含固定字段）、ClickHouse 写入 ClickHouse 的按月分区自动建表，都在 0.11.3 上重新实测过，自动建表在 UTC 和东八区两台服务端各跑一遍。
- **TDengine**（实测 3.3.8.8）只作为来源：
  - `TIMESTAMP` 存的是时间点，读出后按 UTC 的年月日时分秒写入目标。实测同一行在东八区的 `taos` 客户端里显示为 `09:30:15.123`，目标里是 `01:30:15.123`。
  - 小数秒位数取决于库的精度：毫秒库 3 位，微秒库 6 位，纳秒库 9 位。DB Switch 的元数据里带着这个位数，平台按它核对；读不到库的精度时拒绝该字段。
  - 逐列比对一致的值：`TINYINT` 至 `BIGINT` 及其 `UNSIGNED` 形式的边界值，`FLOAT`、`DOUBLE` 的极值，`DECIMAL(18,4)`、`DECIMAL(38,10)`，`BOOL`，含中文和表情符号的 `NCHAR`、`VARCHAR`（`BINARY`），空串和空值；普通表和超级表下的子表；10 万行的表行数和汇总一致。写入 PostgreSQL 16 和 Oracle Free 23（`gvenzl/oracle-free:23-slim` 镜像，ojdbc11 23.26；纳秒库写入 `TIMESTAMP(9)`）。
  - 无符号整数按取值范围核对，目标要宽一档：`TINYINT UNSIGNED` 写入 16 位、`SMALLINT UNSIGNED` 写入 32 位、`INT UNSIGNED` 写入 64 位整数，`BIGINT UNSIGNED` 写入 `NUMERIC(20)` 这样的定点小数。`NCHAR(n)` 按字符计长，`VARCHAR(n)`、`BINARY(n)` 按字节计长。`VARBINARY`、`GEOMETRY` 没有登记，不接受。
- **InfluxDB 3**（实测 Core 3.12.3）只作为来源：
  - 一张表是一个 measurement，模式固定为 `iox`。tag 和 `string` 字段是不限长度的字符，要写入不限长度的目标字段（如 PostgreSQL 的 `TEXT`、Oracle 的 `CLOB`）；`integer` 是 64 位整数，`float` 是 64 位浮点，`boolean` 是布尔。
  - `time` 是纳秒精度的时间点，按 UTC 写入目标，对目标的要求见上。实测写入 Oracle 的 `TIMESTAMP(9)` 9 位小数秒逐值一致（含 1970 年前后 1 纳秒和 2261 年的边界值）；一张 10 万行的表整表写入 Oracle，行数、汇总和不重复的时间个数都与来源一致。
  - 其余字段写入 PostgreSQL 16 逐列一致：64 位整数和浮点的极值、含中文和表情符号及引号的字符、空串、空值。
  - 实测的实例没有启用 TLS，地址带 `useEncryption=0`。启用 TLS 的实例没有测到。
- **Hive** 只作为来源。Hive 的字段都是可空的，不能写入目标的非空字段。实测用的是 hive-jdbc 的 standalone 包，放在单独一份引擎目录里，没有和其他驱动放在同一个 `lib` 下验证共存。
- **Greenplum、GBase 8a、ClickHouse、神通、SQL Server 2000/2005** 作为目标时只能追加，只用于手动任务；向导会在选择周期执行时提示。
- **Oracle、SQL Server、达梦、DB2** 的按主键写入由 SeaTunnel 的方言生成 `MERGE`，**openGauss** 生成 `ON DUPLICATE KEY UPDATE`，都已实测：同一批数据连续写入两次，第二次更新已有的行、插入新增的行，不产生重复。
- **达梦**：实测在默认模式和 Oracle 兼容模式（`COMPATIBLE_MODE=2`）下读写。Oracle 兼容模式下建的 `DATE` 列带时间，在字典和元数据里是 `TIMESTAMP(0)`，平台按时间戳核对；空字符串在这个模式下存成 `NULL`。`VARCHAR` 的长度按字节还是按字符取决于实例参数 `LENGTH_IN_CHAR`，平台从元数据分不出来，一律按字节核对（实测按字节的实例里 2 个汉字写入 `VARCHAR(4)` 失败）。DB Switch 读达梦时曾把所有字段都报成可空（探测语句外面包的一层子查询让驱动丢了非空标记），导致达梦的非空字段不能写入目标的非空字段，现已修正。
- **DB2** 的驱动要用 4.39 及以上（随 Db2 12.1 发布）。实测 `jcc` 11.5.9.0（4.33.31）读取值为空的 `DATE`、`TIMESTAMP` 字段时在驱动内部报空指针，任务失败；4.39.19 正常。DB2 的批量写入不是整批生效：一批里个别行失败时，同批的其他行已经写入，任务仍以失败结束，重跑追加任务前要先清掉这些行。
- **openGauss**：实测 PostgreSQL 兼容库和 Oracle 兼容库（`DBCOMPATIBILITY 'A'`）。Oracle 兼容库里建的 `DATE` 列在字典和元数据里是 `TIMESTAMP(0)`，平台按时间戳核对；空字符串存成 `NULL`；`VARCHAR` 按字节计长（PostgreSQL 兼容库按字符），平台从元数据分不出来，一律按字节核对。实测用的是不带内存表引擎的轻量版；企业版 6.0.0 和 7.0.0 的容器镜像在验收机器上启动失败，没有测到。
- **Greenplum**：实测 6.8 上 Worker 一层的读取和追加，值逐列一致。平台读表结构按服务端报告的大版本分开处理，只支持 6 和 7，其他版本会被拒绝并报出服务端版本。
  - Greenplum 6（PostgreSQL 9.4 一代）读它自己的系统目录。已在 6.8.1 上对普通表、带主键和非空字段的表、分区根表逐项对照 `information_schema` 和主键约束，字段名、类型、长度、精度、非空、主键一致；经 DataForge 读表清单和表结构的路径也已对同一批表核对。尚未在运行中的后端和向导页面上点选验证。
  - Greenplum 6 默认用 GPORCA 生成计划，驱动报不出字段是否可空、是否自增，这两项改从系统目录读取。`serial` 字段的类型名仍显示为 `int4`、`int8`，是否自增以自增标记为准。
  - 分区表请选分区根表。表清单里也会列出子分区，选子分区、外部表、`INHERITS` 子表或临时表时读取被拒绝，并说明原因。
  - Greenplum 6 的建表语句只用于查看，取自服务端的反解析结果，不含属主、权限、注释和统计设置。个别子分区是外部表，或索引与根表不一致时，语句末尾有说明。
  - Greenplum 7 的读取逻辑没有改动，未在真实 Greenplum 7 上复核。上面的可空性补正只对 Greenplum 6 生效；Greenplum 7 在 GPORCA 下是否有同样的问题没有验证。
- **Sybase** 只作为来源。实测 jConnect 16.0 SP02（JDBC 4.0）：整数、`NUMERIC`、`REAL`、`DOUBLE PRECISION`、`DATE`、`BIT`、`VARCHAR`、`UNIVARCHAR`、`TEXT`、`UNITEXT` 读出的值与库内一致；`DATETIME`、`SMALLDATETIME`、`BIGDATETIME`、`TIME` 读取即失败（驱动没有实现 SeaTunnel 读时间戳要用的 `getObject(列, 类型)`），平台不接受这些字段；无符号的 `TINYINT` 大于 127 的值读取溢出，同样不接受。不能作为目标的原因：SeaTunnel 的通用方言用 `setObject(列, null)` 写空值，jConnect 直接拒绝；同一批里中文行后面跟纯英文行时驱动报 `Illegal byte sequence`；空字符串入库后变成一个空格。更新的 jConnect（JDBC 4.2）没有拿到，未验证。
- **SQLite** 的库文件须放在每台 Worker 的同一路径上。SQLite 不强制列类型，来源表要自行保证列值与声明的类型一致。实测声明为 `INTEGER`、`INT` 的列被按 32 位读取，超出范围的值被静默截断，所以来源表的整数列须声明为 `BIGINT`；作为目标时三种声明都能完整保存 64 位整数。SQLite 里除 `INTEGER PRIMARY KEY` 外的主键字段默认可空，来源表的主键要显式写 `NOT NULL`，否则不能写入目标的非空字段。
- **ClickHouse、Hive、TDengine、InfluxDB 3、Sybase、优炫、神通** 在 SeaTunnel 3.0.0 的 JDBC 连接器里没有专用方言，按通用方言读写。

在 DataForge 的 `dataforge.integration` 中配置 `sea-tunnel-worker-groups` 和 `sea-tunnel-database-ids`。设置 `engine-environment-codes.SEATUNNEL` 指向上一步创建的整库同步专用 DS 环境编号。执行发布前，确保连接编号与绑定文件对应。能运行实时同步的 Worker 分组另外登记到 `sea-tunnel-cdc-worker-groups`，这些分组须同时列在 `sea-tunnel-worker-groups` 中；未登记时向导的「实时同步（CDC）」不可选。

## 运行与核对

DS 工作流参数保存连接编号、库表名、字段列表和写入键。Worker 将凭据写入 `/dev/shm` 中当前用户专用的临时任务文件，固定生成 JDBC 查询和参数化写入语句。DS 任务日志只记录包装程序输出，引擎自己的输出不落盘也不进日志：成功时附上引擎统计的读取、写入行数；失败时附上引擎输出的最后一条异常，只取一行，并抹掉本任务用到的账号、密码和地址里的用户名。停止或失败后，可在目标库核对已提交的数据批次。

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

「错误继续执行」的任务可以在向导第四步设置「每台 Worker 并发表数」，取值 1 至 100，不填表示不限制。各表仍是独立的调度节点，DS 会同时下发它们。每个节点的启动器先在本机取得一个并发名额，再启动建表辅助程序和引擎；没有名额的节点在启动器里等待，任务日志记一行「等待并发名额」。使用时注意三点：

- 等待中的节点在 DS 里显示为运行中，也占用 Worker 的执行线程。
- 上限按 Worker 计。分组里有多台 Worker 时，同时同步的表数最多是上限乘以 Worker 数。
- 名额是 `/dev/shm/datahub-full-sync-<系统用户编号>-<任务编号>` 目录下的文件锁。启动器结束时由系统归还，被停止或被杀掉也一样，Worker 重启后不留痕迹。

并发上限没有使用 DS 的任务组。在 DS 3.4.2 上实测，停止一个有节点在任务组里排队的实例，排队的节点不会被取消，实例一直停在「停止中」，同一工作流之后的实例也无法开始。

启用并发上限前，在该任务可能使用的每台 Worker 上先部署配套的 `seatunnel-full-sync-run.py`，再升级 DataForge。旧 Worker 会拒绝含 `concurrency` 的新计划。没有设置上限的任务计划不变，已发布的任务不受影响。

在 DS 3.4.2 的 standalone 上，用这份启动器和一个以休眠代替同步的假引擎核对了 6 张表、上限为 2 的任务：引擎同时最多运行 2 个，一张表失败后其余 5 张照常完成；有 4 张表在排队时停止实例，实例 2 秒内结束，之后没有引擎再启动，下一次运行正常。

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

对于预先建好的目标表，平台在预检、发布和每次运行前按字段名逐个核对来源表和目标表的字段，任何一项不满足都会拒绝并指出字段名。两张表的字段顺序可以不同。

- **字段名**：两张表的字段数相同，每个来源字段在目标表里都有一个同名字段。批任务允许只有大小写不同（Oracle、DB2、达梦把未加引号的名称存成大写，PostgreSQL 存成小写），启动器分别按两边的原名读写。实时同步要求完全同名。
- **标识符**：库名、模式名、表名和字段名须是 63 个字符以内的字母、数字、下划线，且不以数字开头。
- **可空性和自增**：来源可空的字段不能写入非空的目标字段；目标的自增字段不能作为写入目标。
- **类型**：只接受下表登记的类型，按种类和容量比较。未登记的类型、取不到长度或精度的字段一律拒绝。下文的「PostgreSQL 系」指 PostgreSQL、Greenplum、瀚高、优炫、openGauss、人大金仓，「MySQL 系」指 MySQL、MariaDB、TiDB、OceanBase、GBase 8a。

| 种类 | 登记的类型 | 通过条件 |
| --- | --- | --- |
| 定宽整数 | 各产品的 `SMALLINT`、`INT`、`BIGINT`，MySQL 系的 `MEDIUMINT`，ClickHouse 的 `Int8` 至 `Int64`、`UInt8` 至 `UInt64`，TDengine 的 `TINYINT` 至 `BIGINT` 及其 `UNSIGNED` 形式，InfluxDB 3 的 `integer`，达梦、Hive 的 `TINYINT`，SQLite 的 `BIGINT`（`INTEGER`、`INT` 只作为目标） | 目标位宽不小于来源；也可写入整数位足够的定点小数。无符号来源按取值范围核对，目标要宽一档（如 `UInt32` 写入 `BIGINT`，`UInt64` 写入 `NUMERIC(20)`） |
| 定点小数 | `NUMERIC`、`DECIMAL`（含 ClickHouse 的 `Decimal`、TDengine 的 `DECIMAL`），Oracle、达梦的 `NUMBER(p,s)` | 目标的整数位和小数位都不少于来源；小数位为 0 且位数放得进时也可写入整数列（如 `NUMBER(9)` 写入 32 位整数）。未指定精度的 `NUMBER` 拒绝 |
| 浮点 | `REAL`、`FLOAT4`、`DOUBLE`、`FLOAT8`，Oracle 的 `BINARY_FLOAT`、`BINARY_DOUBLE`，ClickHouse 的 `Float32`、`Float64`，TDengine 的 `FLOAT`、`DOUBLE`，InfluxDB 3 的 `float`（64 位），MySQL 系、Doris 的 `FLOAT`（只作为目标），Doris 的 `DOUBLE`（只作为目标） | 目标位宽不小于来源；限制见下 |
| 字符 | `VARCHAR`、`VARCHAR2`、`NVARCHAR`、Sybase 的 `UNIVARCHAR` 和 `UNITEXT`、各类 `TEXT`、`CLOB`、`STRING`，TDengine 的 `NCHAR`（按字符计长）和 `VARCHAR`、`BINARY`（按字节计长），InfluxDB 3 的 tag 和 `string`（不限长度） | 不限长度的目标（PostgreSQL 系 `TEXT`，MySQL 系 `LONGTEXT`，Oracle、达梦、神通的 `CLOB`，Doris、StarRocks、ClickHouse 的 `STRING`，SQL Server 的 `NTEXT`，SQLite 的 `TEXT`）总能写入；否则比较字符容量，见下 |
| 日期 | PostgreSQL、Greenplum、瀚高、优炫、openGauss、达梦、MySQL 系、Doris、StarRocks、SQL Server、Sybase、DB2、Hive 的 `DATE`，ClickHouse 的 `Date`、`Date32` | 两边都是只含日期的类型；也可写入 Oracle 的 `DATE`、SQL Server 的 `DATETIME2`，存为当日零点。ClickHouse 的两种日期作为目标只接收同产品同定义的字段 |
| 时间戳（不带时区） | PostgreSQL 系 `TIMESTAMP`，MySQL 系、Doris、StarRocks 的 `DATETIME`，Oracle 的 `DATE` 和 `TIMESTAMP`，达梦的 `DATETIME`、`TIMESTAMP`，SQL Server 的 `DATETIME2`、`DATETIME`，神通、DB2、Hive、TDengine 的 `TIMESTAMP`，InfluxDB 3 的 `time`，ClickHouse 的 `DateTime`、`DateTime64`（只作为来源） | 目标的小数秒位数不少于来源；取不到位数时拒绝。Hive 的 `TIMESTAMP` 和 InfluxDB 3 的 `time` 固定按 9 位，TDengine 按库的精度（3、6 或 9 位），ClickHouse 的 `DateTime` 按 0 位 |
| 布尔 | PostgreSQL 系、Doris、StarRocks、Hive、DB2 的 `BOOLEAN`，SQL Server、Sybase、达梦的 `BIT`，ClickHouse 的 `Bool`，TDengine 的 `BOOL`，InfluxDB 3 的 `boolean` | 两边都是布尔类型 |

字符长度的计量单位因产品而异。跨产品时，来源按「最多这么多个字符」计，目标按「至少放得下这么多个字符」计：

- 按字符计长的目标（PostgreSQL、Greenplum、瀚高、优炫的 `VARCHAR`，MySQL 系的 `VARCHAR`）：目标长度不小于来源长度。
- 按字节计长或元数据无法区分的目标（Oracle、达梦、神通的 `VARCHAR2`/`VARCHAR`，openGauss、人大金仓、DB2 的 `VARCHAR`，Doris、StarRocks 的 `VARCHAR`）：目标长度不小于来源长度的 4 倍。
- SQL Server 的 `NVARCHAR` 按 UTF-16 码元计长：目标长度不小于来源长度的 2 倍。
- MySQL 系的 `TINYTEXT`、`TEXT`、`MEDIUMTEXT` 有固定的字节上限（255、65 535、16 777 215）：作为目标按上限的四分之一计算能放下的字符数。
- 同一产品、同一计量单位的两个字段，目标长度不小于来源长度即可。

几类容易误判的类型按下面的方式处理，标「实测」的是在上表所列版本上比对出来的：

- **读出会失真的浮点列不能作为来源**（实测）：MySQL、MariaDB、OceanBase 的 `FLOAT` 经驱动读出只有约 6 位有效数字（1234567 读成 1234570），TiDB 的极小值也失真；Doris 的 `FLOAT`、`DOUBLE` 库内值精确，但读出分别只有 7 位、16 位有效数字（0.30000000000000004 读成 0.3）。这些列同产品同定义也不能同步，只能作为目标。MySQL 系的 `DOUBLE` 和 StarRocks 的 `FLOAT`、`DOUBLE` 读写都精确。
- MySQL 系的 `FLOAT(M,D)`、`DOUBLE(M,D)` 把写入的值按 D 位小数取整后保存，作为目标只接收同产品同定义的字段；其他浮点来源要写入不带 `(M,D)` 的 `FLOAT`、`DOUBLE`。
- Oracle 的 `DATE` 带时间，按 0 位小数秒的时间戳处理：作为来源时目标要用时间戳类型，作为目标时可以接收只含日期的来源。神通、人大金仓的 `DATE` 在 Oracle 兼容模式下也可能带时间，尚未核对，只允许同产品同定义。达梦、openGauss 实测在 Oracle 兼容模式下把 `DATE` 列建成 `TIMESTAMP(0)`，元数据里叫 `DATE` 的字段只含日期，按日期核对。
- SQL Server 的 `DATETIME` 精度约为 3.33 毫秒：作为来源按 3 位小数秒处理，作为目标只接收整秒的来源（实测 `.123456` 被取整成 `.123`，`23:59:59.999` 进位到次日）。
- SQL Server 的 `VARCHAR`、`TEXT` 受排序规则的代码页限制，存不下的字符被静默替换成问号（实测中文写入默认排序规则的 `VARCHAR` 变成 `????`）。跨产品的字符字段只能写入 `NVARCHAR`、`NTEXT`；同产品的 `VARCHAR` 之间可以同步，两边的排序规则须一致，平台从元数据看不到排序规则，需要自行确认。
- MySQL 系 `DATETIME` 的小数秒位数取元数据位数和显示长度（19 为整秒，26 为 6 位）推出的位数中较大的一个。DB Switch 读 TiDB 的位数曾恒为 0，现已改读 `information_schema` 的 `DATETIME_PRECISION`，与显示长度一致（实测 8.5）。
- PostgreSQL 系、Oracle、达梦、神通的日期可以早于公元 1 年。MySQL、TiDB、MariaDB、OceanBase 的驱动实测都默认给会话加严格模式（服务端关闭严格模式也一样），越界的日期和超长的值让任务失败，可以接收这些来源；目标字段的字符集存不下的字符在 MySQL、MariaDB、OceanBase 上同样让任务失败，TiDB 不强制字段字符集，原样保存。GBase 8a 的驱动尚未核对，不接收这些来源的日期和时间戳。
- ClickHouse 的 `Date`、`Date32` 取值范围窄，无符号整数存不下负数：作为来源按种类和容量核对，作为目标只接收同产品同定义的字段。`DateTime`、`DateTime64` 只作为来源（实测东八区的服务端上写入多 8 小时）。`FixedString` 只允许同产品同定义。
- Oracle 把空字符串存成 `NULL`（实测）：写入 Oracle 的非空字段时空字符串会让任务失败，写入可空字段时变成 `NULL`。达梦、openGauss 的 Oracle 兼容模式实测也是这样。
- 带时区的时间戳、MySQL 的 `TIMESTAMP`/`TINYINT`/`BIT`/`TIME`、定长 `CHAR`（跨产品）、JSON、二进制、数组等类型不接受。同一产品内，登记为「只允许同产品同定义」的类型在两边定义完全一致时可以同步。

平台放行、但运行时会失败的值（任务失败，目标不写入，不会写错）：

- 写入 Oracle `BINARY_DOUBLE` 的浮点数绝对值超出约 1e-130 至 1e126（驱动按 `NUMBER` 绑定），报 Overflow 或 Underflow。
- 写入 MySQL、TiDB `FLOAT` 和达梦 `REAL` 的 32 位最大值 3.4028235e38，报 Out of range 或 Digital overflow。
- 写入 DB2 `DOUBLE` 的次正规数（如 5e-324）。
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
- DolphinScheduler 工作流：在平台删除任务时，平台会一并删除它在 DS 上已下线的工作流和调度，DS 里这个工作流的运行实例也随之删除，无需手工处理（已在 DS 3.4.2 上核对）。调度器当时不可用或拒绝删除时，任务照常删除，平台服务日志会记下一行「任务已删除，调度器上的工作流未能清理」和工作流编号，请按编号到 DS 手工删除。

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
5. 启用 ClickHouse 来源、TDengine 或 InfluxDB 3 来源前，先在该任务可能使用的每台 Worker 上按[安装整库同步 Worker](#安装整库同步-worker)换装驱动并部署配套的 `seatunnel-full-sync-run.py`，再升级 DataForge。`clickhouse-jdbc` 要从 0.5.0 换成 0.11.3 的 all 包并删掉旧包：新启动器写入 ClickHouse 时会给地址加 `clickhouse.jdbc.v1=true`，没有在 0.5.0 上验证。这一项没有平台库迁移，已发布的 ClickHouse 目标任务不用重新发布。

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
