# DolphinScheduler 与数据中台任务插件部署手册

先完成 [Linux 原生版](linux.md) 或 [Docker 版](docker.md) 的主机准备、平台 PostgreSQL、平台配置和 Maven 构建，再选下面对应的一节。两套方案选一套，同一台主机只部署一个监听 `12345` 的 DS。命令在 **Linux 服务器的 root Bash** 执行，源码位置与主手册一致。

本次部署同时交付 **DS、DB Switch 和 DataX 202308**。使用整库同步选择 DataX 时，需要在被选中的每台 DS Worker 安装 DataX、Python、Java 及对应 reader/writer。若只有 DS 画布上的 DATAX 图标，DS 已知道怎样提交这种任务，Worker 仍需要上述程序。DataX 在 Worker 上按任务启动进程，运行结束后退出，日常由 DS 接收提交、分派、控制状态和采集日志。Linux 和 Docker 都要完成第 5.1 节，并按第 5.2 节验收 DataX 入 Doris。

> **整库同步引擎变更：** 整库同步已统一由 DS 调度 SeaTunnel Zeta 执行，向导不再提供 DataX 和 DB Switch。新部署按 [整库同步 Worker 安装与绑定](../../deploy/dolphinscheduler-local/FULL_SYNC_SEATUNNEL.md) 准备 SeaTunnel Worker 并用它完成整库同步验收。本手册中「整库同步 → 新增」选择 DB Switch 或 DataX 的验收步骤已不能执行；平台不再保留这两种引擎的整库同步任务，相应安装内容仅供回收 Worker 上的旧程序时参考。

生产数仓为 Doris，先根据 [Doris 原生部署](doris.md) 或 [Doris 容器部署](doris-docker.md) 准备数仓，再按第 5.2 节完成到数仓的独立验收。

本文部署 DS **3.4.2** 的 API、Master、Worker、Alert 四个独立角色。DS 的工作流、权限、分组、环境和历史实例持久化到专用 PostgreSQL 数据库 `dolphinscheduler`，角色注册到 ZooKeeper。这是一台机器、一套元库、一个 Worker 的起步拓扑；主机停机期间不能调度。需要持续可用的生产集群时，将 API/Master/Worker 按角色分布到多台机器，使用多节点 ZooKeeper、受备份的高可用元库以及所有 Worker 可访问的资源存储。[官方集群安装](https://github.com/apache/dolphinscheduler/blob/3.4.2/docs/docs/en/guide/installation/cluster.md) · [官方 3.4.2 部署清单](https://github.com/apache/dolphinscheduler/blob/3.4.2/deploy/docker/docker-compose.yml)

| 组件 | 安装位置与用途 |
| --- | --- |
| DS 3.4.2 与 Java 8 | API 提供网页和 REST，Master 编排任务，Worker 运行任务，Alert 转发告警。示例每个角色 JVM 上限 1 GiB，另给任务进程、ZooKeeper、元库及操作系统预留内存 |
| `datahub-task-dbswitch-3.4.2.jar` | API、Master 和对应 Worker 的 `$DOLPHINSCHEDULER_HOME/plugins/task-plugins/`。本仓库的原生 `DBSWITCH` 类型，由其 SPI 加载 |
| DB Switch Runner 与 Java 25 | 实际执行数据迁移的 Worker。每个入组 Worker 都需要启动程序、Runner、相同的只读连接绑定和所用 JDBC 驱动 |
| PostgreSQL、ZooKeeper | 各自持久化。Docker 示例如下将两者端口留在容器私网。Linux 中 ZooKeeper 绑定本机 `2181`。仅运维人员访问 DS API/UI。Master、Worker 与监控端口限制在集群内 |
| DataX 202308、Python 3、Java 8、reader/writer | 在每台 DataX Worker 安装，按第 5.1 节验证 DS 原生节点并按第 5.2 节验证 Doris 入仓 |
| SeaTunnel、Flink、Spark | 使用这些引擎的任务，再按第 5.3 节部署所选运行环境 |

## 1. Linux 原生安装

适用于 [Linux 原生版](linux.md) 的 Ubuntu 24.04、同机 PostgreSQL 16、`/opt/datahub/jdk25` 和系统账号 `datahub`。DS 服务和 Worker 使用独立账号。`dhsync` 是 Linux Worker 运行任务的非 root 身份，后面在 DS 租户管理中填写同名编码。

### 1.1 构建 Runner 并确认环境

```bash
set -euo pipefail
backend=/opt/datahub/src/yudao-cloud
guide="$backend/docs/deployment/ds"
test -x /opt/datahub/jdk25/bin/java
cd "$backend"
runner_dir=yudao-framework/yudao-dbswitch/yudao-dbswitch-runner/target
if ! compgen -G "$runner_dir/*-worker.jar" >/dev/null; then
  runuser -u dhbuild -- env JAVA_HOME=/opt/datahub/jdk25 PATH=/opt/datahub/jdk25/bin:/opt/datahub/maven/bin:/usr/bin:/bin \
    /opt/datahub/maven/bin/mvn -pl :yudao-dbswitch-runner -am package -DskipTests
fi
ls -lh "$runner_dir"/*-worker.jar
runuser -u postgres -- psql -XAt -d postgres -c 'SHOW port'
ss -ltn | grep -E ':12345|:2181|:1234|:1235|:5678|:5679|:50052|:50053' || true
```

`SHOW port` 应返回 `5432`。如已安装 DS 或 ZooKeeper，请复用现有服务，并按项目的[已有集群插件安装步骤](../../deploy/dolphinscheduler-local/README.md#整库同步的-db-switch-执行环境) 分发插件。以下脚本用于全新实例，检查已有路径、账号、库名和端口后才安装。

### 1.2 安装服务与初始化元数据库

```bash
bash "$guide/native-install.sh"
```

脚本会从 Apache 下载带 SHA-512 校验的 DS 3.4.2、ZooKeeper 3.9.3，并从 Adoptium 下载并按 SHA-256 校验 Java 8；从当前 DS 的任务 API 编译插件并运行项目插件契约检查；生成独立的 PostgreSQL `dsmeta` 账号和元数据库；运行 DS 官方 `tools/bin/upgrade-schema.sh`；创建 systemd 单元并开机启动。项目原生 JAR 由上一步 Java 25 构建。安装不涉及平台业务库的基线或迁移。[DS 发行包](https://archive.apache.org/dist/dolphinscheduler/3.4.2/) · [官方 Worker 类加载目录](https://github.com/apache/dolphinscheduler/blob/3.4.2/dolphinscheduler-worker/src/main/bin/start.sh)

| Linux 路径 | 内容 |
| --- | --- |
| `/opt/dolphinscheduler` | 发行包、各角色配置、插件 |
| `/opt/datahub/ds-software` | DS 用 Java 8 和 ZooKeeper |
| `/etc/datahub-ds` | 角色环境和仅元库使用的私密连接配置 |
| `/opt/datahub/dbswitch` | `bin/run`、`lib/runner.jar`、`conf/connections.json`、按需的 `drivers/` |
| `/var/lib/datahub-zookeeper`、`/var/lib/datahub-ds-work` | 注册数据、持久化的 DS 本地工作及资源目录 |

```bash
systemctl --no-pager --full status datahub-zookeeper datahub-ds@{api-server,master-server,worker-server,alert-server}
for i in {1..90}; do curl -fsS http://127.0.0.1:12345/dolphinscheduler/actuator/health && break; sleep 2; done
curl -fsS http://127.0.0.1:12345/dolphinscheduler/actuator/health
runuser -u postgres -- psql -XAt -d dolphinscheduler -c "SELECT to_regclass('public.t_ds_user')"
runuser -u dhsync -- test -x /opt/datahub/dbswitch/bin/run
runuser -u dhsync -- /opt/datahub/jdk25/bin/java -version
```

检查 API 返回 `UP` 且元库返回 `t_ds_user`。先完成第 3 节网页配置再运行任务。

## 2. Docker Compose 安装

使用 [Docker 版](docker.md) 准备的 Linux Docker Engine、Compose v2、外部网络 `datahub` 和编译完成的 Runner。这里创建独立 Compose 项目 `datahub-ds`，PG 和 ZooKeeper 有独立数据卷。DataForge 通过 `ds-api:12345` 访问 DS，DS Worker 通过 `datahub` 网络或数据库内网访问源和目标。Worker 连接串中的 `127.0.0.1` 指 Worker 容器自身。

### 2.1 准备构建目录与私密配置

```bash
set -euo pipefail
backend=/opt/datahub/src/yudao-cloud
guide="$backend/docs/deployment/ds"
ds_stack=/opt/datahub/ds-compose
docker network inspect datahub >/dev/null
runner_dir="$backend/yudao-framework/yudao-dbswitch/yudao-dbswitch-runner/target"
shopt -s nullglob
runners=("$runner_dir"/*-worker.jar)
[[ ${#runners[@]} == 1 ]] || { echo '请先完成 Docker 主手册的后端与 Runner 构建'; exit 1; }
# 首次安装。在已有目录执行升级请见第 6 节。
test ! -e "$ds_stack"
install -d -m 0700 "$ds_stack" "$ds_stack/build"
install -m 0644 "$guide/compose.yaml" "$ds_stack/compose.yaml"
install -m 0755 "$guide/init-meta.sh" "$ds_stack/init-meta.sh"
install -m 0644 "$guide/Dockerfile" "$ds_stack/build/Dockerfile"
cp -a "$backend/yudao-framework/yudao-spring-boot-starter-biz-dolphinscheduler/runtime/dbswitch" "$ds_stack/build/plugin"
install -m 0644 "${runners[0]}" "$ds_stack/build/runner.jar"
install -m 0755 "$backend/deploy/dolphinscheduler-local/dbswitch-run.sh" "$ds_stack/build/dbswitch-run.sh"
install -d -o root -g 24081 -m 0750 "$ds_stack/worker-conf"
printf '{}\n' > "$ds_stack/worker-conf/connections.json"
chown root:24081 "$ds_stack/worker-conf/connections.json"
chmod 0640 "$ds_stack/worker-conf/connections.json"
cd "$ds_stack"
(umask 077; printf 'DS_PG_ADMIN_PASSWORD=%s\nDS_META_PASSWORD=%s\n' "$(openssl rand -hex 32)" "$(openssl rand -hex 32)" > .env)
docker build -t datahub/ds-dbswitch:3.4.2 ./build
docker compose config --quiet
```

镜像复用官方 3.4.2 Worker 镜像内完整的发行包，构建时检查全部四种角色的入口、插件 SPI 和 Java 25。所有角色使用同一版本的程序，各自启动所属进程。Worker 连接文件只读挂载，镜像构建上下文中只有插件源码、启动器和 Runner。`.env` 保存元库密码，请随元库备份单独保管。已经存在的卷需要当初初始化时使用的口令。模板固定了含 Linux amd64、arm64 的官方 Worker 镜像清单 digest。镜像继承 Temurin 证书入口，Compose 的 `command` 分别选择各角色的前台启动脚本。[官方 Worker 镜像构建文件](https://github.com/apache/dolphinscheduler/blob/3.4.2/dolphinscheduler-dist/src/main/docker/worker-server.dockerfile) · [API 启动脚本](https://github.com/apache/dolphinscheduler/blob/3.4.2/dolphinscheduler-api/src/main/bin/start.sh) · [Worker 启动脚本](https://github.com/apache/dolphinscheduler/blob/3.4.2/dolphinscheduler-worker/src/main/bin/start.sh)

### 2.2 启动依赖、建表、启动 DS

```bash
cd /opt/datahub/ds-compose
docker compose up -d --wait ds-meta ds-zookeeper
docker compose --profile init run --rm ds-schema
docker compose exec -T ds-meta psql -U postgres -d dolphinscheduler -Atc "SELECT to_regclass('public.t_ds_user')"
docker compose up -d ds-master ds-worker ds-alert ds-api
docker compose ps
for i in {1..90}; do curl -fsS http://127.0.0.1:12345/dolphinscheduler/actuator/health && break; sleep 2; done
curl -fsS http://127.0.0.1:12345/dolphinscheduler/actuator/health
docker compose exec -T --user dhsync ds-worker /opt/java25/bin/java -version
docker compose exec -T --user dhsync ds-worker test -r /opt/datahub/dbswitch/conf/connections.json
```

`ds-schema` 是一次性初始化容器，退出码 0 后再启动 DS。数据库应返回 `t_ds_user`。如果 API 尚未就绪，用 `docker compose logs --tail=100 ds-api ds-master ds-worker` 定位失败角色。普通重启使用 `docker compose up -d`，保留命名卷。

## 3. 在 DS 网页配置项目、权限、分组与环境

从管理员自己的电脑开 SSH 隧道。在终端按提示输入与主手册相同的 SSH 用户和服务器地址，保持该终端打开。访问 `http://127.0.0.1:22345/dolphinscheduler/ui/`。这里用本机 `22345`，便于与已有开发 DS 区分。

```bash
read -rp 'SSH 登录目标，例如 ops@10.0.0.12：' DS_SSH_TARGET
ssh -N -L 127.0.0.1:22345:127.0.0.1:12345 "$DS_SSH_TARGET"
```

1. 全新 DS 使用官方初始账号 `admin`、密码 `dolphinscheduler123` 登录，立即修改管理员密码。打开 **监控中心 → Master/Worker** 确认均有在线实例。[默认账号与权限说明](https://github.com/apache/dolphinscheduler/blob/3.4.2/docs/docs/en/guide/security/security.md)
2. 打开 **安全中心 → 租户管理 → 创建租户**，租户编码填 `dhsync`，选择默认队列。若队列下拉为空，先到「队列管理」创建队列，队列名和队列值都填 `default`。租户编码须与 Worker 内已建好的 Linux 账号一致。
3. 打开 **安全中心 → 用户管理 → 创建用户**，建专用普通账号 `datahub_dispatch`，绑定租户 `dhsync`。用该普通账号登录，在 **项目管理 → 创建项目** 新建 `datahub-prod`。若复用项目，管理员在用户管理授权该项目的工作流创建、发布、执行、查询实例和日志权限。记录项目详情 URL 中 `projects/` 后的数字，作为 **DS 项目 code**。
4. 管理员打开 **安全中心 → Worker 分组管理 → 创建 Worker 分组**，名称 `datahub-dbswitch`，只选部署了插件及绑定的在线 Worker 地址，点确定。Worker 重建后在此核对地址。
5. 打开 **安全中心 → 环境管理 → 创建环境**，名称 `datahub-dbswitch-java25`，绑定 `datahub-dbswitch`。Linux 环境配置填 `export DBSWITCH_JAVA_HOME=/opt/datahub/jdk25`；Docker 填 `export DBSWITCH_JAVA_HOME=/opt/java25`，保存。
6. 打开 **安全中心 → 令牌管理 → 创建令牌**，选择 `datahub_dispatch`，设到期时间、生成并提交，将 token 存入密码管理器。定期轮换。下面用同一账号的 token 检查可见项目和环境编号，返回值 `code` 为 0 表示接口成功。若普通账号无权列出环境，由管理员查询该环境编号。查询用的管理员 token 不写入数据中台配置。

```bash
# 在服务器上执行，token 由标准输入传入 curl 请求头。
read -rsp '输入 DS token：' DS_CHECK_TOKEN; echo
for endpoint in projects/list environment/query-environment-list; do
  printf 'token: %s\n' "$DS_CHECK_TOKEN" | curl -fsS --header @- "http://127.0.0.1:12345/dolphinscheduler/$endpoint" |
    python3 -c 'import json,sys; d=json.load(sys.stdin); assert d["code"]==0, d.get("msg"); print([(x.get("name"),str(x.get("code"))) for x in d["data"]])'
done
unset DS_CHECK_TOKEN
```

`datahub-dbswitch-java25` 对应的是 **DS 环境 code**。数据库连接、DS 项目、环境是三个编号体系。不要照搬开发机编号。[Worker 与环境管理](https://github.com/apache/dolphinscheduler/blob/3.4.2/docs/docs/zh/guide/security/security.md#L110-L151)

**画布上添加插件**：DS 3.4.2 的任务 JAR 由服务器启动时加载，「资源中心 → 文件管理」用于上传任务资源。「工作流定义」左侧的数据集成菜单与参数表单随 DS API/UI 发布。通过数据中台向导创建原生 `DBSWITCH` 任务可以直接调度和查看日志；要求在 DS 标准画布直接拖入并编辑 DB Switch 时，还需发布项目的 DS 画布适配。[画布任务分类](https://github.com/apache/dolphinscheduler/blob/3.4.2/dolphinscheduler-api/src/main/resources/task-type-config.yaml)

## 4. 登记真实连接并验收一笔 DB Switch 同步

1. 使用能从 DataHub 和 Worker 访问的两个专用验收库。下面的样例使用 PostgreSQL → PostgreSQL。如果只准备 PostgreSQL 业务源和 Doris 数仓，也可在本节脚本里直接绑定真实的 PostgreSQL 源与产品 `DORIS` 的目标，并按第 5.2 节准备另一张空 Doris 表验收 DB Switch。在源库和目标库分别准备同名表，源库写入下例两行，目标表留空。以下 SQL 分别在相应数据库的管理客户端执行。请选择全新的验收库或未占用的表名。源账号要能读取，目标账号要能读取和插入目标表。

   **源库**

   ```sql
   CREATE TABLE public.dh_sync_acceptance (id bigint PRIMARY KEY, name varchar(80));
   INSERT INTO public.dh_sync_acceptance VALUES (1, '客户甲'), (2, '客户乙');
   ```

   **目标库**

   ```sql
   CREATE TABLE public.dh_sync_acceptance (id bigint PRIMARY KEY, name varchar(80));
   ```

2. 在数据中台的数据库连接管理分别登记源、目标，各自测连并记录 **DataHub 数据库 ID**。首次安装用下面脚本按提示生成两份配置，密码隐藏输入。该脚本写入 Worker 的 `connections.json` 和 `/etc/datahub/services/dataforge/ds.properties`。平台主手册配置会导入此文件。两份文件已有业务配置时，保留原 ID 和分组，在原文件合并新项。

   **Linux**

   ```bash
   python3 /opt/datahub/src/yudao-cloud/docs/deployment/ds/configure-dbswitch.py linux
   systemctl restart datahub@dataforge
   ```

   **Docker**

   ```bash
   python3 /opt/datahub/src/yudao-cloud/docs/deployment/ds/configure-dbswitch.py docker
   datahub-compose restart dataforge
   ```

   Worker 读取只读挂载目录中的新文件，每次提交使用实际源、目标连接账号。Worker 内 `connections.json` 每条记录由 `product`、`jdbcUrl`、`username`、`password` 组成，键为十进制字符串 ID。周期任务要按键更新，目标账号还需相应更新权限。其它 JDBC 产品/付费驱动及数据类型限制见[项目插件部署说明](../../deploy/dolphinscheduler-local/README.md#整库同步的-db-switch-执行环境)。
3. 在数据中台 **整库同步 → 新增** 中选择 **DB Switch**，源和目标选上述连接，选择 `public.dh_sync_acceptance` 并映射到空目标表，Worker 组选 `datahub-dbswitch`，保存、发布并手动运行一次。预期向导运行实例进入成功终态，在 DS **项目管理 → datahub-prod → 工作流实例** 能找到同一实例，每个源表对应一个 `DBSWITCH` 任务节点。点开任务日志，核对所选 Worker、读取 2 行、确认写入 2 行。目标数据库再执行下列查询，两行内容应与源端一致。

   ```sql
   SELECT id, name FROM public.dh_sync_acceptance ORDER BY id;
   ```

手动执行会向已有表追加。任务失败或被停止时，已提交的批次可能仍在目标表，先核对已写行再决定如何恢复。首次验收表带主键，原样再次手动执行会产生主键冲突。生产 Cron 的验收另建带匹配主键的测试表，验证一次周期触发和启停。

## 5. 部署 DataX 并验证 DS 调度

### 5.1 让同一套 DS 执行 DataX 手动追加

下例选择已经部署 DB Switch 的 Worker，再创建独立的 `datahub-datax` 分组和 DataX 环境。示例验收组合是 PostgreSQL → PostgreSQL，连接配置由 DS 数据源中心保存。作业节点类型为 `DATAX`。DS 3.4.2 的插件按 `PYTHON_LAUNCHER DATAX_LAUNCHER 作业参数 作业JSON路径` 运行，它不锁死 Python 版本。项目固定的 DataX 202308 启动器支持 Python 3，本文将 `/usr/bin/python3`、`/opt/datax/bin/datax.py` 写入 DS 环境。Doris 受管启动器同样需要 Linux 和 Python 3.8+。DataX 使用 Java 8，DB Switch Runner 使用 Java 25。原生 DataX 节点会按 DS 参数至少申请 1 GiB JVM 堆，规划 Worker 内存时按并发任务数计算。DataX 下载包约 1.6 GB，请留出解压、日志及任务临时文件空间。以下摘要来自仓库构建脚本。[DataX 官方发行入口](https://github.com/alibaba/DataX/blob/master/README.md#quick-start) · [本项目固定版本及摘要](../../deploy/dolphinscheduler-local/prepare_runtime.py) · [DS 3.4.2 启动命令](https://github.com/apache/dolphinscheduler/blob/3.4.2/dolphinscheduler-task-plugin/dolphinscheduler-task-datax/src/main/java/org/apache/dolphinscheduler/plugin/task/datax/DataxTask.java#L330-L356) · [DataX 202308 启动器](https://github.com/alibaba/DataX/blob/datax_v202308/core/src/main/bin/datax.py)

```bash
# 在宿主机下载。只在新路径安装；已有 /opt/datax 时先核对现有版本和读写插件。
test ! -e /opt/datax
install -d -m 0755 /opt/datahub/engine-downloads
archive=/opt/datahub/engine-downloads/datax-202308.tar.gz
expected=e925d0873e78aea28bf47b96866d127faacdc5a993ef1a92e25189151d5e1aa1
if ! printf '%s  %s\n' "$expected" "$archive" | sha256sum -c --status - 2>/dev/null; then
  curl -fL --retry 3 https://datax-opensource.oss-cn-hangzhou.aliyuncs.com/202308/datax.tar.gz -o "$archive.download"
  printf '%s  %s\n' "$expected" "$archive.download" | sha256sum -c -
  mv "$archive.download" "$archive"
fi
printf '%s  %s\n' "$expected" "$archive" | sha256sum -c -
tar --no-same-owner -xzf "$archive" -C /opt
test -f /opt/datax/bin/datax.py
chown -R root:root /opt/datax
chmod -R a+rX,go-w /opt/datax
for component in reader/streamreader writer/streamwriter reader/postgresqlreader writer/postgresqlwriter reader/mysqlreader writer/doriswriter; do
  test -r "/opt/datax/plugin/$component/plugin.json" || { echo "发行包缺少 $component"; exit 1; }
done
```

离线部署时，在可联网的发布机按相同 URL 下载并校验 SHA-256，将原包上传到服务器 `$archive` 指定的位置再执行本段；校验通过即复用文件。无需获取个人 Docker 镜像。

**Linux** 让执行租户可以写日志，随后用官方自带的流读写样例测试 DataX 能否启动。

```bash
command -v python3 >/dev/null || apt-get install -y python3
/usr/bin/python3 --version
/opt/datahub/ds-software/java8/bin/java -version
install -d -m 0750 -o dhsync -g dhsync /opt/datax/log
runuser -u dhsync -- env JAVA_HOME=/opt/datahub/ds-software/java8 PATH=/opt/datahub/ds-software/java8/bin:/usr/bin:/bin \
  python3 /opt/datax/bin/datax.py /opt/datax/job/job.json
```

**Docker** 将 DataX 以只读方式挂入 Worker，并单独挂载可写日志目录。等待运行中的 Worker 任务结束，再重建 Worker。Compose 会自动合并名为 `compose.override.yaml` 的文件；已有同名文件时把下面两个挂载合并到原来的 `ds-worker.volumes`。

```bash
cd /opt/datahub/ds-compose
install -d -m 0770 -o root -g 24081 "$PWD/datax-log"
test ! -e compose.override.yaml
cat > compose.override.yaml <<'YAML'
services:
  ds-worker:
    volumes:
      - /opt/datax:/opt/datax:ro
      - ./datax-log:/opt/datax/log
YAML
docker compose config --quiet
docker compose up -d ds-worker
docker compose exec -T --user dhsync ds-worker /usr/bin/python3 --version
docker compose exec -T --user dhsync ds-worker /opt/java/openjdk/bin/java -version
docker compose exec -T --user dhsync ds-worker bash -c 'JAVA_HOME=/opt/java/openjdk PATH=/opt/java/openjdk/bin:/usr/bin:/bin python3 /opt/datax/bin/datax.py /opt/datax/job/job.json'
```

以上官方自带样例读取 `100000` 条内存模拟记录，预期日志为「读出记录总数 100000」和「读写失败总数 0」。这两个计数已使用该版本官方包在隔离 Worker 上以非 root 身份实际核对。此步只验证执行租户能启动 DataX。

1. 打开 DS「安全中心 → Worker 分组管理」新建 `datahub-datax`，选择装有 DataX 的在线 Worker。在「环境管理」新建 `datahub-datax-java8`，绑定该组。填写下面的环境变量，示例第一行为 **Linux** 路径，**Docker** 改为 `export JAVA_HOME=/opt/java/openjdk`。

   ```sh
   export JAVA_HOME=/opt/datahub/ds-software/java8
   export PATH=$JAVA_HOME/bin:$PATH
   export DATAX_HOME=/opt/datax
   export DATAX_LAUNCHER=/opt/datax/bin/datax.py
   export PYTHON_LAUNCHER=/usr/bin/python3
   ```

2. 打开 DS「数据源中心 → 创建数据源」，分别创建并测试源、目标 PostgreSQL，授权给专用调度账号，记录 DS 数据源 ID。连接地址要能从 DS 服务和 Worker 访问。准备另一张空目标表或使用另一对验收库，以便区分两个引擎的执行结果。
3. 编辑 `/etc/datahub/services/dataforge/ds.properties`。将已有 `worker-groups` 的值扩充为 `datahub-dbswitch,datahub-datax`，保留全部原有分组。新增下面配置。`101` 和 `102` 换成实际 **DataHub** 源、目标 ID，`21` 和 `22` 换成对应的 **DS 数据源 ID**，`123456` 换成第 3 节查到的 DataX **环境 code**。

   ```properties
   dataforge.integration.engine-environment-codes[DATAX]=123456
   dataforge.integration.database-bindings[101].ds-datasource-id=21
   dataforge.integration.database-bindings[101].ds-type=POSTGRESQL
   dataforge.integration.database-bindings[102].ds-datasource-id=22
   dataforge.integration.database-bindings[102].ds-type=POSTGRESQL
   ```

4. 在 Linux 上运行 `systemctl restart datahub@dataforge`，或在 Docker 服务器运行 `datahub-compose restart dataforge`。在向导新建手动任务，选择 DataX、对应的两端和 `datahub-datax`，发布并运行；检查 DS 中的 `DATAX` 节点日志、终态和目标表结果。若提示插件/数据源类型缺失，检查 DS 插件目录中的 `dolphinscheduler-task-datax`、`dolphinscheduler-datasource-postgresql`、实际 JDBC 驱动及 DataX 两端的 reader/writer。二进制分发缺少官方插件时，在发行包的 `conf/plugins_config` 中按官方分组保留所需 `artifactId`，用 **DS 的 Java 8** 执行 `bash bin/install-plugins.sh 3.4.2`，将产物纳入版本化的各角色发行目录或镜像，再重启相关角色。[官方插件安装脚本](https://github.com/apache/dolphinscheduler/blob/3.4.2/script/install-plugins.sh)

**直接在 DS 验证 DATAX 节点。** 安装后可先用三条模拟记录验证 DS 分组、环境、租户、插件和日志。登录 `datahub_dispatch`，进入 `datahub-prod` 的「工作流定义 → 创建工作流」，从「数据集成」拖入 **DATAX**，任务名称填 `datax_worker_smoke`，Worker 组选 `datahub-datax`，环境选 `datahub-datax-java8`。打开「自定义模板」并粘贴下面 JSON，Xms、Xmx 各设 1 GiB，重试设 0。

```json
{
  "job": {
    "setting": {"speed": {"channel": 1}},
    "content": [{
      "reader": {"name": "streamreader", "parameter": {"column": [{"type": "string", "value": "DATAHUB_DATAX_OK"}], "sliceRecordCount": 3}},
      "writer": {"name": "streamwriter", "parameter": {"print": true}}
    }]
  }
}
```

确认节点后保存工作流、上线，再点「运行」，选择租户 `dhsync` 和相同分组。在「工作流实例」打开本次实例，从 `DATAX` 节点进入日志。应看到 `DATAHUB_DATAX_OK`、读出记录总数 3、读写失败总数 0，节点和工作流状态均为 `SUCCESS`。本手册中的三行 JSON 已在独立的 PostgreSQL 16、ZooKeeper 3.9.3、DS 3.4.2 调度环境运行通过。这个测试全程只处理内存中的模拟记录。生产入仓验收还要在数据中台选真实源和 Doris 目标，运行第 5.2 节的任务后查目标表。

### 5.2 将数据写入本项目 Doris 数仓

先按 [Linux Doris 数仓](doris.md) 或 [Docker Doris 数仓](doris-docker.md) 部署 FE/BE、创建验收库和授权，确认 Worker 能访问 FE MySQL 查询端口（默认 `9030`）、FE HTTP 端口（默认 `8030`）及 Stream Load 重定向到的 BE HTTP 地址（默认 `8040`）。下文的 `warehouse_qa` 是独立验收库示例。Docker 模式的 DNS 地址要能被 **DS Worker** 解析。采用本仓库容器手册时，JDBC 地址用 `jdbc:mysql://doris-fe:9030/warehouse_qa`，`dorisLoadUrls` 用 `["doris-fe:8030"]`，Worker 还需能访问 BE 的容器内网地址。

| 向导选择 | 发布时和运行时的实际条件 |
| --- | --- |
| **DB Switch → Doris** | 使用原生 DS `DBSWITCH` 任务、DB Switch 自己的 Worker 连接文件和 Doris JDBC 入口 `jdbc:mysql://FE地址:9030/库名`，绑定的产品写 `DORIS`。能力目录明确允许 PostgreSQL → Doris 的手动组合；发布与 Runner 仍逐表检查已建目标、物理字段、类型映射及写入器规则。周期任务还要求两端有序键一致、原生 UPSERT 能力和满足要求的 Doris **Unique Key Merge-on-Write** 全行目标。第 4 节仅验证 PostgreSQL → PostgreSQL。要开放数仓组合，需另做一笔到实际 Doris 表的验收 |
| **DataX → Doris** | 平台发布原生 DS **`SHELL`** 节点，固定调用 `/opt/datahub/datax/bin/run`，实际搬数使用 **DataX `doriswriter` 与 Doris Stream Load**。目前仅 PostgreSQL、MySQL、MariaDB → 已有 **DUPLICATE KEY** 表，手动追加，自动重试为 0。库、表、字段采用字母或下划线开头、其后为字母数字下划线的普通标识符（最多 63 字符）。此路径用下文专用绑定文件 |

[引擎与产品准入](../../yudao-module-dataforge/yudao-module-dataforge-server/src/main/java/cn/iocoder/yudao/module/dataforge/service/fullsync/FullSyncProductCatalog.java) · [生成任务和逐表校验](../../yudao-module-dataforge/yudao-module-dataforge-server/src/main/java/cn/iocoder/yudao/module/dataforge/service/fullsync/FullSyncPlanCompiler.java) · [Doris 产品能力](../../yudao-framework/yudao-dbswitch/yudao-dbswitch-product/yudao-dbswitch-product-doris/src/main/resources/META-INF/dbswitch/products/doris.json)

**准备 DataX→Doris 的 Worker。** 先完成 5.1 的 DataX 安装与日志目录。源是 PostgreSQL 时检查 `postgresqlreader`，源是 MySQL/MariaDB 时检查 `mysqlreader`。目标使用发行包中的 `doriswriter`。

```bash
test -f /opt/datax/plugin/writer/doriswriter/plugin.json
backend=/opt/datahub/src/yudao-cloud
```

Linux 原生的受管启动器使用固定路径 `/opt/java/openjdk/bin/java`。将它指向上文安装好的 DS Java 8 并检查版本。已有此路径时保留原实例，核对它是否是与 DataX 兼容的 Java 8。

```bash
install -d -m 0755 /opt/java /opt/datahub/datax/bin
if [[ ! -e /opt/java/openjdk ]]; then ln -s /opt/datahub/ds-software/java8 /opt/java/openjdk; fi
/opt/java/openjdk/bin/java -version
install -m 0755 "$backend/deploy/dolphinscheduler-local/datax-doris-run.py" /opt/datahub/datax/bin/run
install -d -m 0750 -g dhsync /opt/datahub/datax/conf
config=/opt/datahub/datax/conf/connections.json
bind_group=dhsync
```

Docker 版复用官方镜像的 Java 8 和第 5.1 节挂载好的 `/opt/datax`。创建一个**额外**的覆盖文件，同时保留第 5.1 节的覆盖配置。在运行第 5.1 节重建命令之后执行。

```bash
cd /opt/datahub/ds-compose
install -m 0755 "$backend/deploy/dolphinscheduler-local/datax-doris-run.py" ./datax-doris-run.py
install -d -m 0750 -g 24081 ./datax-conf
config=$PWD/datax-conf/connections.json
bind_group=24081
test ! -e compose.doris.yaml
cat > compose.doris.yaml <<'YAML'
services:
  ds-worker:
    volumes:
      - ./datax-doris-run.py:/opt/datahub/datax/bin/run:ro
      - ./datax-conf:/opt/datahub/datax/conf:ro
YAML
# 固定项目后续的 compose 文件组合，避免普通 up 遗漏 Worker 的挂载。
grep -q '^COMPOSE_FILE=' .env || printf '%s\n' 'COMPOSE_FILE=compose.yaml:compose.override.yaml:compose.doris.yaml' >> .env
docker compose config --quiet
```

**填写连接绑定。** 先在数据中台登记 PostgreSQL 源库和产品类型为 Doris 的目标库，确认源账号可以读取且密码非空，目标账号具备元数据查询和目标表 Stream Load 权限。随后记录真实 DataHub ID。下面以 `101` 和 `103` 为例。第一次才创建文件，在 `nano` 中替换主机、ID、库、账号、密码，按 `Ctrl+O`、回车、`Ctrl+X` 保存退出。对 `dorisLoadUrls` 填 `主机:端口`，同一集群可以提供多个 FE。密码中有双引号或反斜杠时按 JSON 字符串规则转义。

```bash
command -v nano >/dev/null || apt-get install -y nano
test ! -e "$config"
install -o root -g "$bind_group" -m 0640 /dev/null "$config"
cat > "$config" <<'JSON'
{
  "101": {"product":"POSTGRESQL","jdbcUrl":"jdbc:postgresql://source.internal:5432/source_db","username":"sync_read","password":"待填源密码"},
  "103": {"product":"DORIS","jdbcUrl":"jdbc:mysql://fe.internal:9030/warehouse_qa","username":"sync_load","password":"待填目标密码"},
  "datax": {"103": {"dorisLoadUrls":["fe.internal:8030"]}}
}
JSON
nano "$config"
python3 -c 'import json,sys; json.load(open(sys.argv[1])); print("JSON 语法通过")' "$config"
```

Linux 用 `runuser -u dhsync -- test -r /opt/datahub/datax/conf/connections.json` 确认租户可读；Docker 等当前 Worker 任务完成后在 `/opt/datahub/ds-compose` 执行 `docker compose up -d ds-worker`，再执行 `docker compose exec -T --user dhsync ds-worker test -r /opt/datahub/datax/conf/connections.json`。

**验收到 Doris 的两行数据。** 在 DS 复用有 DataX 环境的 `datahub-datax` 分组，仅加入已配置受管启动器和连接的 Worker。在 DataForge 的 `ds.properties` 中保留第 5.1 节的 `worker-groups` 和 `engine-environment-codes[DATAX]`，增加下面两项，ID 换为实际值。该 Shell 运行任务使用本节 Worker 绑定的源、目标账号。只向受信任账号授予此 Worker 分组的任务编辑/提交权限。

```properties
dataforge.integration.datax-doris-worker-groups=datahub-datax
dataforge.integration.datax-doris-database-ids=101,103
```

在 Doris 验收库中建立下表示例。`replication_num=1` 对应单 BE 演示库；多 BE 生产库使用单位的副本策略。第 4 节 PostgreSQL 源表 `name` 为 `varchar(80)`，这里留出 320 字节容纳 UTF-8 文本。

```sql
CREATE TABLE warehouse_qa.dh_datax_doris_acceptance (
  id BIGINT NOT NULL,
  name VARCHAR(320) NULL
) DUPLICATE KEY(id)
DISTRIBUTED BY HASH(id) BUCKETS 1
PROPERTIES ("replication_num"="1");
```

重启 DataForge，在「整库同步 → 新增」选 **DataX、手动、零重试**，映射 `public.dh_sync_acceptance` 到 `warehouse_qa.dh_datax_doris_acceptance`，发布并手动运行一次。从 DS 实例打开 `SHELL` 节点日志，核对 DataX 汇总读取 2 行、失败 0 行，再执行以下 SQL，确认数据实际进入了 Doris。使用 DB Switch 验收同一方向时，另建空目标表，选择 **DB Switch**、`datahub-dbswitch`，在 DB Switch 的 `connections.json` 和 `db-switch-database-ids` 加入真实 Doris 连接 ID。该实例应显示原生 `DBSWITCH` 和确认写入行数，分别记录两种引擎的结果。

```sql
SELECT id, name FROM warehouse_qa.dh_datax_doris_acceptance ORDER BY id;
```

### 5.3 按使用场景补充的运行环境

| 场景 | 还要安装及登记的内容 |
| --- | --- |
| DataX 周期任务或 PostgreSQL 幂等写入 | 安装本项目单独的 DS `DATAX_UPSERT` 插件和 DataX `datahubpostgresqlwriter`，源目标配置匹配主键，登记 `datax-upsert-worker-groups`；前后置 SQL 还需 V2 契约。按组件说明构建、分发并验证目标写入与重跑。[PostgreSQL 写入插件与部署](../../yudao-framework/yudao-spring-boot-starter-biz-dolphinscheduler/runtime/postgresql-upsert/README.md) |
| SeaTunnel 整库同步（唯一引擎） | DS 原生 `SEATUNNEL` 节点，Worker 装 SeaTunnel Zeta 3.0.0、JDK 17、Python 3.10+、`connector-jdbc` 和匹配驱动；写入 Doris 时再装 `connector-doris`。项目启动器放到 `/opt/datahub/seatunnel/bin/seatunnel.sh`，并配置只读连接绑定。实时同步（CDC）另需常驻的 Zeta 服务、CDC 连接器和 Worker 上的 `cluster.json`。[整库同步 Worker 安装与绑定](../../deploy/dolphinscheduler-local/FULL_SYNC_SEATUNNEL.md) |
| SeaTunnel 数据同步原文作业 | 在 DS 单独创建环境，将 `SEATUNNEL_HOME` 指向官方发行包，配置原生客户端访问 Zeta 集群。DataForge 的 `dataforge.access.seatunnel` 指定该环境及其 DS 项目、执行租户和 Worker 分组。[原文作业的 Worker 配置与验收](../../deploy/dolphinscheduler-local/FULL_SYNC_SEATUNNEL.md#数据同步原文作业) |
| Spark/Flink SQL 与其它连接器 | 仓库已有 Spark 3.5.6、Flink 1.20.3、Java 17 的本地验收记录。生产按所用集群部署模式安装匹配客户端/运行环境，登记集群端点、Catalog、受管数据源、驱动、作业及观察权限。需要 Kafka、HDFS、Hive、Redis、MongoDB 等的具体任务，再装相应连接器；DS 节点图标本身不安装引擎或外部服务。[原生运行环境说明](../../deploy/dolphinscheduler-local/NATIVE_RUNTIME.md) · [连接器绑定](../../deploy/dolphinscheduler-local/CONNECTOR_BINDINGS.md) |
| Sqoop | DS 原版工具箱里有 SQOOP。现有整库向导提供的引擎由 DataForge 已实现的发布路径和 Worker 配置决定。当前 DB Switch / DataX 路径均无需安装 Sqoop |

## 6. 升级、备份与排查

变更插件前先停止向对应 Worker 组提交新作业，等正在执行的实例结束。备份 **DS 元库、Worker 连接绑定、DS 密码与 DataForge 配置、资源目录和任务日志**。草稿任务、实例和 DS 环境 code 在 DS 元库中；只有 JAR 和镜像无法恢复这些数据。元库示例备份如下，两段二选一。

```bash
# Linux
install -d -m 0700 /var/backups/datahub
(umask 077; runuser -u postgres -- pg_dump -Fc -d dolphinscheduler > "/var/backups/datahub/ds-$(date +%Y%m%d-%H%M%S).dump")
```

```bash
# Docker
cd /opt/datahub/ds-compose
install -d -m 0700 /var/backups/datahub
(umask 077; docker compose exec -T ds-meta pg_dump -U postgres -Fc -d dolphinscheduler > "/var/backups/datahub/ds-$(date +%Y%m%d-%H%M%S).dump")
```

换插件版本时，先在同版本预发布 DS 构建验证。在 Linux 上备份旧文件，把同版本 SPI JAR 更新到所有 API、Master 与对应 Worker 的 `plugins/task-plugins/`，在 Worker 更新 `lib/runner.jar` 和 `bin/run`，按角色滚动重启。Docker 用新标签构建镜像，修改清单镜像标签，`docker compose config --quiet` 后逐角色 `docker compose up -d 服务名`，保留原卷和旧镜像。普通插件更新不需要重建元数据库。DS 本身升级需按目标版本执行其元库迁移；先演练从备份恢复到空库，再按上一版本制品或完整备份回退。

| 现象 | 检查位置与处理 |
| --- | --- |
| 网页打不开 / API 长时间非 UP | Linux 查 `journalctl -u datahub-ds@api-server -n 120 --no-pager`；Docker 查 `docker compose logs --tail 120 ds-api ds-meta`。检查初始化工具是否成功、元库用户/密码和 `5432` 连通性、`/dolphinscheduler` 上下文及 SSH 转发端口 |
| 发布成功，但工作流一直等 Worker | 在监控中心查 Master、Worker、CPU、内存和磁盘。核对分组中的在线地址。Docker 重建 Worker 后地址可能变化。Worker、Master 必须互相到达注册地址的 RPC 端口 |
| 向导没有 DB Switch 可用分组 | 核对 `ds-project-code > 0`、非 root `tenant-code`、`worker-groups` 与 `db-switch-plugin-worker-groups` 都包含专用分组、`db-switch-database-ids` 包含两个不同且真实绑定的 ID，并确认重启的是当前 DataForge 实例 |
| `DBSWITCH` 不识别 / 节点参数无效 | 核对 DS **3.4.2**、各角色的插件位置、DS 启动日志中的任务插件异常；用配套版本重新构建和重启，避免同一目录同时存在多个版本的 DB Switch SPI |
| 找不到 Java / Runner / 权限不足 | 在实际执行 Worker 上用 `dhsync` 查看 `bin/run`、`lib/runner.jar`、环境内的 `DBSWITCH_JAVA_HOME`、连接文件读权限。Linux 用 `runuser -u dhsync -- 命令`，Docker 用 `docker compose exec -T --user dhsync ds-worker 命令`。保持数据库密码在 Worker 绑定文件中 |
| 数据库连接超时或目标表不匹配 | 在同一 Worker 网络检查数据库主机名、端口、数据库白名单。比对 DataHub ID 和绑定中的 JDBC 库、schema、表名，验证账号的读取/写入权限、列类型与主键；先用空目标小表验收 |
| 看到 `SUCCESS` 但数据量可疑 | 进入该实例的逐表节点日志，区分读取数、已确认写入数、错误数；用目标库结果核对。遇到失败、停止或重试，按写入语义检查已提交批次 |
