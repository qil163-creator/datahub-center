# 整库同步 SeaTunnel Worker

整库同步使用 DolphinScheduler 3.4.2 的原生 `SEATUNNEL` 节点。DS Worker 以本机模式运行 SeaTunnel Zeta 3.0.0，在实例中记录任务开始、成功、失败和停止。整库逐表读取 PostgreSQL、MySQL 或 MariaDB，通过 JDBC 向现有目标表追加。目标表需要与来源表核对同名字段、类型和容量。

## 安装 Worker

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

DS 工作流参数保存连接编号、库表名和字段列表。Worker 将凭据写入 `/dev/shm` 中当前用户专用的临时任务文件，固定生成 JDBC 查询和参数化写入语句。引擎原始输出留在进程内部，DS 任务日志记录包装程序输出。停止运行时，DS 结束 Worker 中的本机 Zeta 进程，已提交的数据批次可在目标库核对。

本地校验 Worker 参数、写入 SQL 和连接绑定的单元测试可以在 `deploy/dolphinscheduler-local` 运行。

```bash
python3 -B test_seatunnel_full_sync_run.py
```
