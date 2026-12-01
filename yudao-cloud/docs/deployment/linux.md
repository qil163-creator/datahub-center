# 数据中台部署手册 · Linux 原生版

本文在 **Ubuntu Server 24.04 LTS、systemd、单台私有服务器**上部署网关、八个后端服务和管理端；使用 PostgreSQL 16 保存平台元数据，使用 **Doris 4.0.8 作为必选数仓**，同时部署 Redis、Nacos、Kafka 和 DolphinScheduler，Worker 提供 DataX 及 DB Switch。适合首次安装和验证。如果生产需要多副本或数据库故障切换，可沿用相同的应用制品，对接单位已有的高可用 PostgreSQL、Redis、Nacos 和 DS 集群，分别填写可达地址。Docker 用户请从 [Docker 部署手册](docker.md) 开始。

**执行顺序**：1–4 准备机器、工具和源码 → 5–7 启动基础服务并安装或接入 Doris、Kafka → 8 配置平台 → 9–10 启动业务及网页并登记四层数仓连接 → 11 增加 DS 插件并验证真实同步。每段按标题注明的机器和账号执行。命令使用 Bash。示例的域名、服务器地址、证书和数据库凭证必须对应自己的机器。第一次部署先限制入口只允许管理员来源 IP，完成种子账号处理与整体验收后再向用户开放。

## 1. 准备清单和服务器

| 项目 | 本手册选用 | 用途与判断 |
| --- | --- | --- |
| 计算和磁盘 | 平台应用与本机编译的试装预算从 8 vCPU、32 GiB RAM、100 GiB 可用磁盘起评估 | 工程有九个 Java 进程，前端构建允许占用 8 GiB 堆。另给 Doris 预留 FE 8 GiB、BE 16 GiB 和独立数据盘，Kafka 单算堆、页缓存及消息保留磁盘，DS Worker 按引擎并发另算。全栈同机需把这些预算相加，按真实负载压测 |
| 平台数据库 | PostgreSQL 16 + contrib，数据库 `datahub`，schema `"datahub-center"` | 存放平台元数据、权限、任务定义及业务表。DS 使用自己的元数据库 |
| **必选数据仓库** | **Apache Doris 4.0.8**，FE + BE，四个物理层库 ods/dwd/dws/dim | 保存分层数据。FE 9030、8030 和 BE 8040 对相应客户端及 Worker 可达。独立生产容量规划见 [Doris 原生安装和验收](doris.md) |
| **必选消息服务** | Apache Kafka 3.9.1，KRaft，客户端 SASL_SSL，JDK 17 | Kafka 消息源和目标。独立验证 Broker、ACL 和真实生产/消费，再到 DataForge 测试连接。[Kafka 原生安装](kafka.md) |
| 缓存与注册 | Redis，Nacos 3.1.1 | 应用缓存、令牌和注册发现。本文使用 Nacos 的单机嵌入式持久存储 |
| 编译工具 | JDK 25、Maven 3.9、Node.js 24.12 或更高的 24.x、项目锁定版本的 pnpm | JVM 运行后端和 DB Switch Runner；Node、pnpm、Maven 仅构建需要。Nacos 示例另用 JDK 17，DS 用其手册指定的 JDK |
| HTTP 入口 | Nginx、一个已解析到服务器的域名、该域名的 TLS 完整证书链与私钥 | 浏览器通过同一域名访问页面、API 和 WebSocket |
| 调度与搬数 | DS 3.4.2、DB Switch 插件和 Java 25 Runner、DataX 202308、Python 3、DataX Java 8、所需 reader/writer | 配通 DS → 原生 DATAX、DS → 受管 DataX 写 Doris 及 DS → 原生 DBSWITCH。SeaTunnel、Spark、Flink 按具体引擎任务准备 |
| 业务扩展 | XXL-Job、文件存储、kkFileView、其他消息系统 | 分别用于业务周期作业、文件上传、在线预览、RabbitMQ 等其他特定消息连接器，按启用的具体功能准备。见第 11 节 |

**云主机安全组/机房防火墙**先配置入站白名单：SSH 仅管理网段，HTTPS 首次仅验收人员，公网服务正式开放时只放行网页入口。其余端口仅供部署拓扑中的对应主机访问。单机内网环境下 Nacos 包含 8080（控制台）、8848、9848、9849，PostgreSQL 5432、Redis 6379、Kafka 客户端 9092、Kafka 控制器 9093、DS 12345、各微服务端口均须受限。JDK 服务指定监听或注册地址不代表主机防火墙会自动生效。多机时分别验证 Web→Gateway、各应用→Nacos/PG/Redis、DataForge→DS API、DS Master→Worker、Worker→源/目标数据库、应用及引擎→Kafka 各 Broker 的广播地址。

在服务器用具有 sudo 权限的账号执行。进入 root Bash 后，后续标为「服务器」的代码块都在这个 shell 中运行。软件包安装阶段请保持外部业务入口关闭。

```bash
sudo -i
```

以下命令在服务器的 root Bash 中执行（Ubuntu 默认）。在其他 shell 下请先输入 `bash` 并回车。

```bash
set -euo pipefail
umask 027
. /etc/os-release
[[ "$ID" = ubuntu && "$VERSION_ID" = 24.04 ]]
uname -m
free -h
df -h / /opt
ss -lnt
apt-get update
apt-get install -y ca-certificates curl gnupg jq openssl rsync git unzip xz-utils nginx \
  postgresql-16 postgresql-client-16 postgresql-contrib redis-server \
  python3 python3-yaml python3-bcrypt build-essential openssh-client
getent passwd datahub >/dev/null || useradd --system --create-home --home-dir /var/lib/datahub --shell /usr/sbin/nologin datahub
getent passwd dhbuild >/dev/null || useradd --create-home --shell /bin/bash dhbuild
install -d -m 0755 /opt/datahub /opt/datahub/app /var/www/datahub
install -d -o dhbuild -g dhbuild -m 0755 /opt/datahub/src
install -d -o root -g datahub -m 0750 /etc/datahub
install -d -m 0700 /var/backups/datahub
```

## 2. 取得与本次发布对应的源码

在**自己电脑的项目根目录**执行。若 macOS 终端当前是 zsh，先输入 `bash` 回车。如果使用内部制品库，也可以让发布人员提供包含下面两个顶层目录的已审核发行包与校验文件。以下命令打包两个项目已提交的业务源码，并带上当前工作区的本套手册和公开模板。核对输出的提交号与本次要发布的业务代码一致；现场连接文件和证书在服务器创建。

```bash
git -C yudao-cloud ls-files --error-unmatch pom.xml
git -C yudao-ui-admin-vben ls-files --error-unmatch package.json
release_dir=$(mktemp -d)
bash yudao-cloud/docs/deployment/pack-source.sh "$PWD" "$release_dir/datahub-src.tar.gz"
(cd "$release_dir"; if command -v sha256sum >/dev/null; then sha256sum datahub-src.tar.gz; else shasum -a 256 datahub-src.tar.gz; fi) > "$release_dir/datahub-src.tar.gz.sha256"
read -rp '输入 SSH 地址，例如 deploy@10.0.0.12：' SSH_TARGET
scp "$release_dir/datahub-src.tar.gz" "$release_dir/datahub-src.tar.gz.sha256" "$SSH_TARGET:~/"
```

回到**服务器**，将 SSH 上传目录填成上一步登录账号的家目录，例如 `/home/deploy`。下面的解压步骤只对空源码目录执行。

```bash
read -rp '上传文件所在绝对目录：' UPLOAD_DIR
(cd "$UPLOAD_DIR" && sha256sum -c datahub-src.tar.gz.sha256)
test ! -e /opt/datahub/src/yudao-cloud
test ! -e /opt/datahub/src/yudao-ui-admin-vben
tar -xzf "$UPLOAD_DIR/datahub-src.tar.gz" -C /opt/datahub/src --no-same-owner
chown -R dhbuild:dhbuild /opt/datahub/src/yudao-{cloud,ui-admin-vben}
test -f /opt/datahub/src/yudao-cloud/sql/postgresql/datahub-center.sql
test -f /opt/datahub/src/yudao-ui-admin-vben/pnpm-lock.yaml
```

## 3. 安装编译和执行工具

服务器执行。JDK 使用 Adoptium 的签名 apt 仓库；安装 JDK 25 给应用和 JDK 17 给 Nacos。Maven 从 Apache 发行归档校验 SHA-512，Node 使用前端仓库 .node-version 固定的 24.x 版本并校验 SHA-256。这些下载需允许出站 HTTPS。隔离网可先在联网构建机完成同样的校验，再转入制品。[Adoptium DEB 安装](https://adoptium.net/installation/linux/) · [Maven 3.9.11](https://maven.apache.org/docs/3.9.11/release-notes.html) · [Node 24 官方发行](https://nodejs.org/en/download/archive/v24.12.0)

```bash
install -d -m 0755 /etc/apt/keyrings
curl -fsSL https://packages.adoptium.net/artifactory/api/gpg/key/public |
  gpg --dearmor --yes -o /etc/apt/keyrings/datahub-adoptium.gpg
chmod 0644 /etc/apt/keyrings/datahub-adoptium.gpg
echo "deb [signed-by=/etc/apt/keyrings/datahub-adoptium.gpg] https://packages.adoptium.net/artifactory/deb noble main" > /etc/apt/sources.list.d/datahub-adoptium.list
apt-get update
apt-get install -y temurin-25-jdk temurin-17-jdk
for release in 25 17; do
  javac_path=$(dpkg -L "temurin-${release}-jdk" | grep '/bin/javac$')
  ln -sfn "$(dirname "$(dirname "$javac_path")")" "/opt/datahub/jdk$release"
done
/opt/datahub/jdk25/bin/java -version
/opt/datahub/jdk17/bin/java -version

tool_tmp=$(mktemp -d)
cd "$tool_tmp"
mvn_ver=3.9.11
mvn_pkg="apache-maven-$mvn_ver-bin.tar.gz"
mvn_url="https://archive.apache.org/dist/maven/maven-3/$mvn_ver/binaries"
curl -fsSLO "$mvn_url/$mvn_pkg"
curl -fsSLo maven.sha512 "$mvn_url/$mvn_pkg.sha512"
printf '%s  %s\n' "$(awk '{print $1}' maven.sha512)" "$mvn_pkg" | sha512sum -c -
install -d -m 0755 /opt/datahub/maven
tar -xzf "$mvn_pkg" -C /opt/datahub/maven --strip-components=1
ln -sfn /opt/datahub/maven/bin/mvn /usr/local/bin/mvn

case "$(uname -m)" in x86_64) node_arch=x64;; aarch64) node_arch=arm64;; *) echo '请使用 x86_64 或 aarch64 构建机'; exit 1;; esac
node_ver="v$(tr -d '[:space:]' < /opt/datahub/src/yudao-ui-admin-vben/.node-version)"
[[ "$node_ver" =~ ^v24\.[0-9]+\.[0-9]+$ ]]
node_pkg="node-$node_ver-linux-$node_arch.tar.xz"
node_url="https://nodejs.org/dist/$node_ver"
curl -fsSLO "$node_url/$node_pkg"
curl -fsSLo SHASUMS256.txt "$node_url/SHASUMS256.txt"
awk -v f="$node_pkg" '$2==f' SHASUMS256.txt | sha256sum -c -
install -d -m 0755 /opt/datahub/node
tar -xJf "$node_pkg" -C /opt/datahub/node --strip-components=1
export JAVA_HOME=/opt/datahub/jdk25
export PATH="/opt/datahub/node/bin:$JAVA_HOME/bin:/opt/datahub/maven/bin:$PATH"
pnpm_spec=$(node -p "require('/opt/datahub/src/yudao-ui-admin-vben/package.json').packageManager")
npm install --prefix /opt/datahub/node -g "$pnpm_spec"
node --version
pnpm --version
mvn --version
cd /opt/datahub
```

确认 Maven 打印的 Java 是 25、Node 是 24.12+、pnpm 与根 `package.json` 的 `packageManager` 完全一致。如重新登录，重新执行上述 `export JAVA_HOME`、`export PATH`。若服务器不承担构建，只需安装运行用 Java，直接从同架构发布流水线获取下文对应的 JAR 和前端 dist 文件。

## 4. 创建仅本机使用的生产环境文件

在服务器执行。输入管理端的 HTTPS 根地址和自选的 Nacos 应用账号密码（第 7 节用同一密码建立 `datahub` 用户）。其余口令首次随机生成。环境文件与真实数据库凭据需要加密备份，尤其是 `MP_KEY`；重装与迁移沿用已加密业务数据对应的原值。已有文件时跳过生成，不要覆盖。

```bash
if [[ ! -f /etc/datahub/platform.env ]]; then
  read -rp '管理端完整地址，例如 https://datahub.example.cn：' origin
  [[ "$origin" =~ ^https://[a-zA-Z0-9.-]+$ ]]
  read -rsp '为 Nacos 应用用户 datahub 设置密码（至少 20 位，使用字母和数字）：' nacos_pwd
  echo
  [[ "$nacos_pwd" =~ ^[A-Za-z0-9]{20,64}$ ]]
  (umask 077
   cat > /etc/datahub/platform.env <<ENV
DB_HOST=127.0.0.1
DB_PORT=5432
DB_NAME=datahub
DB_USER=datahub
DB_PASSWORD=$(openssl rand -hex 24)
REDIS_HOST=127.0.0.1
REDIS_PORT=6379
REDIS_PASSWORD=$(openssl rand -hex 24)
NACOS_ADDR=127.0.0.1:8848
NACOS_USER=datahub
NACOS_PASSWORD=$nacos_pwd
MP_KEY=$(openssl rand -hex 8)
ADMIN_ORIGIN=$origin
ENV
  )
  unset nacos_pwd
fi
chmod 0600 /etc/datahub/platform.env
. /etc/datahub/platform.env
```

## 5. 初始化全新的平台 PostgreSQL 数据库

仅在新装的 PostgreSQL 上执行。本数据库包含平台自己的 `"datahub-center"` schema。先确认同名数据库和角色均不存在。命令遇到现有数据库会停止，避免把仓库里含有 DROP 的基线跑到已有业务数据上。使用现有数据库时直接跳到下面的「已有平台升级」。

```bash
systemctl enable --now postgresql
pg_isready -h 127.0.0.1 -p 5432
runuser -u postgres -- psql -X -Atc 'SHOW server_version'
. /etc/datahub/platform.env
test "$(runuser -u postgres -- psql -X -Atc "select count(*) from pg_database where datname='datahub'")" = 0
test "$(runuser -u postgres -- psql -X -Atc "select count(*) from pg_roles where rolname='datahub'")" = 0
export DB_PASSWORD
runuser --preserve-environment -u postgres -- psql -X -v ON_ERROR_STOP=1 -d postgres <<'SQL'
\getenv app_password DB_PASSWORD
CREATE ROLE datahub LOGIN PASSWORD :'app_password';
CREATE DATABASE datahub WITH OWNER=datahub ENCODING='UTF8' TEMPLATE=template0;
ALTER ROLE datahub IN DATABASE datahub SET search_path TO "datahub-center", public;
SQL
unset DB_PASSWORD
. /etc/datahub/platform.env
base_sql=/opt/datahub/src/yudao-cloud/sql/postgresql/datahub-center.sql
head -1 "$base_sql"
PGPASSWORD="$DB_PASSWORD" psql -X -v ON_ERROR_STOP=1 -h "$DB_HOST" -U "$DB_USER" -d "$DB_NAME" \
  -f "$base_sql" >/var/backups/datahub/first-import.log 2>&1 || { tail -n 8 /var/backups/datahub/first-import.log; exit 1; }
PGPASSWORD="$DB_PASSWORD" psql -X -v ON_ERROR_STOP=1 -h "$DB_HOST" -U "$DB_USER" -d "$DB_NAME" \
  -c "SELECT current_schema(), to_regclass('system_users') AS users, to_regclass('system_menu') AS menus" \
  -c "SELECT extname FROM pg_extension WHERE extname IN ('btree_gist','pg_trgm')"
sha256sum "$base_sql" > /var/backups/datahub/baseline.sha256
head -1 "$base_sql" > /var/backups/datahub/baseline-version.txt
```

成功时首列为 `datahub-center`，两个表名都有值，并列出两个扩展。本次编写时，在独立的 PostgreSQL 16 空库以非超级用户数据库所有者导入截至 0317 的仓库基线，核对到 390 张表、两个扩展及一名有效的 `admin`。若首装导入中途报错，保存日志，确认目标是本次新建空库，请 DBA 在干净新库重试。已有数据的生产库使用备份恢复与版本升级流程。

**已有平台升级**：取得上次发布记录的最高编号和每个已执行文件的 SHA-256，备份数据库，阅读本次新增的 `sql/postgresql/migrations/NNNN_*.sql` 头部前置条件与回滚说明。仅把编号较大的缺失迁移按数字升序执行，每个成功后记录编号和 SHA-256。空库基线已包含首行所示编号及以前的迁移。可以用下列只读命令列出候选文件；已有库若没有可信记录，先和 DBA 核对。

```bash
read -rp '输入上次已完成的四位迁移号：' previous
[[ "$previous" =~ ^[0-9]{4}$ ]]
find /opt/datahub/src/yudao-cloud/sql/postgresql/migrations -maxdepth 1 -name '[0-9][0-9][0-9][0-9]_*.sql' -printf '%f\n' |
  LC_ALL=C sort | awk -v previous="$previous" 'substr($0,1,4)+0 > previous+0'
```

## 6. 启动 Redis

服务器执行。这里使用 Ubuntu 安装的 Redis 服务，仅监听本机。单机平台使用刚才保存的随机密码。以下配置单独写入本次平台专用的 Redis 实例。如果 Redis 已供其他系统使用，请由管理员建立专用实例，按真实地址和密码填回环境文件。

```bash
. /etc/datahub/platform.env
install -d -o root -g redis -m 0750 /etc/redis/datahub
install -o root -g redis -m 0640 /dev/null /etc/redis/datahub/instance.conf
cat > /etc/redis/datahub/instance.conf <<REDIS
bind 127.0.0.1
protected-mode yes
requirepass $REDIS_PASSWORD
appendonly yes
REDIS
grep -qxF 'include /etc/redis/datahub/instance.conf' /etc/redis/redis.conf ||
  echo 'include /etc/redis/datahub/instance.conf' >> /etc/redis/redis.conf
systemctl enable redis-server
systemctl restart redis-server
REDISCLI_AUTH="$REDIS_PASSWORD" redis-cli -h "$REDIS_HOST" -p "$REDIS_PORT" ping
```

应返回 `PONG`。服务使用 `/var/lib/redis` 持久化。Redis、PostgreSQL、Nacos 和应用之间的环回地址均以当前单机部署为前提。

## 7. 启动 Nacos 并建立应用账号

服务器执行。本例固定 Nacos 3.1.1 和 JDK 17，通过 GitHub 发行元数据核验 tar 包；若企业网络屏蔽 GitHub，向制品管理员领取同版本文件和已核验的 SHA-256，再执行解压及其后步骤。Nacos 管理控制台默认 8080，应用连接 8848。单机内置数据库在 `/opt/datahub/nacos/data`。[Nacos 3.1 启动与首次登录](https://nacos.io/en/docs/v3.1/quickstart/quick-start/) · [3.1.1 默认配置](https://github.com/alibaba/nacos/blob/3.1.1/distribution/conf/application.properties)

```bash
cd "$(mktemp -d)"
nacos_ver=3.1.1
nacos_pkg="nacos-server-$nacos_ver.tar.gz"
nacos_hash=debde7ee40ecc1d88ee21f7aee87df18e3006cde07482fd81f6a6847f0375442
curl -fsSLo "$nacos_pkg" "https://github.com/alibaba/nacos/releases/download/$nacos_ver/$nacos_pkg"
printf '%s  %s\n' "$nacos_hash" "$nacos_pkg" | sha256sum -c -
test ! -e /opt/datahub/nacos/conf/application.properties
getent passwd dhnacos >/dev/null || useradd --system --no-create-home --shell /usr/sbin/nologin dhnacos
install -d -m 0755 /opt/datahub/nacos
tar -xzf "$nacos_pkg" --no-same-owner -C /opt/datahub/nacos --strip-components=1
cd /opt/datahub/nacos
python3 - <<'PY'
from pathlib import Path
import base64, re, secrets
p = Path("conf/application.properties")
text = p.read_text()
for key, value in {
    "nacos.core.auth.enabled": "true",
    "nacos.core.auth.server.identity.key": "dh" + secrets.token_hex(16),
    "nacos.core.auth.server.identity.value": secrets.token_hex(32),
    "nacos.core.auth.plugin.nacos.token.secret.key": base64.b64encode(secrets.token_bytes(48)).decode(),
}.items():
    text, count = re.subn(r"^" + re.escape(key) + r"=.*$", key + "=" + value, text, flags=re.M)
    assert count == 1, key
p.write_text(text)
PY
chown -R dhnacos:dhnacos /opt/datahub/nacos
chmod 0600 /opt/datahub/nacos/conf/application.properties
cat > /etc/systemd/system/datahub-nacos.service <<'UNIT'
[Unit]
Description=DataHub Nacos
After=network-online.target
Wants=network-online.target

[Service]
Type=forking
User=dhnacos
Group=dhnacos
WorkingDirectory=/opt/datahub/nacos
Environment=JAVA_HOME=/opt/datahub/jdk17
ExecStart=/bin/bash /opt/datahub/nacos/bin/startup.sh -m standalone
Restart=on-failure
RestartSec=10
LimitNOFILE=65536

[Install]
WantedBy=multi-user.target
UNIT
systemctl daemon-reload
systemctl enable --now datahub-nacos
curl --retry 45 --retry-delay 2 --retry-connrefused -fsS http://127.0.0.1:8080/index.html -o /dev/null
ss -lnt | grep -E ':(8080|8848|9848) '
```

在**自己电脑**打开仅绑定本地地址的管理隧道。该终端在使用控制台期间保持打开。

```bash
read -rp '服务器 SSH 地址：' SSH_TARGET
ssh -N -L 127.0.0.1:18080:127.0.0.1:8080 "$SSH_TARGET"
```

浏览器访问 `http://127.0.0.1:18080/index.html`。首次为内置管理员 `nacos` 设置独立强密码，随后登录。在「权限控制」中建立用户 `datahub`，使用第 4 节输入的密码，为它绑定单独角色，并为该角色授权目标命名空间的配置读取与服务注册/发现权限。此示例使用默认 `public` 命名空间与 `DEFAULT_GROUP`。在「服务列表」核对后续注册实例即可。公共和逐服务的 Spring 生产配置在第 8 节落盘。

### 7.1 安装必选 Doris 数仓

现在按 [Doris 原生手册第 1–3 节](doris.md) 完成软件安装、FE/BE 注册、创建 ods/dwd/dws/dim 及授权。已具备高可用 Doris 的环境请让 DBA 提供集群版本、四个层库和可达端点。取得 `SHOW FRONTENDS` 与 `SHOW BACKENDS` 的在线结果后再继续，待网页上线时按同一手册第 4–6 节绑定 ODS 并验收。Doris 若与应用同机，请在第 1 节的应用资源预算外另计 FE、BE 与磁盘容量。

### 7.2 安装必选 Kafka 消息服务

按 [Kafka 原生手册第 1–4 节](kafka.md) 安装或接入 Kafka，配置认证、持久盘和广播地址，用应用账号向隔离 Topic 发送唯一消息并回读。第 8 节生成平台信任库后，按同一手册第 5 节导入 Kafka 公共 CA；在页面登记 Kafka 连接并验证元数据探测。正式消费任务另按具体引擎的凭据与 Topic 绑定能力验证。

## 8. 生成生产配置、服务间证书和后端制品

服务器执行。先阅读 [生产配置、登录初始化和证书说明](platform-config.md)，按其中步骤准备启动必需的参数、CA/私钥和初始管理员。本例在同机发布，内部证书 SAN 与 Nacos 实例地址均须覆盖 `127.0.0.1`。企业已有 PKI 时使用本单位签发的证书并按同一份说明接入。

```bash
cd /opt/datahub/src/yudao-cloud
python3 docs/deployment/prepare-platform.py linux --group datahub --java-home /opt/datahub/jdk25
test -s /etc/datahub/config/application-prod.properties
test -s /etc/datahub/config/platform-trust.p12
test -s /etc/datahub/config/rpc-ca.crt
for name in system infra bpm modeling governance asset supply dataforge gateway; do
  test -s "/etc/datahub/services/$name/application-prod.properties"
done
```

编译可在发布机执行。以下命令由普通构建用户完成，不读取 `platform.env`。显式选择当前八个服务和网关，不启动 `yudao-server` 聚合应用。项目的 Maven 参数从后端根目录解析。运行时仅使用下方列出的 Spring Boot 可执行制品，`*-sources.jar` 与 `.original` 文件不能用于启动。

```bash
cd /opt/datahub/src/yudao-cloud
mods=(system infra bpm modeling governance asset supply dataforge)
reactor=:yudao-gateway
for m in "${mods[@]}"; do reactor+=",:yudao-module-$m-server"; done
runuser -u dhbuild -- env JAVA_HOME=/opt/datahub/jdk25 /opt/datahub/maven/bin/mvn \
  -B -ntp -pl "$reactor" -am -DskipTests package
install -m 0644 yudao-gateway/target/yudao-gateway.jar /opt/datahub/app/gateway.jar
for m in "${mods[@]}"; do
  name="yudao-module-$m-server"
  install -m 0644 "yudao-module-$m/$name/target/$name.jar" "/opt/datahub/app/$m.jar"
done
(cd /opt/datahub/app && sha256sum *.jar) > /var/backups/datahub/application-jars.sha256
```

## 9. 用 systemd 管理九个 Java 服务

服务由 `datahub` 账号运行，systemd 读取 root 专属的环境文件。将公共生产配置、当前服务目录同时交给 Spring Boot。应用日志默认写在 `/var/lib/datahub/logs`；控制台输出可用 `journalctl` 搜索。

```bash
cat > /etc/systemd/system/datahub@.service <<'UNIT'
[Unit]
Description=DataHub %i
After=network-online.target postgresql.service redis-server.service datahub-nacos.service
Wants=network-online.target

[Service]
Type=simple
User=datahub
Group=datahub
WorkingDirectory=/var/lib/datahub
EnvironmentFile=/etc/datahub/platform.env
EnvironmentFile=-/etc/datahub/%i.env
Environment=SPRING_PROFILES_ACTIVE=prod
Environment=SPRING_CONFIG_ADDITIONAL_LOCATION=file:/etc/datahub/config/,file:/etc/datahub/services/%i/
ExecStart=/opt/datahub/jdk25/bin/java -Xms256m -Xmx1g -Djava.awt.headless=true -Duser.home=/var/lib/datahub -Djavax.net.ssl.trustStore=/etc/datahub/config/platform-trust.p12 -Djavax.net.ssl.trustStorePassword=changeit -jar /opt/datahub/app/%i.jar
Restart=on-failure
RestartSec=10
TimeoutStopSec=90
UMask=0027
LimitNOFILE=65536

[Install]
WantedBy=multi-user.target
UNIT
systemctl daemon-reload
names=(system infra bpm modeling governance asset supply dataforge gateway)
ports=(48081 49082 48183 50014 50004 50003 50001 50024 48083)
for i in "${!names[@]}"; do
  name=${names[$i]}
  port=${ports[$i]}
  systemctl enable --now "datahub@$name"
  case "$name" in
    bpm|gateway) endpoint="http://127.0.0.1:$port"; curl_opts=() ;;
    *) endpoint="https://127.0.0.1:$port"; curl_opts=(--cacert /etc/datahub/config/rpc-ca.crt) ;;
  esac
  ready=0
  for attempt in $(seq 1 90); do
    if curl -fsS --max-time 3 "${curl_opts[@]}" "$endpoint/actuator/health" 2>/dev/null |
         jq -e '.status=="UP"' >/dev/null; then ready=1; break; fi
    sleep 2
  done
  (( ready == 1 )) || { journalctl -u "datahub@$name" -n 80 --no-pager; exit 1; }
  echo "$name $port UP"
done
```

当前服务器依赖和业务数据量决定实际堆内存需要。`-Xmx1g` 是启动示例，纳入生产压测后再设置。网关端口是 48083，BPM 是 **48183**。对外流量统一经 Nginx；在 Nacos 控制台应看到 `system-server`、`infra-server`、`bpm-server`、`modeling-server`、`governance-server`、`asset-server`、`supply-server`、`dataforge-server`、`gateway-server`。

## 10. 构建管理端并设置 HTTPS

服务器执行。生成的网页只通过当前 HTTPS 域名连接网关。构建后 Node 无需常驻。验证码与后端保持一致，平台登录使用 HTTPS，应用层请求加密开关和生产配置配对。若使用在线预览或 GoView，将下面的地址换成该浏览器可访问、且具有相应服务与反向代理的 HTTPS 地址。

```bash
. /etc/datahub/platform.env
cd /opt/datahub/src/yudao-ui-admin-vben
front_env=apps/web-antdv-next/.env.production.local
test ! -e "$front_env"
cat > "$front_env" <<WEB
VITE_BASE=/
VITE_BASE_URL=$ADMIN_ORIGIN
VITE_GLOB_API_URL=/admin-api
VITE_APP_TENANT_ENABLE=false
VITE_APP_CAPTCHA_ENABLE=true
VITE_APP_API_ENCRYPT_ENABLE=false
VITE_APP_STORE_SECURE_KEY=$(openssl rand -hex 16)
VITE_APP_DEFAULT_USERNAME=
VITE_APP_DEFAULT_PASSWORD=
VITE_APP_BAIDU_CODE=
VITE_BAIDU_MAP_KEY=
VITE_KK_FILE_VIEW_URL=$ADMIN_ORIGIN/preview
VITE_GOVIEW_URL=$ADMIN_ORIGIN/goview
WEB
chown dhbuild:dhbuild "$front_env"
chmod 0600 "$front_env"
runuser -u dhbuild -- env CI=true PATH="/opt/datahub/node/bin:$PATH" pnpm install --frozen-lockfile
runuser -u dhbuild -- env CI=true PATH="/opt/datahub/node/bin:$PATH" pnpm run build:antdv-next
test -s apps/web-antdv-next/dist/index.html
grep -lF '/admin-api' apps/web-antdv-next/dist/_app-config*.js
web_release="/var/www/datahub/$(date -u +%Y%m%dT%H%M%SZ)"
install -d -m 0755 "$web_release"
rsync -a --chmod=D755,F644 apps/web-antdv-next/dist/ "$web_release/"
ln -sfn "$web_release" /var/www/datahub/current
```

向单位运维申请匹配 `ADMIN_ORIGIN` 的完整链 PEM 和未加密服务端私钥 PEM。通过受控渠道上传到服务器后运行下列命令。Nginx 的站点证书用于浏览器，和内部 RPC 的证书各自管理。此配置适合专用域名，保留路径前缀，支持网关的两个 WebSocket 路径；基础设施管理页通过管理网访问。

```bash
. /etc/datahub/platform.env
domain=${ADMIN_ORIGIN#https://}
read -rp '证书链 PEM 在服务器上的绝对路径：' chain_file
read -rp '私钥 PEM 在服务器上的绝对路径：' key_file
openssl x509 -noout -checkhost "$domain" -in "$chain_file"
install -d -m 0700 /etc/nginx/datahub-tls
install -m 0644 "$chain_file" /etc/nginx/datahub-tls/fullchain.pem
install -m 0600 "$key_file" /etc/nginx/datahub-tls/privkey.pem
cat > /etc/nginx/conf.d/datahub.conf <<'NGINX'
map $http_upgrade $datahub_connection { default upgrade; '' close; }
server {
    listen 443 ssl;
    server_name DATAHUB_DOMAIN;
    ssl_certificate     /etc/nginx/datahub-tls/fullchain.pem;
    ssl_certificate_key /etc/nginx/datahub-tls/privkey.pem;
    root /var/www/datahub/current;
    index index.html;
    client_max_body_size 110m;

    location ~ ^/(admin-api/|app-api/|infra/ws(?:/|$)|dataforge/ws(?:/|$)) {
        proxy_pass http://127.0.0.1:48083;
        proxy_http_version 1.1;
        proxy_set_header Host $host;
        proxy_set_header X-Forwarded-Proto $scheme;
        proxy_set_header X-Forwarded-For $remote_addr;
        proxy_set_header Upgrade $http_upgrade;
        proxy_set_header Connection $datahub_connection;
        proxy_set_header login-user "";
        proxy_set_header data-permission-enable "";
        proxy_set_header tenant-id "";
        proxy_set_header visit-tenant-id "";
        proxy_read_timeout 300s;
    }
    location ^~ /rpc-api/   { return 404; }
    location ^~ /actuator/  { return 404; }
    location = /index.html  { add_header Cache-Control "no-cache"; }
    location /              { try_files $uri $uri/ /index.html; }
}
NGINX
sed -i "s/DATAHUB_DOMAIN/$domain/" /etc/nginx/conf.d/datahub.conf
nginx -t
systemctl enable --now nginx
systemctl reload nginx
curl --resolve "$domain:443:127.0.0.1" -fsSI "$ADMIN_ORIGIN/"
```

预期返回 200。内部 CA 签发时，测试机先安装组织的根证书或给 curl 传 `--cacert /路径/组织CA.pem`。按[首次登录步骤](platform-config.md)处理管理员密码、演示账号及外部文件存储，打开刚设置的 HTTPS 域名，登录后检查菜单并实际尝试保存、查询和上传。浏览器开发者工具的「网络」页应显示接口路径 `/admin-api/…`，对应 HTTP 状态和业务响应 `code` 均成功。

按照 [Doris 接入与验收](doris.md) 将四个层库在数据中台逐一登记，绑定填报 ODS 连接，完成两行 Stream Load 与 SQL 对账。继续第 11 节进行 DS 业务验收。

## 11. 部署 DS、任务插件和对应扩展

按 [DS 手册第 1 节](dolphinscheduler.md#1-linux-原生安装) 部署 DS 3.4.2、元数据库、注册中心和 Worker，分发原生 DB Switch SPI JAR 和 Java 25 Runner。在 DS「安全中心」配置 Worker 分组、执行租户和环境，将项目、环境与数据库的生产 ID 登记到 DataForge。按该手册第 4 节跑通一次原生 DBSWITCH。

继续完成 [DataX 原生 DATAX 节点部署与 PostgreSQL → PostgreSQL 验收](dolphinscheduler.md#51-让同一套-ds-执行-datax-手动追加) 和 [受管 DataX 写入 Doris 验收](dolphinscheduler.md#52-将数据写入本项目-doris-数仓)。后一条链路由 DS 的受管 Shell 节点启动 DataX。三项都要保留实例 ID、执行 Worker、节点日志、源表与目标表数值对账结果。

| 还要启用的能力 | 运维需配置的服务及验收 |
| --- | --- |
| 平台业务定时任务 | 默认部署关闭 XXL-Job。要运行到期处理、业务扫描、对账等后台作业，完成 [XXL-Job 和执行器安装步骤](platform-config.md)，配置调度中心、其数据库、执行器地址、令牌与作业。按实际启用功能选择 JobHandler，核对一次触发的调度结果和执行结果。[仓库作业清单](../jobs/xxl-job-tasks.md) |
| 文件入库、报表附件 | 在「基础设施 → 文件配置」创建可供生产使用的主配置，按存储类型准备数据库或对象存储桶、访问权限与真实域名，上传、下载一个样例验证。备份对应介质 |
| SeaTunnel / Spark / Flink、其他消息连接器 | 选择对应任务前准备引擎、运行账号、所选连接器、外部集群及 JDBC 驱动。按实际目标验收一份小作业。[SeaTunnel 说明](../../deploy/dolphinscheduler-local/FULL_SYNC_SEATUNNEL.md) · [其他 Worker 环境](../../deploy/dolphinscheduler-local/README.md) |
| 文件在线预览、外部设计器 | 在运维可达的后端部署对应服务，在 Nginx 或独立域名接入 HTTPS，配置前端编译变量，重新构建和测试。文档预览还需验证后端拉取文件权限 |

## 12. 日志、排错、备份与回退

以下常用诊断在服务器执行，均只读。

```bash
systemctl --failed
systemctl list-units 'datahub@*' 'datahub-nacos*'
journalctl -u datahub@dataforge -n 100 --no-pager
journalctl -u datahub@gateway --since '10 minutes ago' --no-pager
journalctl -u datahub-nacos -n 60 --no-pager
tail -n 40 /opt/datahub/nacos/logs/startup.log
ss -lnt
nginx -t
curl -fsS --cacert /etc/datahub/config/rpc-ca.crt https://127.0.0.1:50024/actuator/health
curl -fsS http://127.0.0.1:48083/actuator/health
```

| 现象 | 从哪里查 |
| --- | --- |
| Maven 提示不支持 release 25 / pnpm 拒绝安装 | `mvn --version` 看当前 Java，`node -v` 和 `pnpm -v` 对照根 manifest。在后端根目录运行 Maven，在前端根目录运行 pnpm |
| 页面出现、登录请求却访问 127.0.0.1:48080 | 检查本次发布的 `dist/_app-config*.js` 里 API 地址及浏览器实际加载的版本，重建 main app，再检查 Nginx 的 current 链接 |
| 登录报验证码错误 / 权限菜单异常 | 对齐前后端验证码与租户开关，核对 system-server 日志、Redis 连通性和初始化的菜单数据。用普通授权账号再次登录 |
| 页面接口 502 / 503 / JVM 报 PKIX | 先查本机网关、Nacos 服务实例，再按 HTTP/HTTPS 分别测后端健康状态和证书 SAN、信任库、文件权限。系统与建模也用 HTTPS |
| 数据库连通却提示 relation 不存在 | 检查 JDBC 的平台数据库名、当前 schema 及用户权限，从首装日志第一处 ERROR 入手。不要把数据源业务库当作平台元数据库 |
| DS 停在等待或 Worker 找不到插件 | 查 Master/Worker 是否在线、环境是否绑定该组、JAR 是否分发、是否重启加载、执行租户能否运行 Runner 并访问所选数据库，见 DS 手册 |
| 单机资源紧张，Java 被系统终止 | `journalctl -k --since today` 查 OOM；分别统计编译与运行内存、减小并行任务、调整各服务堆或将重型引擎独立部署 |

**备份与恢复**。在首次验收后和每次升级前执行数据库逻辑备份及校验。文件会写入 root 私有目录。另备份 `/etc/datahub` 内的凭据和私钥、Nginx 证书、Nacos 嵌入数据库（停服维护窗口或一致性快照）、Redis 持久化、DS 元数据库及 Worker 绑定、业务文件存储、实际制品和哈希。将加密备份复制到另一存储位置并做隔离恢复演练。

```bash
. /etc/datahub/platform.env
backup=/var/backups/datahub/platform-$(date -u +%Y%m%dT%H%M%SZ).dump
(umask 077; PGPASSWORD="$DB_PASSWORD" pg_dump -Fc -h "$DB_HOST" -U "$DB_USER" -d "$DB_NAME" -f "$backup")
pg_restore --list "$backup" | sed -n '1,25p'
sha256sum "$backup" > "$backup.sha256"
```

升级时保留上一版应用 JAR、前端 release 目录与对应配置，将新制品部署至独立目录，先在预发布验证迁移和 DS 插件。回退页面可将 `/var/www/datahub/current` 指回上一版。后端逐个切换同批次 JAR 并重启、复查健康。若版本跨越不向后兼容的数据库迁移，先停写，按已演练的恢复方案还原配套数据库、作业与配置，再恢复业务入口。
