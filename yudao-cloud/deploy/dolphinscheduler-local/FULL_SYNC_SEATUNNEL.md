# DolphinScheduler 的 SeaTunnel Worker

整库同步只使用 SeaTunnel Zeta 一种执行引擎，由 DolphinScheduler 3.4.2 的原生 `SEATUNNEL` 节点调度，在实例中记录任务开始、成功、失败和停止。目标表需要预先建好，并与来源表核对同名字段、类型和容量。

- **手动和周期任务**是批任务。DS Worker 以本机模式运行 SeaTunnel Zeta 3.0.0，逐表读取 PostgreSQL、MySQL 或 MariaDB，写入现有目标表：目标为 PostgreSQL、MySQL、MariaDB 时走 JDBC，目标为 Doris 时走 Stream Load。手动任务追加，周期任务按主键写入。Doris 只能作为目标。
- **实时同步（CDC）**把 MySQL 或 PostgreSQL 的数据变更持续写入 MySQL 或 PostgreSQL。作业运行在常驻的 Zeta 服务上，DS 实例负责提交、守护和停止。安装和运维见[实时同步（CDC）](#实时同步cdc)。

## 安装整库同步 Worker

1. 在 Linux Worker 准备 Python 3.10 以上版本、`/opt/java17` 下的 JDK 17，以及带可写 `/dev/shm` 的运行环境。仓库本地 DS 镜像已包含 Python 和 JDK 17。
2. 下载并验证 Apache SeaTunnel 3.0.0 发行包，解压到 Worker 的 `/opt/seatunnel`。用发行包的插件安装器安装 `connector-jdbc`，把 PostgreSQL JDBC、MySQL Connector/J、MariaDB Connector/J 中实际使用的驱动放到发行包的 `lib/` 下。需要写入 Doris 时再安装 `connector-doris`，并保留 MySQL Connector/J（连接器用它经 FE 查询端口核对目标表）。 [SeaTunnel Zeta 安装文档](https://seatunnel.apache.org/docs/3.0.0/engines/zeta/download-seatunnel/) · [JDBC 驱动要求](https://seatunnel.apache.org/docs/3.0.0/connectors/sink/Jdbc/) · [Doris 写入连接器](https://seatunnel.apache.org/docs/3.0.0/connectors/sink/Doris/)
3. 把仓库的 `seatunnel-full-sync-run.py` 以 `0755` 安装到 `/opt/datahub/seatunnel/bin/seatunnel.sh`。在整库同步使用的 DS 环境设置 `SEATUNNEL_HOME=/opt/datahub/seatunnel`。DS 的原生任务识别 `seatunnel.sh` 文件名，受管入口调用位于 `/opt/seatunnel` 的官方发行包。将运行入口、发行包和驱动设置为 DS 执行用户只读。
4. 把数据连接绑定文件以只读方式放到 `/opt/datahub/seatunnel/conf/connections.json`。仅限指定执行用户或其专用用户组读取文件，使用来源只读账号和目标必要写权限。

使用现有本地 Compose 时，在启动参数中追加 `-f compose.seatunnel.yaml`。设置 `DS_SEATUNNEL_HOME` 为已准备的发行包目录，`DS_SEATUNNEL_CONNECTIONS_FILE` 为绑定文件绝对路径。部署集群时为所选 Worker 分组内的每个 Worker 安装同一版本和绑定。

## 数据连接绑定

JSON 对象的键是数据中台连接编号。`schemas` 声明该连接允许访问的物理模式。MySQL 和 MariaDB 使用对应的库名，JDBC 地址也须指向该库。PostgreSQL 的库名在 JDBC 地址中指定，可通过 `schemas` 声明一个或多个模式。用户名和密码单独填入绑定文件。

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

在 DataForge 的 `dataforge.integration` 中配置 `sea-tunnel-worker-groups` 和 `sea-tunnel-database-ids`。设置 `engine-environment-codes.SEATUNNEL` 指向上一步创建的整库同步专用 DS 环境编号。执行发布前，确保连接编号与绑定文件对应。能运行实时同步的 Worker 分组另外登记到 `sea-tunnel-cdc-worker-groups`，这些分组须同时列在 `sea-tunnel-worker-groups` 中；未登记时向导的「实时同步（CDC）」不可选。

## 运行与核对

DS 工作流参数保存连接编号、库表名、字段列表和写入键。Worker 将凭据写入 `/dev/shm` 中当前用户专用的临时任务文件，固定生成 JDBC 查询和参数化写入语句。DS 任务日志记录包装程序输出。任务执行失败即停止。停止或失败后，可在目标库核对已提交的数据批次。

写入方式由任务的执行方式决定：

| 执行方式 | 目标 | 写入方式 | 约束 |
| --- | --- | --- | --- |
| 手动 | PostgreSQL、MySQL、MariaDB | `INSERT` 追加 | 只能发起一次，失败不自动重试，避免部分成功后重复写入 |
| 手动 | Doris | Stream Load 追加 | 目标须是 DUPLICATE KEY 表；其余同上 |
| 周期（Cron） | PostgreSQL、MySQL、MariaDB | PostgreSQL 用 `INSERT … ON CONFLICT (主键) DO UPDATE`，MySQL 和 MariaDB 用 `INSERT … ON DUPLICATE KEY UPDATE` | 来源表和目标表须有相同的非空主键；可以配置失败重试 |
| 周期（Cron） | Doris | Stream Load，由 Doris 按键覆盖 | 目标须是 UNIQUE KEY 表，键列与来源主键一致；可以配置失败重试 |

周期任务保留目标表中来源已不存在的行，不做删除。Doris 的 AGGREGATE KEY 表和无法从建表语句确认模型的表不能作为目标。

写入 Doris 时启动器为每张表开启两阶段提交的 Stream Load，数据在 SeaTunnel 提交后才对查询可见；标签前缀每次运行唯一。导入使用 JSON 格式、严格模式和零容错，任何一行无法转换都会让该表导入失败。失败或停止后，请在 Doris 核对该表是否已有本次运行提交的数据，再决定是否重跑。大表受 Doris 事务超时和 BE 导入限制约束，首次使用请先用小表验收。MySQL 和 MariaDB 的 `ON DUPLICATE KEY UPDATE` 对任意唯一索引冲突都会触发更新；目标表若在主键之外还有唯一索引，请先确认这符合预期。

同一产品内的同步接受定义完全一致的常用标量类型，包括整数、定点和浮点数、定长与变长字符、日期和时间戳。跨产品只接受不丢精度的整数、定点数、日期和文本组合。JSON、二进制、MySQL 的 `TINYINT`/`BIT`/`TIME` 等类型会在执行预检时被拒绝。

写入 Doris 时接受的组合：

| 来源类型 | Doris 目标类型 | 条件 |
| --- | --- | --- |
| `SMALLINT`、`MEDIUMINT`、`INT`、`BIGINT` | `SMALLINT`、`INT`、`BIGINT` | 目标位宽不小于来源 |
| `NUMERIC`、`DECIMAL` | `DECIMAL` | 目标的整数位和小数位都不少于来源 |
| `DATE` | `DATE` | — |
| PostgreSQL `TIMESTAMP`（不带时区）、MySQL/MariaDB `DATETIME` | `DATETIME` | 目标小数秒位数不少于来源，例如 PostgreSQL 默认的 6 位对应 `DATETIME(6)` |
| PostgreSQL `BOOLEAN` | `BOOLEAN` | — |
| `VARCHAR` | `VARCHAR` | 目标长度不少于来源长度的 4 倍（Doris 按 UTF-8 字节计长） |
| `VARCHAR`、各类 `TEXT` | `STRING` | — |

浮点数、带时区的时间戳和 MySQL `TIMESTAMP` 不能写入 Doris。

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

- 设置 `wal_level=logical`，`max_replication_slots` 和 `max_wal_senders` 大于 0，并在 `pg_hba.conf` 允许 Zeta 节点建立复制连接。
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

作业配置里带有数据库口令，`job-info` 的返回不要贴到工单或聊天里。

**永久下线后的清理**

任务不再使用时，先在平台停止并下线，再做下面的清理。

- PostgreSQL 来源：删除该任务的复制槽和发布。不删除复制槽会让 WAL 持续堆积。

  ```sql
  SELECT pg_drop_replication_slot('dh_full_sync_<任务编号>');
  DROP PUBLICATION IF EXISTS dh_full_sync_<任务编号>;
  ```

- Zeta 断点存储：按作业编号删除该任务各次启动留下的断点目录。

### 验收清单

实时同步的启动器逻辑有单元测试覆盖，下列行为依赖真实的 Zeta 服务、DS 和来源库，上线前请在验收环境逐项确认。

1. 两个方向各建一个小任务（MySQL 到 PostgreSQL、PostgreSQL 到 MySQL），启动后核对现有数据，再在来源做插入、更新、删除，核对目标数据。
2. 目标表名与来源表名不同的映射、以及「保留目标数据」的删除处理，各验证一次。
3. 在列表停止任务，确认 DS 实例结束、Zeta 作业结束。停止期间在来源写入数据，再启动，确认实例日志显示从上一个作业的断点继续，且停止期间的变更已同步。
4. 直接取消 Zeta 作业或重启 Zeta 服务，确认列表显示「已中断」，「恢复运行」后从断点继续。
5. 执行「重新同步」，确认数据重新读取。PostgreSQL 来源同时确认复制槽被复用，没有多出新的复制槽。
6. PostgreSQL 来源：确认发布 `dh_full_sync_<任务编号>` 只包含所选的表；使用 DBA 预建发布时，确认作业能直接使用。
7. 用不带账号的请求访问 Zeta REST，确认被拒绝；从 Worker 以外的主机访问，确认端口不可达。

## 升级已有部署

1. 按上文在目标 Worker 分组安装 SeaTunnel、启动器和连接绑定，并登记 `sea-tunnel-worker-groups`、`sea-tunnel-database-ids` 和 `engine-environment-codes.SEATUNNEL`。按主键写入和实时同步都需要本版本的 `seatunnel-full-sync-run.py`；已安装旧版启动器的 Worker 须替换该文件，否则周期任务和实时任务会被旧启动器拒绝。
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
