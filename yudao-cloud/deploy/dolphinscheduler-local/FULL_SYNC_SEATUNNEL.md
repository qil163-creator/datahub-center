# DolphinScheduler 的 SeaTunnel Worker

整库同步使用 DolphinScheduler 3.4.2 的原生 `SEATUNNEL` 节点。DS Worker 以本机模式运行 SeaTunnel Zeta 3.0.0，在实例中记录任务开始、成功、失败和停止。整库逐表读取 PostgreSQL、MySQL 或 MariaDB，通过 JDBC 向现有目标表追加。目标表需要与来源表核对同名字段、类型和容量。

## 安装整库同步 Worker

1. 在 Linux Worker 准备 Python 3.10 以上版本、`/opt/java17` 下的 JDK 17，以及带可写 `/dev/shm` 的运行环境。仓库本地 DS 镜像已包含 Python 和 JDK 17。
2. 下载并验证 Apache SeaTunnel 3.0.0 发行包，解压到 Worker 的 `/opt/seatunnel`。用发行包的插件安装器安装 `connector-jdbc`，把 PostgreSQL JDBC、MySQL Connector/J、MariaDB Connector/J 中实际使用的驱动放到发行包的 `lib/` 下。 [SeaTunnel Zeta 安装文档](https://seatunnel.apache.org/docs/3.0.0/engines/zeta/download-seatunnel/) · [JDBC 驱动要求](https://seatunnel.apache.org/docs/3.0.0/connectors/sink/Jdbc/)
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

在 DataForge 的 `dataforge.integration` 中配置 `sea-tunnel-worker-groups` 和 `sea-tunnel-database-ids`。设置 `engine-environment-codes.SEATUNNEL` 指向上一步创建的整库同步专用 DS 环境编号。执行发布前，确保连接编号与绑定文件对应。

## 运行与核对

DS 工作流参数保存连接编号、库表名和字段列表。Worker 将凭据写入 `/dev/shm` 中当前用户专用的临时任务文件，固定生成 JDBC 查询和参数化写入语句。DS 任务日志记录包装程序输出。追加任务执行失败即停止。停止或失败后，可在目标库核对已提交的数据批次。

本地校验 Worker 参数、写入 SQL 和连接绑定的单元测试可以在 `deploy/dolphinscheduler-local` 运行。

```bash
python3 -B test_seatunnel_full_sync_run.py
```

## 数据同步原文作业

「数据同步」中的 SeaTunnel 实时、一次性和周期任务都由 DS 原生 `SEATUNNEL` 节点运行。该节点使用任务中保存的 SeaTunnel 配置。整库同步的受管启动器只接受逐表 JDBC 计划，因此请为原文作业单独创建一个 DS 环境。

1. 在目标 Worker 分组的每台机器上安装官方 SeaTunnel 客户端，在 DS 环境中将 `SEATUNNEL_HOME` 指向发行包根目录（例如 `/opt/seatunnel`）。为执行租户配置 Java 运行环境和 Zeta 集群连接，并在引擎端安装作业使用的连接器及驱动。
2. 在 DataForge 的 `dataforge.access.seatunnel` 下设置 `ds-project-code`（DS 项目编号）、`worker-group`（Worker 分组）、`tenant-code`（DS 执行租户）与 `environment-code`（该原生客户端环境编号）。为 DataForge 的 DS 账号授予该项目的工作流管理权限，以及在 DS 资源中心创建和读取作业配置文件的权限。Worker 的执行租户需要能读取这些资源。JSON/HOCON 原文可能含连接凭据，请限制资源文件和 Worker 工作目录的读取权限。
3. 发布一项可核对输出的小型批作业，在 DS 工作流实例中打开 `SEATUNNEL` 节点，并对照目标端的结果。在使用实时任务前，再提交一项测试流作业，从 DataForge 请求停止，确认 DS 实例与 Zeta 作业均已退出。

已有部署切换前，请先在旧 Zeta 集群结束仍运行的直连作业，并核对已写入的数据。历史执行记录保留 Zeta 作业编号供人工核查。切换后，DataForge 按 DS 工作流实例跟踪和停止新作业。
