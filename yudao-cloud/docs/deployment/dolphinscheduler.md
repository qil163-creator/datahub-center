# DolphinScheduler 与 Worker 运行环境部署手册

先完成 [Linux 原生版](linux.md) 或 [Docker 版](docker.md) 的主机准备、平台 PostgreSQL、平台配置和 Maven 构建，再选下面对应的一节。两套方案选一套，同一台主机只部署一个监听 `12345` 的 DS。命令在 **Linux 服务器的 root Bash** 执行，源码位置与主手册一致。

本手册交付 DS 及其 Worker 上各类任务的运行环境。整库同步由 DS 调度 SeaTunnel Zeta 执行，Worker 的安装、连接绑定和验收按 [整库同步 Worker 安装与绑定](../../deploy/dolphinscheduler-local/FULL_SYNC_SEATUNNEL.md) 完成，第 4 节给出平台侧的登记步骤。「数据集成」的 DataX 任务需要在被选中的每台 DS Worker 安装 DataX、Python、Java 及对应 reader/writer。若只有 DS 画布上的 DATAX 图标，DS 已知道怎样提交这种任务，Worker 仍需要上述程序。DataX 在 Worker 上按任务启动进程，运行结束后退出，日常由 DS 接收提交、分派、控制状态和采集日志。使用 DataX 任务时，Linux 和 Docker 都按第 5.1 节安装并验收。

生产数仓为 Doris，先根据 [Doris 原生部署](doris.md) 或 [Doris 容器部署](doris-docker.md) 准备数仓。写入 Doris 的整库同步同样按上述 SeaTunnel 说明绑定和验收。

本文部署 DS **3.4.2** 的 API、Master、Worker、Alert 四个独立角色。DS 的工作流、权限、分组、环境和历史实例持久化到专用 PostgreSQL 数据库 `dolphinscheduler`，角色注册到 ZooKeeper。这是一台机器、一套元库、一个 Worker 的起步拓扑；主机停机期间不能调度。需要持续可用的生产集群时，将 API/Master/Worker 按角色分布到多台机器，使用多节点 ZooKeeper、受备份的高可用元库以及所有 Worker 可访问的资源存储。[官方集群安装](https://github.com/apache/dolphinscheduler/blob/3.4.2/docs/docs/en/guide/installation/cluster.md) · [官方 3.4.2 部署清单](https://github.com/apache/dolphinscheduler/blob/3.4.2/deploy/docker/docker-compose.yml)

| 组件 | 安装位置与用途 |
| --- | --- |
| DS 3.4.2 与 Java 8 | API 提供网页和 REST，Master 编排任务，Worker 运行任务，Alert 转发告警。示例每个角色 JVM 上限 1 GiB，另给任务进程、ZooKeeper、元库及操作系统预留内存 |
| PostgreSQL、ZooKeeper | 各自持久化。Docker 示例如下将两者端口留在容器私网。Linux 中 ZooKeeper 绑定本机 `2181`。仅运维人员访问 DS API/UI。Master、Worker 与监控端口限制在集群内 |
| DataX 202308、Python 3、Java 8、reader/writer | 「数据集成」的 DataX 任务使用。在每台 DataX Worker 安装，按第 5.1 节验证 DS 原生节点 |
| SeaTunnel、Flink、Spark | 整库同步使用 SeaTunnel Zeta。其余使用这些引擎的任务，按第 5.2 节部署所选运行环境 |

## 1. Linux 原生安装

适用于 [Linux 原生版](linux.md) 的 Ubuntu 24.04、同机 PostgreSQL 16 和系统账号 `datahub`。DS 服务和 Worker 使用独立账号。`dhsync` 是 Linux Worker 运行任务的非 root 身份，后面在 DS 租户管理中填写同名编码。

### 1.1 确认环境

```bash
set -euo pipefail
backend=/opt/datahub/src/yudao-cloud
guide="$backend/docs/deployment/ds"
runuser -u postgres -- psql -XAt -d postgres -c 'SHOW port'
ss -ltn | grep -E ':12345|:2181|:1234|:1235|:5678|:5679|:50052|:50053' || true
```

`SHOW port` 应返回 `5432`。如已安装 DS 或 ZooKeeper，请复用现有服务并跳过第 1.2 节。以下脚本用于全新实例，检查已有路径、账号、库名和端口后才安装。

### 1.2 安装服务与初始化元数据库

```bash
bash "$guide/native-install.sh"
```

脚本会从 Apache 下载带 SHA-512 校验的 DS 3.4.2、ZooKeeper 3.9.3，并从 Adoptium 下载并按 SHA-256 校验 Java 8；生成独立的 PostgreSQL `dsmeta` 账号和元数据库；运行 DS 官方 `tools/bin/upgrade-schema.sh`；创建 systemd 单元并开机启动。安装不涉及平台业务库的基线或迁移。[DS 发行包](https://archive.apache.org/dist/dolphinscheduler/3.4.2/)

| Linux 路径 | 内容 |
| --- | --- |
| `/opt/dolphinscheduler` | 发行包、各角色配置、插件 |
| `/opt/datahub/ds-software` | DS 用 Java 8 和 ZooKeeper |
| `/etc/datahub-ds` | 角色环境和仅元库使用的私密连接配置 |
| `/var/lib/datahub-zookeeper`、`/var/lib/datahub-ds-work` | 注册数据、持久化的 DS 本地工作及资源目录 |

```bash
systemctl --no-pager --full status datahub-zookeeper datahub-ds@{api-server,master-server,worker-server,alert-server}
for i in {1..90}; do curl -fsS http://127.0.0.1:12345/dolphinscheduler/actuator/health && break; sleep 2; done
curl -fsS http://127.0.0.1:12345/dolphinscheduler/actuator/health
runuser -u postgres -- psql -XAt -d dolphinscheduler -c "SELECT to_regclass('public.t_ds_user')"
```

检查 API 返回 `UP` 且元库返回 `t_ds_user`。先完成第 3 节网页配置再运行任务。

## 2. Docker Compose 安装

使用 [Docker 版](docker.md) 准备的 Linux Docker Engine、Compose v2 和外部网络 `datahub`。这里创建独立 Compose 项目 `datahub-ds`，PG 和 ZooKeeper 有独立数据卷。DataForge 通过 `ds-api:12345` 访问 DS，DS Worker 通过 `datahub` 网络或数据库内网访问源和目标。Worker 连接串中的 `127.0.0.1` 指 Worker 容器自身。

### 2.1 准备构建目录与私密配置

```bash
set -euo pipefail
backend=/opt/datahub/src/yudao-cloud
guide="$backend/docs/deployment/ds"
ds_stack=/opt/datahub/ds-compose
docker network inspect datahub >/dev/null
# 首次安装。在已有目录执行升级请见第 6 节。
test ! -e "$ds_stack"
install -d -m 0700 "$ds_stack" "$ds_stack/build"
install -m 0644 "$guide/compose.yaml" "$ds_stack/compose.yaml"
install -m 0755 "$guide/init-meta.sh" "$ds_stack/init-meta.sh"
install -m 0644 "$guide/Dockerfile" "$ds_stack/build/Dockerfile"
cd "$ds_stack"
(umask 077; printf 'DS_PG_ADMIN_PASSWORD=%s\nDS_META_PASSWORD=%s\n' "$(openssl rand -hex 32)" "$(openssl rand -hex 32)" > .env)
docker build -t datahub/ds:3.4.2 ./build
docker compose config --quiet
```

镜像复用官方 3.4.2 Worker 镜像内完整的发行包，补充 `pstree`、Python 3 和执行租户 `dhsync`（GID `24081`），构建时检查全部四种角色的入口。所有角色使用同一版本的程序，各自启动所属进程。`.env` 保存元库密码，请随元库备份单独保管。已经存在的卷需要当初初始化时使用的口令。模板固定了含 Linux amd64、arm64 的官方 Worker 镜像清单 digest。镜像继承 Temurin 证书入口，Compose 的 `command` 分别选择各角色的前台启动脚本。[官方 Worker 镜像构建文件](https://github.com/apache/dolphinscheduler/blob/3.4.2/dolphinscheduler-dist/src/main/docker/worker-server.dockerfile) · [API 启动脚本](https://github.com/apache/dolphinscheduler/blob/3.4.2/dolphinscheduler-api/src/main/bin/start.sh) · [Worker 启动脚本](https://github.com/apache/dolphinscheduler/blob/3.4.2/dolphinscheduler-worker/src/main/bin/start.sh)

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
4. 管理员打开 **安全中心 → Worker 分组管理 → 创建 Worker 分组**，按任务类型建专用分组，只选已装好对应运行环境的在线 Worker 地址，点确定。整库同步的分组按 [整库同步 Worker 安装与绑定](../../deploy/dolphinscheduler-local/FULL_SYNC_SEATUNNEL.md) 准备，DataX 的分组见第 5.1 节。Worker 重建后在此核对地址。
5. 打开 **安全中心 → 环境管理 → 创建环境**，为每个分组建一个环境并绑定该分组，环境变量按对应运行环境的说明填写，保存。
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

环境列表返回的 `code` 是 **DS 环境 code**。数据库连接、DS 项目、环境是三个编号体系。不要照搬开发机编号。[Worker 与环境管理](https://github.com/apache/dolphinscheduler/blob/3.4.2/docs/docs/zh/guide/security/security.md#L110-L151)

## 4. 把 DS 登记到 DataForge 并验收整库同步

1. 写入 DataForge 的 DS 连接配置。平台主手册生成的 `application-prod.properties` 会导入 `/etc/datahub/services/dataforge/ds.properties`。首次安装按下面创建并在 `nano` 中填入第 3 节的令牌、项目 code 和分组，按 `Ctrl+O`、回车、`Ctrl+X` 保存退出。已有文件时在原文件合并，保留原有项。下例是 Linux 的写法；Docker 把 `-g datahub` 换成 `-g 10001`，`server-url` 换成 `http://ds-api:12345/dolphinscheduler`。用户名和密码两项留空，平台只用令牌访问 DS。

   ```bash
   command -v nano >/dev/null || apt-get install -y nano
   config=/etc/datahub/services/dataforge/ds.properties
   test ! -e "$config"
   install -o root -g datahub -m 0640 /dev/null "$config"
   cat > "$config" <<'EOF'
   dolphinscheduler.server-url=http://127.0.0.1:12345/dolphinscheduler
   dolphinscheduler.token=待填令牌
   dolphinscheduler.username=
   dolphinscheduler.password=
   dataforge.integration.ds-project-code=待填项目code
   dataforge.integration.tenant-code=dhsync
   dataforge.integration.worker-groups=待填分组
   EOF
   nano "$config"
   ```

   `worker-groups` 列出平台允许使用的全部 Worker 分组，多个用英文逗号分隔。整库同步的 SeaTunnel 分组和第 5.1 节的 DataX 分组都要写在这里；只登记到引擎专用配置项而没有列在这里的分组不会出现在向导中。

2. 按 [整库同步 Worker 安装与绑定](../../deploy/dolphinscheduler-local/FULL_SYNC_SEATUNNEL.md) 在 Worker 安装 SeaTunnel 和启动器、写连接绑定，并把该说明要求的分组、连接 ID 和环境 code 登记到同一个 `ds.properties`。Docker 版把该说明列出的 Worker 路径挂载到 `ds-worker`：写入 `/opt/datahub/ds-compose/compose.override.yaml` 的 `ds-worker.volumes`（已有该文件时合并，保留原有挂载），等运行中的任务结束后执行 `docker compose up -d ds-worker`。
3. 重启 DataForge。Linux 执行 `systemctl restart datahub@dataforge`，Docker 执行 `datahub-compose restart dataforge`。
4. 在数据中台 **数据开发 → 整库同步** 新建任务，用小表按该说明的「运行与核对」完成一次手动执行。在 DS **项目管理 → datahub-prod → 工作流实例** 找到同一实例，核对 `SEATUNNEL` 节点的状态、日志和目标表数据。

## 5. 为「数据集成」部署 DataX 并验证 DS 调度

### 5.1 让同一套 DS 执行 DataX 任务

下例在已有的 DS Worker 上安装 DataX，再创建独立的 `datahub-datax` 分组和 DataX 环境。示例验收组合是 PostgreSQL → PostgreSQL，连接配置由 DS 数据源中心保存。作业节点类型为 `DATAX`。DS 3.4.2 的插件按 `PYTHON_LAUNCHER DATAX_LAUNCHER 作业参数 作业JSON路径` 运行，它不锁死 Python 版本。项目固定的 DataX 202308 启动器支持 Python 3，本文将 `/usr/bin/python3`、`/opt/datax/bin/datax.py` 写入 DS 环境。DataX 使用 Java 8。原生 DataX 节点会按 DS 参数至少申请 1 GiB JVM 堆，规划 Worker 内存时按并发任务数计算。DataX 下载包约 1.6 GB，请留出解压、日志及任务临时文件空间。以下摘要来自仓库构建脚本。[DataX 官方发行入口](https://github.com/alibaba/DataX/blob/master/README.md#quick-start) · [本项目固定版本及摘要](../../deploy/dolphinscheduler-local/prepare_runtime.py) · [DS 3.4.2 启动命令](https://github.com/apache/dolphinscheduler/blob/3.4.2/dolphinscheduler-task-plugin/dolphinscheduler-task-datax/src/main/java/org/apache/dolphinscheduler/plugin/task/datax/DataxTask.java#L330-L356) · [DataX 202308 启动器](https://github.com/alibaba/DataX/blob/datax_v202308/core/src/main/bin/datax.py)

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

2. 打开 DS「数据源中心 → 创建数据源」，分别创建并测试源、目标 PostgreSQL，授权给专用调度账号，记录 DS 数据源 ID。连接地址要能从 DS 服务和 Worker 访问。
3. 编辑 `/etc/datahub/services/dataforge/ds.properties`。在已有 `worker-groups` 的值后追加 `datahub-datax`，保留全部原有分组。新增下面配置。`101` 和 `102` 换成实际 **DataHub** 源、目标 ID，`21` 和 `22` 换成对应的 **DS 数据源 ID**，`123456` 换成第 3 节查到的 DataX **环境 code**。

   ```properties
   dataforge.integration.engine-environment-codes[DATAX]=123456
   dataforge.integration.database-bindings[101].ds-datasource-id=21
   dataforge.integration.database-bindings[101].ds-type=POSTGRESQL
   dataforge.integration.database-bindings[102].ds-datasource-id=22
   dataforge.integration.database-bindings[102].ds-type=POSTGRESQL
   ```

4. 在 Linux 上运行 `systemctl restart datahub@dataforge`，或在 Docker 服务器运行 `datahub-compose restart dataforge`。在「数据集成」新建离线任务，执行引擎选 DataX，表输入和表输出选对应的两端，Worker 分组选 `datahub-datax`，发布并运行；检查 DS 中的 `DATAX` 节点日志、终态和目标表结果。平台侧的配置项和接口级验收见 [平台集成接口验收](../../deploy/dolphinscheduler-local/PLATFORM_API_VALIDATION.md)。若提示插件/数据源类型缺失，检查 DS 插件目录中的 `dolphinscheduler-task-datax`、`dolphinscheduler-datasource-postgresql`、实际 JDBC 驱动及 DataX 两端的 reader/writer。二进制分发缺少官方插件时，在发行包的 `conf/plugins_config` 中按官方分组保留所需 `artifactId`，用 **DS 的 Java 8** 执行 `bash bin/install-plugins.sh 3.4.2`，将产物纳入版本化的各角色发行目录或镜像，再重启相关角色。[官方插件安装脚本](https://github.com/apache/dolphinscheduler/blob/3.4.2/script/install-plugins.sh)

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

确认节点后保存工作流、上线，再点「运行」，选择租户 `dhsync` 和相同分组。在「工作流实例」打开本次实例，从 `DATAX` 节点进入日志。应看到 `DATAHUB_DATAX_OK`、读出记录总数 3、读写失败总数 0，节点和工作流状态均为 `SUCCESS`。本手册中的三行 JSON 已在独立的 PostgreSQL 16、ZooKeeper 3.9.3、DS 3.4.2 调度环境运行通过。这个测试全程只处理内存中的模拟记录，真实库表的读写以上面第 4 步的任务为准。

### 5.2 按使用场景补充的运行环境

| 场景 | 还要安装及登记的内容 |
| --- | --- |
| DataX 周期任务或 PostgreSQL 幂等写入 | 安装本项目单独的 DS `DATAX_UPSERT` 插件和 DataX `datahubpostgresqlwriter`，源目标配置匹配主键，登记 `datax-upsert-worker-groups`；前后置 SQL 还需 V2 契约。按组件说明构建、分发并验证目标写入与重跑。[PostgreSQL 写入插件与部署](../../yudao-framework/yudao-spring-boot-starter-biz-dolphinscheduler/runtime/postgresql-upsert/README.md) |
| SeaTunnel 整库同步（唯一引擎） | DS 原生 `SEATUNNEL` 节点，Worker 装 SeaTunnel Zeta 3.0.0、JDK 17、Python 3.10+、`connector-jdbc` 和匹配驱动；写入 Doris 时再装 `connector-doris`。项目启动器放到 `/opt/datahub/seatunnel/bin/seatunnel.sh`，并配置只读连接绑定。实时同步（CDC）另需常驻的 Zeta 服务、CDC 连接器和 Worker 上的 `cluster.json`。[整库同步 Worker 安装与绑定](../../deploy/dolphinscheduler-local/FULL_SYNC_SEATUNNEL.md) |
| SeaTunnel 数据同步原文作业 | 在 DS 单独创建环境，将 `SEATUNNEL_HOME` 指向官方发行包，配置原生客户端访问 Zeta 集群。DataForge 的 `dataforge.access.seatunnel` 指定该环境及其 DS 项目、执行租户和 Worker 分组。[原文作业的 Worker 配置与验收](../../deploy/dolphinscheduler-local/FULL_SYNC_SEATUNNEL.md#数据同步原文作业) |
| Spark/Flink SQL 与其它连接器 | 仓库已有 Spark 3.5.6、Flink 1.20.3、Java 17 的本地验收记录。生产按所用集群部署模式安装匹配客户端/运行环境，登记集群端点、Catalog、受管数据源、驱动、作业及观察权限。需要 Kafka、HDFS、Hive、Redis、MongoDB 等的具体任务，再装相应连接器；DS 节点图标本身不安装引擎或外部服务。[原生运行环境说明](../../deploy/dolphinscheduler-local/NATIVE_RUNTIME.md) · [连接器绑定](../../deploy/dolphinscheduler-local/CONNECTOR_BINDINGS.md) |
| Sqoop | DS 原版工具箱里有 SQOOP。数据中台的整库同步和数据集成都不发布 Sqoop 任务，无需安装 |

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

更换项目任务插件（如 `DATAX_UPSERT`）的版本时，先在同版本预发布 DS 构建验证。在 Linux 上备份旧文件，把同版本 SPI JAR 更新到所有 API、Master 与对应 Worker 的 `plugins/task-plugins/`，按角色滚动重启。整库同步的启动器随平台版本一起替换，见 SeaTunnel 说明的「升级已有部署」。Docker 用新标签构建镜像，修改清单镜像标签，`docker compose config --quiet` 后逐角色 `docker compose up -d 服务名`，保留原卷和旧镜像。普通插件更新不需要重建元数据库。DS 本身升级需按目标版本执行其元库迁移；先演练从备份恢复到空库，再按上一版本制品或完整备份回退。

| 现象 | 检查位置与处理 |
| --- | --- |
| 网页打不开 / API 长时间非 UP | Linux 查 `journalctl -u datahub-ds@api-server -n 120 --no-pager`；Docker 查 `docker compose logs --tail 120 ds-api ds-meta`。检查初始化工具是否成功、元库用户/密码和 `5432` 连通性、`/dolphinscheduler` 上下文及 SSH 转发端口 |
| 发布成功，但工作流一直等 Worker | 在监控中心查 Master、Worker、CPU、内存和磁盘。核对分组中的在线地址。Docker 重建 Worker 后地址可能变化。Worker、Master 必须互相到达注册地址的 RPC 端口 |
| 整库同步向导没有可选的 Worker 分组 | 核对 `ds-project-code > 0`、非 root `tenant-code`、`worker-groups` 与 `sea-tunnel-worker-groups` 都包含该分组、`sea-tunnel-database-ids` 至少包含两个已绑定的连接 ID、`engine-environment-codes.SEATUNNEL` 大于 0，并确认重启的是当前 DataForge 实例 |
| 任务找不到执行程序或权限不足 | 在实际执行 Worker 上用 `dhsync` 检查该任务类型的启动入口、DS 环境里的变量和连接绑定文件的读权限。Linux 用 `runuser -u dhsync -- 命令`，Docker 用 `docker compose exec -T --user dhsync ds-worker 命令`。数据库密码只放在 Worker 的绑定文件中 |
| 数据库连接超时或目标表不匹配 | 在同一 Worker 网络检查数据库主机名、端口、数据库白名单。比对 DataHub ID 和绑定中的 JDBC 库、schema、表名，验证账号的读取/写入权限、列类型与主键；先用空目标小表验收 |
| 看到 `SUCCESS` 但数据量可疑 | 进入该实例的逐表节点日志，区分读取数、已确认写入数、错误数；用目标库结果核对。遇到失败、停止或重试，按写入语义检查已提交批次 |
