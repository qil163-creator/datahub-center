# 两种部署方式共用的平台配置与业务验收

在所选主手册创建完中间件和 `/etc/datahub/platform.env` 后执行本篇。步骤 1–3 在新服务器首次开放网页之前完成。后续按实际业务启用 XXL-Job 和外部连接。本文中的命令使用 Ubuntu 24.04 的 root Bash。

## 1. 认识三个数据库与两套任务调度

| 位置 | 本项目存放的内容 | 应用如何访问 |
| --- | --- | --- |
| 平台 PostgreSQL，数据库 `datahub`，schema `datahub-center` | 用户、菜单、权限、数据连接、同步任务配置和业务记录，含 BPM 的 Flowable 表 | 各 Java 业务服务的 JDBC 数据源 |
| 独立的 DS 元数据库 | DS 项目、工作流定义、工作流实例和各任务实例的运行状态 | DS 自己维护。DataForge 通过 DS API 获取实例和日志 |
| **Apache Doris 数仓** | 从源系统同步过来的业务数据，示例按 `ods`、`dwd`、`dws`、`dim` 分库 | 在数据中台登记为 Doris 中台库。数据写入由所选引擎及 Worker 完成 |
| XXL-Job Admin 的 MySQL（启用后台作业时） | 执行器注册、JobHandler 调度配置和作业调度日志 | XXL-Job Admin 访问自己的 MySQL，向各 Java 执行器回调 |

Redis 为缓存、登录及部分通知提供存储。Nacos 负责平台应用的注册发现，DS 的注册中心另在 DS 章节配置。BPM 的 Flowable 已随 bpm-server 打包。Doris、DS、XXL-Job 各自使用自己的管理员、持久化和备份。[Doris 原生部署](doris.md) · [Doris 容器部署](doris-docker.md) · [DS 和任务插件](dolphinscheduler.md)

### 安装完成后分别核对什么

| 组件 | 验收方法 | 通过标志 |
| --- | --- | --- |
| Nacos | 用生产服务账号认证，管理控制台核对服务列表，再从网关调用登录验证码接口 | 服务实例健康、地址可达、网关可以路由到 System |
| PostgreSQL | 以平台账号核对基线、schema 和扩展；另用 DS 账号连接 DS 元库 | 平台账号能查询业务表，DS 账号能查询自己的实例表 |
| Redis | 使用密码执行 `redis-cli ping`，再实际登录平台 | 返回 `PONG`，登录与鉴权通过 |
| Kafka | 用受权生产者发唯一标记，用独立消费组从主题读回；重启后复查 | 消息体完全一致，未授权用户不能读业务主题 |
| Doris | 从执行网络查询 FE 和 BE、检查版本，导入已知两行并回查 | 节点在线，Stream Load 回执中的成功行数和 SQL 实查一致 |
| DS 与 Worker | 登录 DS，检查 Master、Worker 和专用分组；执行一次真实工作流 | 实例分配到预期 Worker，工作流、节点均有终态且能读日志 |
| 整库同步（SeaTunnel） | 按 [SeaTunnel 整库同步部署说明](../../deploy/dolphinscheduler-local/FULL_SYNC_SEATUNNEL.md) 准备 Worker，在数据中台用已绑定的两端连接运行小表 | DS 节点类型为 `SEATUNNEL`，目标表行数与源表一致 |
| DataX（数据集成） | 在对应 Worker 安装 DataX 发行包、Python、Java、reader 和 writer，先验证本地执行环境，再从数据中台的数据集成任务运行 | DS 实例中看到 `DATAX` 节点，写入行数和目标表实查一致 |

### 整库同步的状态、日志和消息队列

1. 管理员在数据中台发布并运行任务。DataForge 调用 DS 的 HTTP API 启动工作流，保存 DS 返回的实例编号。该回执表示 DS 接受了启动请求。
2. DS Master 调度 Worker 执行节点。Worker 上的 `SEATUNNEL` 节点通过项目启动器运行 SeaTunnel 并采集日志。Worker 通过 DS 内部 RPC 向 Master 报告运行、成功或失败等生命周期事件；Master 处理事件并更新 DS 元数据库中的实例状态。ZooKeeper 负责节点注册与协调。Worker 日志须持久化并保留到规定期限。
3. 用户打开「整库同步 → 任务详情 → 同步实例」。前端请求 DataForge，后端用已授权的项目和工作流编号调用 DS 的实例分页 API，校验关联并转换状态。当前页含 `WAITING`、`RUNNING` 或 `STOP_REQUESTED` 且请求正常时，活动页面每 **3 秒**刷新一次。关闭页面后作业继续由 DS 调度。
4. 打开日志时，DataForge 校验实例归属，先取该工作流实例的节点清单，再按节点实例 ID 分页请求 DS 日志，脱敏并限制展示长度。列表查询失败时先查 DataForge→DS API 地址、凭据、项目权限；状态正常但日志为空时查节点是否已经启动、Worker 是否在线、日志卷、保留期和 DS API→Worker 连通性。
5. 本次部署包含 **Kafka**，以指定账号创建验收主题、写入和读回同一条消息来验收业务消息链路。整库同步状态通过上述 DS RPC 和 HTTP API 获取。RabbitMQ 只在接入相应的业务消息源或队列时配置。可独立测试 Kafka 收发、Redis 通知、DS 状态与日志。[Kafka 原生部署与验收](kafka.md) · [Kafka Docker 部署与验收](kafka-docker.md)

对应实现可查 [DataForge 实例与日志](../../yudao-module-dataforge/yudao-module-dataforge-server/src/main/java/cn/iocoder/yudao/module/dataforge/service/operations/FullSyncInstanceService.java) 与[DS 提交与回执](../../yudao-module-dataforge/yudao-module-dataforge-server/src/main/java/cn/iocoder/yudao/module/dataforge/service/fullsync/FullSyncDsRuntime.java)。前端见相邻前端仓库的 `apps/web-antdv-next/src/views/dataforge/fullsync/modules/instance-history.vue`。

## 2. 生成生产 profile、服务证书和信任库

两份主手册都生成以下必要输入。保留它们的原值用于重启和恢复。

| 变量 | 用法 |
| --- | --- |
| `DB_HOST / DB_PORT / DB_NAME / DB_USER / DB_PASSWORD` | 平台 PostgreSQL。JDBC 指定 `currentSchema=datahub-center` |
| `REDIS_HOST / REDIS_PORT / REDIS_PASSWORD` | 平台 Redis，专用实例、启用认证 |
| `NACOS_ADDR / NACOS_USER / NACOS_PASSWORD` | Nacos 服务地址与具有注册和读取权限的服务账号。示例使用默认 public 命名空间、DEFAULT_GROUP |
| `MP_KEY` | 数据源等持久化密文的加密主密钥。新库生成、做好加密备份；恢复已有业务库时必须配套恢复原密钥 |
| `ADMIN_ORIGIN` | 用户实际打开的 HTTPS 网站根地址，包含协议与域名 |

只运行本机对应的一条命令。脚本使用 Python 标准库、OpenSSL 和 JDK 的 keytool。脚本将七个服务的叶证书、私钥、对端证书指纹、Feign 地址以及独立的 JVM 信任库自动写到匹配的目录。Linux 主机上的 `/etc/datahub` 需要允许 systemd 用户穿越；容器只挂载自己的服务目录和公共配置。默认 Docker 网段为 `172.30.75.0/24`，如果已调整 Compose 固定 IP，还需给命令追加实际的 `--subnet 网段/24`。

**Linux 原生**

```bash
python3 /opt/datahub/src/yudao-cloud/docs/deployment/prepare-platform.py linux \
  --group datahub --java-home /opt/datahub/jdk25
```

**Docker**

```bash
python3 /opt/datahub/src/yudao-cloud/docs/deployment/prepare-platform.py docker --group 10001
```

检查以下命令。最后一个输出含 `trustedCertEntry`（或本地语言的受信任证书条目）。信任库仅装公有 CA 证书，`changeit` 是生成器采用的信任库口令。业务进程不得挂载 `pki-admin`。对外网站使用由用户设备信任的域名证书；内部 RPC CA 仅供服务间使用。[Spring Boot SSL bundle](https://docs.spring.io/spring-boot/4.1/reference/features/ssl.html)

```bash
for svc in system infra bpm dataforge modeling governance supply asset gateway; do
  test -s "/etc/datahub/services/$svc/application-prod.properties"
done
openssl verify -CAfile /etc/datahub/config/rpc-ca.crt /etc/datahub/services/governance/service.crt
openssl x509 -in /etc/datahub/services/governance/service.crt -noout -dates -ext subjectAltName
keytool -list -keystore /etc/datahub/config/platform-trust.p12 -storepass changeit -alias datahub-rpc-ca
```

七个有受保护 RPC 的服务使用 HTTPS 主端口和 `client-auth=want`，普通调用按原有登录/权限处理。受保护的 RPC 另外要求 TLS 会话中的客户端证书和配置的 SHA-256 指纹。Nacos 实例的 `secure=true` 元数据让网关选择 HTTPS。应用保留各自独立的私钥。网关、BPM 的 HTTP 端口只在受信网络可达。转发客户端证书信息的普通 HTTP 头无法完成上述身份验证。

生成器用于新装，遇到已有 `config`、`services` 或 `pki-admin` 会停止。证书一年到期，轮换前先向接收方加入新的指纹，发布新证书和私钥，验证调用后再移除旧指纹。自有 PKI 可替换同目录证书，并更新信任链、IP/DNS SAN 与对应的对端指纹。手册中的打包脚本会省略后端 local/dev profile 文件。项目源码、基线和其他默认配置仍需按内部制品管理，限制发布包与镜像仓的读取权限。生产连接使用新建账号和密钥。

两个额外配置入口是各服务的 `jobs.properties` 和 DataForge 单独的 `ds.properties`。生成的 `application-prod.properties` 会导入这些文件。变更后重启对应服务。部门、数据范围、文件权限保持由平台控制。初始配置使用平台账号密码和验证码登录。System 引用的微信 SDK 启动时需要非空 AppID，生成器在未接入微信时填入无外部授权的占位标识；启用微信功能时改用正式申请的凭据并另验登录流程。

## 3. 初始化管理员和文件配置

**仅用于刚按本手册导入的全新平台库，在首次放通用户访问前执行。** 基线含现成的管理员及演示账号、文件存储和数据源条目。先重置本地 `admin`，暂时停用其他种子登录账号，再在后台按实际需要创建或启用人员。已有业务库必须走原有账号管理流程。以下过程只在本机交互输入新密码，并使用项目密码编码器兼容的 BCrypt。

在 root Bash 设置运行方式，Linux 原生输入 `linux`，Docker 输入 `docker`。Docker 的第 1 至 4 节应已完成，Linux 需已完成数据库导入。SQL 只在本次会话执行。

```bash
read -rp '部署方式 (linux/docker): ' INSTALL_MODE
apt-get install -y python3-bcrypt
set -euo pipefail
umask 077
sql_file=$(mktemp)
trap 'rm -f "$sql_file"' EXIT
python3 - "$sql_file" <<'PY'
import bcrypt, getpass, pathlib, sys
first = getpass.getpass("输入新的平台 admin 密码（至少 12 个字符，最多 72 个 UTF-8 字节）：")
if len(first) < 12 or len(first.encode()) > 72 or first != getpass.getpass("再输一次："):
    sys.exit("密码长度不符或两次输入不一致，未变更数据库")
hashed = bcrypt.hashpw(first.encode(), bcrypt.gensalt(rounds=12)).decode()
pathlib.Path(sys.argv[1]).write_text(f"""
BEGIN;
DO $$ BEGIN
 IF (SELECT count(*) FROM "datahub-center".system_users WHERE username='admin' AND deleted=0) <> 1 THEN
   RAISE EXCEPTION '需要唯一的有效 admin，请核对基线';
 END IF;
END $$;
UPDATE "datahub-center".system_users SET password='{hashed}',status=0 WHERE username='admin' AND deleted=0;
UPDATE "datahub-center".system_users SET status=1 WHERE username<>'admin' AND deleted=0;
COMMIT;
""")
PY
case "$INSTALL_MODE" in
  linux)
    . /etc/datahub/platform.env
    PGPASSWORD="$DB_PASSWORD" psql -X -h "$DB_HOST" -p "$DB_PORT" -U "$DB_USER" -d "$DB_NAME" -v ON_ERROR_STOP=1 <"$sql_file"
    ;;
  docker)
    /usr/local/sbin/datahub-compose exec -T postgres psql -X -U postgres -d datahub -v ON_ERROR_STOP=1 <"$sql_file"
    ;;
  *) echo "请选择 linux 或 docker"; exit 1 ;;
esac
rm -f "$sql_file"
trap - EXIT
```

登录后通过「系统管理 → 用户管理」核对授权账号；核对 OAuth 客户端、数据源及文件配置中指向演示设施的记录，再开放业务网络和定时任务。新库通过平台重新登记源端与 Doris 连接并测试，保存的生产凭据将使用本环境 `MP_KEY`。应用持久化文件优先使用已准备并授权的 S3 兼容对象存储；单机也可在「基础设施 → 文件管理 → 文件配置」新增本地磁盘，选择 Infra 可持久写入的目录（例如 `/var/lib/datahub/uploads`，容器需有对应卷），访问域名填 `ADMIN_ORIGIN` 的实际值，设为主配置。上传一个小文件，打开其下载链接，再重启 Infra 复查同一链接，确认数据和域名映射有效。

如使用字段加密的「治理密钥中心」，在 Governance 私有配置中设置 `yudao.governance.key-center.active-version=v1` 并以 `yudao.governance.key-center.master-keys[v1]` 注入独立的 Base64 随机主密钥（至少 32 字节，可由 `openssl rand -base64 32` 生成后直接保存到密钥管理系统）。轮换时保留解密历史数据所需的旧版本。在线填报需要指定实际登记的 ODS 数据库编号 `DATAFORGE_FILL_ODS_DATABASE_ID`，并按填报模块支持的目标产品单独验收，不能直接沿用开发环境连接 ID。

## 4. 启用 XXL-Job 业务作业

整库同步由 DS 调度 SeaTunnel Zeta 执行。填报合并、目录采集、治理质检恢复、定时对账等使用 XXL-Job。基础配置先关闭执行器，准备好业务环境后再注册对应作业。Admin 使用 **XXL-Job 2.4.0、独立 MySQL 8 数据库**，通讯 token 必须与每个执行器一致。[项目任务清单](../jobs/xxl-job-tasks.md) · [上游建库脚本](https://github.com/xuxueli/xxl-job/blob/2.4.0/doc/db/tables_xxl_job.sql)

### 4A. Linux 原生安装 XXL-Job Admin

在同一台全新服务器的 root Bash 执行。使用单独 Linux 账号、JDK 17 和 MySQL。发布的 Admin 监听回环，SSH 隧道用于访问其后台。第一次启动前保存密码文件，并确认本机还没有旧的 `xxl_job` 库或同名用户。

```bash
set -euo pipefail
umask 077
apt-get install -y mysql-server openjdk-17-jdk-headless maven git
systemctl enable --now mysql
getent passwd xxladmin >/dev/null || useradd --system --user-group --create-home xxladmin
install -d -m 0755 /opt/datahub/xxl
cd /opt/datahub/xxl
test ! -e /etc/datahub/xxl.env
test "$(mysql -Nse "SELECT count(*) FROM information_schema.schemata WHERE schema_name='xxl_job'")" = 0
test "$(mysql -Nse "SELECT count(*) FROM mysql.user WHERE user='datahub_xxl'")" = 0
git clone --depth 1 --branch 2.4.0 https://github.com/xuxueli/xxl-job.git src
echo 'ba50287b544cb4a57e8eb12996c0c2f7dbd3e0a4c536b6a74472a4b087a54196  src/doc/db/tables_xxl_job.sql' | sha256sum -c -
mysql < src/doc/db/tables_xxl_job.sql
XXL_DB_PASSWORD=$(openssl rand -hex 24)
XXL_TOKEN=$(openssl rand -hex 32)
mysql <<SQL
CREATE USER 'datahub_xxl'@'127.0.0.1' IDENTIFIED BY '$XXL_DB_PASSWORD';
GRANT SELECT,INSERT,UPDATE,DELETE ON xxl_job.* TO 'datahub_xxl'@'127.0.0.1';
SQL
cat >/etc/datahub/xxl.env <<ENV
SPRING_DATASOURCE_URL=jdbc:mysql://127.0.0.1:3306/xxl_job?useUnicode=true&characterEncoding=UTF-8&serverTimezone=Asia/Shanghai&useSSL=false&allowPublicKeyRetrieval=true
SPRING_DATASOURCE_USERNAME=datahub_xxl
SPRING_DATASOURCE_PASSWORD=$XXL_DB_PASSWORD
XXL_JOB_ACCESSTOKEN=$XXL_TOKEN
SERVER_ADDRESS=127.0.0.1
SERVER_PORT=18989
ENV
JAVA17=$(find /usr/lib/jvm -mindepth 1 -maxdepth 1 -type d -name 'java-17-openjdk-*' -print -quit)
test -x "$JAVA17/bin/java"
(cd src && JAVA_HOME="$JAVA17" PATH="$JAVA17/bin:$PATH" mvn -pl xxl-job-admin -am -Dmaven.test.skip=true package)
install -m 0644 src/xxl-job-admin/target/xxl-job-admin-2.4.0.jar ./admin.jar
install -d -o xxladmin -g xxladmin /data/applogs/xxl-job
cat >/etc/systemd/system/datahub-xxl.service <<UNIT
[Unit]
Description=DataHub XXL-Job Admin
After=mysql.service network.target
[Service]
User=xxladmin
WorkingDirectory=/data/applogs/xxl-job
EnvironmentFile=/etc/datahub/xxl.env
ExecStart=$JAVA17/bin/java -Xms128m -Xmx512m -jar /opt/datahub/xxl/admin.jar
Restart=on-failure
[Install]
WantedBy=multi-user.target
UNIT
systemctl daemon-reload
systemctl enable --now datahub-xxl
systemctl status datahub-xxl --no-pager
```

### 4B. Docker 安装 XXL-Job Admin

复用项目固定版本的 Compose 和初始化校验；另外将 Admin 加入本手册的 `datahub` 网络，使用独立 MySQL 卷。仓库的官方镜像约定为 `linux/amd64`，首次服务器按 x86_64 选型。ARM 节点应提供经实测的同版本镜像或连接独立 x86_64 Admin。以下针对第一次部署。

```bash
set -euo pipefail
umask 077
install -d -m 0700 /opt/datahub/xxl-compose/runtime
cd /opt/datahub/xxl-compose
test ! -e .env
cp /opt/datahub/src/yudao-cloud/deploy/xxl-job-local/compose.yaml compose.yaml
curl -fsSLo runtime/tables_xxl_job.sql https://raw.githubusercontent.com/xuxueli/xxl-job/2.4.0/doc/db/tables_xxl_job.sql
echo 'ba50287b544cb4a57e8eb12996c0c2f7dbd3e0a4c536b6a74472a4b087a54196  runtime/tables_xxl_job.sql' | sha256sum -c -
# 官方 MySQL 容器的初始化进程需要读取公开的建库 SQL。
chmod 0644 runtime/tables_xxl_job.sql
cat >.env <<ENV
MYSQL_ROOT_PASSWORD=$(openssl rand -hex 32)
MYSQL_PASSWORD=$(openssl rand -hex 24)
XXL_JOB_ACCESS_TOKEN=$(openssl rand -hex 32)
ENV
cat >compose.override.yaml <<'YAML'
services:
  admin:
    networks:
      default: {}
      platform:
        aliases: [xxl-admin]
networks:
  platform:
    external: true
    name: datahub
YAML
docker compose -p datahub-xxl config --quiet
docker compose -p datahub-xxl up -d
docker compose -p datahub-xxl ps
```

### 4C. 绑定平台执行器和配置第一次调度

以 DataForge 数据库监控为例。先选部署方式，只会在首次创建 `jobs.properties`。其它执行器可依同一办法使用各自服务名和可达的唯一回调地址、端口；清单中的每个 JobHandler 都有归属服务。

```bash
read -rp '执行器部署方式 (linux/docker): ' JOB_MODE
case "$JOB_MODE" in
 linux)
   XXL_ACCESS=$(sed -n 's/^XXL_JOB_ACCESSTOKEN=//p' /etc/datahub/xxl.env)
   ADMIN_URL=http://127.0.0.1:18989/xxl-job-admin/
   CALLBACK=127.0.0.1
   JOB_GID=datahub ;;
 docker)
   XXL_ACCESS=$(sed -n 's/^XXL_JOB_ACCESS_TOKEN=//p' /opt/datahub/xxl-compose/.env)
   ADMIN_URL=http://xxl-admin:8080/xxl-job-admin/
   CALLBACK=dataforge
   JOB_GID=10001 ;;
 *) echo "部署方式错误"; exit 1 ;;
esac
test -n "$XXL_ACCESS"
JOBS=/etc/datahub/services/dataforge/jobs.properties
test ! -e "$JOBS"
install -m 0640 -o root -g "$JOB_GID" /dev/null "$JOBS"
cat >"$JOBS" <<PROPS
xxl.job.enabled=true
xxl.job.admin.addresses=$ADMIN_URL
xxl.job.access-token=$XXL_ACCESS
xxl.job.executor.appname=dataforge-server
xxl.job.executor.ip=$CALLBACK
xxl.job.executor.port=10024
PROPS
unset XXL_ACCESS
if [[ "$JOB_MODE" = linux ]]; then systemctl restart datahub@dataforge; else /usr/local/sbin/datahub-compose restart dataforge; fi
```

从工作站通过 `ssh -L 18989:127.0.0.1:18989 用户@服务器` 建隧道，在浏览器打开 `http://127.0.0.1:18989/xxl-job-admin/`。首次官方账号为 `admin`，初始密码 `123456`，先修改。进入「执行器管理」创建 AppName `dataforge-server` 并确认显示回调地址。进入「任务管理」选择此执行器，选 BEAN，填写清单中的 JobHandler 和所需参数，先手动执行一次，检查执行日志，再启用 Cron。按原生部署的同机示例绑定本机回调；多机时需改为 Admin 能访问的私网地址。不要在自动路由的执行器中登记预发布节点。

## 5. 开放流量前的验收记录

| 验收项 | 做什么 | 应看到什么 |
| --- | --- | --- |
| 身份 | 用新密码登录、退出，再用无权限的普通账号访问原管理菜单 | 验证码正常、登录成功，普通账号无法调用受限接口 |
| 服务发现与 TLS | 查看 Nacos 服务列表，用管理网页读取用户、数据源和治理页面 | 九个服务按真实地址注册，网关无 503，服务间无证书错误 |
| 数仓 | 在数据中台登记源端和 Doris，测试连接，读取 `ods` 表结构；从执行 Worker 验证 FE SQL、FE/BE HTTP | 平台能读元数据，用于导入的入口和重定向地址可达 |
| 调度 | 发起单表小任务并打开 DS 实例、节点和日志；核对目标表行数 | 取得真实实例 ID，节点终态和行数与 Doris 实查一致 |
| 持久化 | 在维护窗口分别重启一个 Worker、一个应用服务；重新打开先前实例及上传文件 | DS 元库保有实例，Worker 日志卷可读，业务文件和权限正常 |
| 恢复 | 在隔离环境恢复平台 PG、DS 元库、Doris、文件存储和密钥 | 能登录、解密连接、查询同一批数据并找到原实例，恢复耗时有记录 |

单机部署用于首次投运与业务验收。正式要求机器故障时继续服务，应在投运前给 PostgreSQL、Redis、Nacos、DS Master/Worker/注册中心、Doris FE/BE、文件存储分别配好跨节点容错及异机备份，并按实际数据量、同步并发和恢复目标测试。

### 本次核对范围

- 在隔离 PostgreSQL 16 空库中以平台库所有者成功导入 `0317` 基线，确认 390 张表、`btree_gist` 与 `pg_trgm` 两个扩展。用生成的 prod 配置逐个启动了八个后端和网关。另用 Nacos 3.1.1、PostgreSQL 和 Redis 验证了 System 服务注册，System 与网关健康均为 `UP`，经网关到 System 的 HTTPS 路由取得正常验证码业务回执。
- 两种 Kafka 拓扑都在隔离环境以应用账号实际生产、消费已知消息。DS 3.4.2 的正式建库工具成功初始化独立元库，API 和 Worker 入口均完成健康检查。
- DataX 202308 官方样例读出 100,000 行、失败 0 行。另在隔离的真实 DS 集群用原生 `DATAX` 节点执行三行样例，工作流与节点均为 `SUCCESS`，日志读出 3 行、失败 0 行。
- 本次没有在目标 Ubuntu 机器整套安装。数仓投运仍以现场 FE、BE、Worker 的网络和账号为准，应从中台发起写入 Doris 的整库同步作业并回查目标表。Linux systemd 自启、多机故障切换、备份恢复和容量也需要现场验证。
