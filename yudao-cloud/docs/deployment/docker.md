# 数据中台部署手册 · Docker 容器版

本篇用一台 Ubuntu Server 24.04 和 Docker Compose 部署管理网页、网关、八个后端、PostgreSQL、Redis、Nacos、Kafka、Doris 数仓，以及整库同步使用的 DolphinScheduler、DataX 和 DB Switch。依次完成第 1 至 9 节。第 7 节会接入单独的 DS Compose 项目。

采用单机持久化部署，机器故障会影响同机服务。要求节点自动切换的生产环境应接入已运维的集群及备份系统。单机验收容量起点可按 16 核、64 GiB 内存和至少 200 GiB 可用磁盘估算，其中 Doris 单独预留 FE 8 GiB、BE 16 GiB，并为业务数据预留单独空间，最终按数据量和 Worker 并发实测扩容。建议首次验收期间在上游安全组只允许管理员 IP 访问 443。Docker 端口发布会与宿主机防火墙规则交互。[Docker 官方说明](https://docs.docker.com/engine/install/ubuntu/)

## 1. 准备机器和发布源码

准备一个解析到服务器的 HTTPS 域名、它的完整证书链与私钥、可 SSH 登录且有 sudo 权限的 Linux 账号，以及包含本次发布的前后端代码。以下服务端命令均在这台服务器的同一个 **root Bash** 里执行。尖括号、示例域名均不应出现在真正的配置中。先打开终端：

```bash
sudo -i
bash
set -euo pipefail
uname -m
df -h / /var
free -h
install -d -m 0755 /opt/datahub/src /var/lib/datahub
install -d -m 0700 /opt/datahub/docker /etc/datahub /etc/datahub/https
```

将发布包放到服务器，最终要存在这两个路径。可在有源码的电脑上执行下段，先按提示输入服务器 SSH 地址。先进入并排放有两个源码目录的父目录，确认业务代码已在要发布的提交中。下方脚本打包 Git 业务源码和当前工作区的部署手册与模板。运行时连接文件和密钥在目标机器生成。如果已经从发布流水线收到源码包，可直接上传。

```bash
read -rp 'SSH 地址（如 ops@10.0.0.8）: ' DEST
set -euo pipefail
release_dir=$(mktemp -d)
bash yudao-cloud/docs/deployment/pack-source.sh "$PWD" "$release_dir/datahub-src.tar.gz"
scp "$release_dir/datahub-src.tar.gz" "$DEST:~/datahub-src.tar.gz"
```

回到服务器 root Bash，输入上传文件的绝对路径，也可直接使用 CI 签出的干净发布源码，跳过解压。

```bash
read -rp '服务器源代码压缩包绝对路径: ' ARCHIVE
test -s "$ARCHIVE"
test ! -e /opt/datahub/src/yudao-cloud
tar -xzf "$ARCHIVE" -C /opt/datahub/src
test -s /opt/datahub/src/yudao-cloud/pom.xml
test -s /opt/datahub/src/yudao-ui-admin-vben/pnpm-lock.yaml
test -s /opt/datahub/src/yudao-cloud/docs/deployment/docker/compose.yaml
```

## 2. 安装 Docker 和工具

适用于干净的 Ubuntu 24.04。已有 Docker Engine 和 Compose v2 的主机可先运行末尾三条检查命令。宿主的 headless JRE 提供证书工具 keytool，业务 Java 由容器提供。[Docker 安装源](https://docs.docker.com/engine/install/ubuntu/)

```bash
apt-get update
apt-get install -y ca-certificates curl openssl jq python3 default-jre-headless
install -d -m 0755 /etc/apt/keyrings
curl -fsSL https://download.docker.com/linux/ubuntu/gpg -o /etc/apt/keyrings/docker.asc
chmod 0644 /etc/apt/keyrings/docker.asc
. /etc/os-release
cat >/etc/apt/sources.list.d/docker.sources <<EOF
Types: deb
URIs: https://download.docker.com/linux/ubuntu
Suites: ${UBUNTU_CODENAME:-$VERSION_CODENAME}
Components: stable
Architectures: $(dpkg --print-architecture)
Signed-By: /etc/apt/keyrings/docker.asc
EOF
apt-get update
apt-get install -y docker-ce docker-ce-cli containerd.io docker-buildx-plugin docker-compose-plugin
systemctl enable --now docker
docker version
docker compose version
docker run --rm hello-world
```

## 3. 生成配置、创建网络

外部输入是域名和证书。下面为**全新安装**生成随机密码，只执行一次。已有平台数据库必须沿用原凭据，特别是数据源加密密钥 `MP_KEY`，切换密钥前应有数据迁移方案。命令使用 root 私有文件存放这些值。

```bash
cd /opt/datahub/docker
test ! -e /etc/datahub/platform.env && test ! -e compose.env || { echo '已有部署配置，请沿用现有文件'; exit 1; }
read -rp '管理端域名（只输入 DNS 名称，例如 hub.example.cn）: ' DOMAIN
[[ "$DOMAIN" =~ ^[a-zA-Z0-9.-]+$ ]]
read -rp 'TLS 完整证书链文件的绝对路径: ' CERT_SOURCE
read -rp 'TLS 私钥文件的绝对路径: ' KEY_SOURCE
openssl x509 -in "$CERT_SOURCE" -noout -checkhost "$DOMAIN"
test "$(openssl x509 -in "$CERT_SOURCE" -pubkey -noout)" = "$(openssl pkey -in "$KEY_SOURCE" -pubout)"
install -m 0644 "$CERT_SOURCE" /etc/datahub/https/fullchain.pem
install -m 0600 "$KEY_SOURCE" /etc/datahub/https/privkey.pem
umask 077
cat > /etc/datahub/platform.env <<EOF
DB_HOST=postgres
DB_PORT=5432
DB_NAME=datahub
DB_USER=datahub
DB_PASSWORD=$(openssl rand -hex 24)
REDIS_HOST=redis
REDIS_PORT=6379
REDIS_PASSWORD=$(openssl rand -hex 24)
NACOS_ADDR=nacos:8848
NACOS_USER=datahub_runtime
NACOS_PASSWORD=$(openssl rand -hex 24)
MP_KEY=$(openssl rand -hex 8)
ADMIN_ORIGIN=https://$DOMAIN
EOF
cat > compose.env <<EOF
RELEASE_TAG=$(date -u +%Y%m%d-%H%M%S)
POSTGRES_ADMIN_PASSWORD=$(openssl rand -hex 24)
NACOS_ADMIN_PASSWORD=$(openssl rand -hex 24)
NACOS_IDENTITY_KEY=serverIdentity$(openssl rand -hex 4)
NACOS_IDENTITY_VALUE=$(openssl rand -hex 24)
NACOS_AUTH_TOKEN=$(openssl rand -base64 48)
EOF
umask 022
install -m 0644 /opt/datahub/src/yudao-cloud/docs/deployment/docker/compose.yaml .
cat >/usr/local/sbin/datahub-compose <<'EOF'
#!/bin/sh
exec docker compose --env-file /opt/datahub/docker/compose.env -f /opt/datahub/docker/compose.yaml "$@"
EOF
chmod 0755 /usr/local/sbin/datahub-compose
for s in system infra bpm dataforge modeling governance supply asset gateway; do
  install -d -o 10001 -g 10001 -m 0750 "/var/lib/datahub/$s"
done
ip route
docker network ls
```

本方案保留 `172.30.75.0/24`。确认与机房、VPN 及已有 Docker 网络的路由无重叠后执行。IP 自动分配仅使用上半段，七个 HTTPS 微服务的固定地址留给证书校验。若改网段，同时改本机 Compose 的 `ipv4_address` 和共用配置工具的证书地址，再创建网络。两套 Compose 共用 `datahub` 网络。仅受信的项目容器加入这张网。

```bash
if ! docker network inspect datahub >/dev/null 2>&1; then
  docker network create --driver bridge --subnet 172.30.75.0/24 --ip-range 172.30.75.128/25 datahub
fi
docker network inspect datahub --format '{{json .IPAM.Config}}'
datahub-compose config --quiet
```

## 4. 启动 PostgreSQL、Redis、Nacos，初始化平台库

Redis 持久化开启 AOF，密码配置文件仅供容器 Redis 组和管理员读取。PostgreSQL 与 Redis 使用内部服务名。Nacos 控制台 `18880` 和管理 API `18848` 只绑定宿主机回环。Java 容器使用 `nacos:8848` 并通过 `9848` 通信。[Nacos 3.1 容器说明](https://nacos.io/en/docs/v3.1/quickstart/quick-start-docker/)

```bash
cd /opt/datahub/docker
. /etc/datahub/platform.env
. ./compose.env
redis_gid=$(docker run --rm redis:7.4-bookworm id -g redis)
install -m 0640 -o root -g "$redis_gid" /dev/null redis.conf
printf 'bind 0.0.0.0\nprotected-mode yes\nappendonly yes\ndir /data\nrequirepass %s\n' "$REDIS_PASSWORD" >redis.conf
datahub-compose up -d postgres redis nacos
datahub-compose ps
for i in {1..60}; do
  if datahub-compose exec -T postgres pg_isready -q -h 127.0.0.1 -U postgres -d datahub; then break; fi
  sleep 2
done
datahub-compose exec -T postgres pg_isready -h 127.0.0.1 -U postgres -d datahub
datahub-compose exec -T -e REDISCLI_AUTH="$REDIS_PASSWORD" redis redis-cli ping
curl --retry 40 --retry-all-errors --retry-delay 2 -fsS --max-time 5 http://127.0.0.1:18880/index.html -o /dev/null
```

Redis 应返回 `PONG`。首次在全新 Nacos 上设置管理员密码。控制台注册单独的 `datahub_runtime` 用户，赋予 public 命名空间内注册发现、读取配置所需的权限。可在管理电脑运行 `ssh -N -L 18880:127.0.0.1:18880 登录名@服务器`，用浏览器打开 `http://127.0.0.1:18880/index.html`。在管理员的私有终端查看 `/opt/datahub/docker/compose.env` 中的 `NACOS_ADMIN_PASSWORD` 和 `/etc/datahub/platform.env` 中的 `NACOS_PASSWORD`。使用前者登录，进入「权限控制」，用后者创建该运行用户，添加角色并关联用户，在权限管理里给该角色授予 public 命名空间读写权限。执行最后一个登录检查确认密码生效。[Nacos 鉴权说明](https://nacos.io/en/docs/v3.1/manual/admin/auth/)

```bash
printf '%s' "$NACOS_ADMIN_PASSWORD" | curl -fsS -X POST \
  --data-urlencode 'password@-' http://127.0.0.1:18848/nacos/v3/auth/user/admin | jq -e '.code == 0'
```

```bash
printf '%s' "$NACOS_PASSWORD" | curl -fsS -X POST --data-urlencode "username=$NACOS_USER" \
  --data-urlencode 'password@-' http://127.0.0.1:18848/nacos/v3/auth/user/login \
  | jq -e '(.accessToken // .data.accessToken) | type == "string" and length > 0'
```

**SQL 执行顺序。** 平台新库只导入发布包内 `yudao-cloud/sql/postgresql/datahub-center.sql` 一次，内含系统、业务、菜单及已并入的迁移。PostgreSQL 的 `postgres` 是初始化管理员，应用使用 `datahub`。命令先验证库中没有平台 schema，再以业务库所有者导入，日志仅 root 可读。DS 元数据库在第 7 节独立初始化。已有平台库只从已验收版本后按编号升级，请跳过以下整个代码块；中途失败请保留日志定位首个错误，再在新的空数据库或恢复的快照上重试。

```bash
cd /opt/datahub/docker
. /etc/datahub/platform.env
BASE=/opt/datahub/src/yudao-cloud/sql/postgresql/datahub-center.sql
head -1 "$BASE"
test "$(datahub-compose exec -T postgres psql -X -At -U postgres -d datahub -c "SELECT count(*) FROM pg_namespace WHERE nspname='datahub-center'")" = 0
datahub-compose exec -T -e APP_PASS="$DB_PASSWORD" postgres psql -X -v ON_ERROR_STOP=1 -U postgres -d datahub <<'SQL'
\getenv app_pass APP_PASS
SELECT format('CREATE ROLE datahub LOGIN NOSUPERUSER PASSWORD %L', :'app_pass') WHERE NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname='datahub') \gexec
ALTER DATABASE datahub OWNER TO datahub;
SQL
umask 077
if ! datahub-compose exec -T -e PGPASSWORD="$DB_PASSWORD" postgres \
  psql -X -h 127.0.0.1 -v ON_ERROR_STOP=1 -U datahub -d datahub \
  <"$BASE" >baseline-install.log 2>&1; then
  tail -20 baseline-install.log
  exit 1
fi
umask 022
datahub-compose exec -T postgres psql -X -U postgres -d datahub -c \
  "SELECT extname FROM pg_extension WHERE extname IN ('pg_trgm','btree_gist');"
datahub-compose exec -T postgres psql -X -U postgres -d datahub -c \
  "SELECT count(*) AS platform_tables FROM information_schema.tables WHERE table_schema='datahub-center' AND table_type='BASE TABLE';"
```

基线标题为 `0317` 的发布快照，验收参照值为两项扩展、390 张平台表。后续版本请按对应基线核对。

### 安装 Kafka

执行 [Kafka Docker 部署](kafka-docker.md)，在 KRaft 模式启动认证的消息服务，把验收消息用应用账户写入并从另一客户端读回。当前部署中 Kafka 是平台消息接入组件；整库同步详情里的执行状态与节点日志由 DataForge 读取 DS 接口，两条链路分别验收。

### 安装项目必需的 Doris 数仓

接着执行 [Doris Docker 安装](doris-docker.md) 第 1–4 节，创建 FE、BE、四个物理库和独立写入账号。用同一张 `datahub` 网络验收 FE 向 BE 重定向后的两行实际导入，再回来配置平台。等第 8 节服务启动后，完成四条数据中台连接绑定及真实 Worker 网络检查。若已有符合当前项目版本要求的企业 Doris 集群，直接走[数仓接入与核验](doris.md)。平台 PostgreSQL 仍需部署。

## 5. 生成生产配置和内部证书

在服务器执行以下首次生成命令。它与[共用手册](platform-config.md)第 2 节的 Docker 命令相同，已执行过该步骤时直接核对生成文件。

```bash
cd /opt/datahub/src/yudao-cloud
python3 docs/deployment/prepare-platform.py docker --group 10001
test -s /etc/datahub/config/application-prod.properties
test -s /etc/datahub/config/platform-trust.p12
test -s /etc/datahub/config/rpc-ca.crt
for s in system infra bpm dataforge modeling governance supply asset gateway; do
  test -s "/etc/datahub/services/$s/application-prod.properties"
done
```

用 [Kafka 接入步骤](kafka-docker.md#4-在数据中台登记-kafka核对具体功能)将新建 Kafka 的 CA 加入已生成的 JVM 信任库。然后执行[共用手册第 3 节](platform-config.md#3-初始化管理员和文件配置)的 Docker 分支，处理首次登录和基线账号。

应用镜像以 `10001:10001` 运行。Compose 将公共配置和每个服务自己的配置、证书目录分别只读挂载，业务日志及该 JVM 的用户目录写到宿主机 `/var/lib/datahub/<服务名>`。应用在 Nacos 使用 public 命名空间及 `DEFAULT_GROUP`。首次部署使用文件配置，可先保持对应 Nacos Data ID 为空。

## 6. 构建后端、前端，并封装镜像

从这里开始只需要 Docker 拉取 JDK/Maven 和 Node 镜像。后端项目使用 Java 25。列出的构建目标包括网关、八个服务和 DB Switch Runner。构建缓存使用 Docker 命名卷，产物写入服务器发布源码的 `target`。构建机需可达 Maven Central、项目 POM 声明的仓库及前端包仓库。

```bash
cd /opt/datahub/docker
. ./compose.env
BACK=/opt/datahub/src/yudao-cloud
FRONT=/opt/datahub/src/yudao-ui-admin-vben
TPL="$BACK/docs/deployment/docker"
BUILD_DIR="/opt/datahub/docker/build/$RELEASE_TAG"
install -d "$BUILD_DIR"
modules=':yudao-gateway,:yudao-dbswitch-runner'
for s in system infra bpm dataforge modeling governance supply asset; do
  modules="$modules,:yudao-module-$s-server"
done
docker run --rm -v "$BACK:/src" -v datahub-m2:/root/.m2 -w /src \
  maven:3-eclipse-temurin-25-noble mvn -B -ntp -pl "$modules" -am clean package -DskipTests
for s in gateway system infra bpm dataforge modeling governance supply asset; do
  if [[ "$s" == gateway ]]; then
    jar="$BACK/yudao-gateway/target/yudao-gateway.jar"
  else
    jar="$BACK/yudao-module-$s/yudao-module-$s-server/target/yudao-module-$s-server.jar"
  fi
  test -s "$jar"
  install -d "$BUILD_DIR/$s"
  install -m 0644 "$jar" "$BUILD_DIR/$s/app.jar"
  docker build --build-arg DATAHUB_SERVICE="$s" -f "$TPL/Service.Dockerfile" \
    -t "datahub/$s:$RELEASE_TAG" "$BUILD_DIR/$s"
done
ls -lh "$BACK"/yudao-framework/yudao-dbswitch/yudao-dbswitch-runner/target/*-worker.jar
```

构建管理端时，`VITE_BASE_URL` 是浏览器实际可访问的 HTTPS 域名，`/admin-api` 是同源代理路径。覆盖文件挂进构建容器并参与 Turbo 缓存的输入，避免编译出指向浏览器自身 `127.0.0.1` 的产物。组件的验证码开关与共用生产配置保持一致。可选文档预览服务部署后，把 `VITE_KK_FILE_VIEW_URL` 换为浏览器可达且由证书覆盖的实际预览地址，再构建管理端。

```bash
. /etc/datahub/platform.env
cat >"$BUILD_DIR/frontend.env" <<EOF
VITE_BASE_URL=$ADMIN_ORIGIN
VITE_GLOB_API_URL=/admin-api
VITE_APP_TENANT_ENABLE=false
VITE_APP_CAPTCHA_ENABLE=true
VITE_APP_API_ENCRYPT_ENABLE=false
VITE_APP_STORE_SECURE_KEY=$(openssl rand -hex 16)
VITE_APP_DEFAULT_USERNAME=
VITE_APP_DEFAULT_PASSWORD=
VITE_KK_FILE_VIEW_URL=$ADMIN_ORIGIN/preview
EOF
node_tag=$(cat "$FRONT/.node-version")
docker run --rm -v "$FRONT:/src" -v "$BUILD_DIR/frontend.env:/src/apps/web-antdv-next/.env.production.local:ro" \
  -v datahub-pnpm:/pnpm-store -w /src -e CI=true -e NODE_OPTIONS=--max-old-space-size=8192 \
  "node:${node_tag}-bookworm" bash -euc '
    spec=$(node -p "require(\"./package.json\").packageManager")
    npm install -g --prefix /tmp/datahub-pnpm "$spec"
    export PATH="/tmp/datahub-pnpm/bin:$PATH"
    pnpm install --frozen-lockfile --store-dir=/pnpm-store
    pnpm run build:antdv-next
  '
test -s "$FRONT/apps/web-antdv-next/dist/index.html"
grep -lF '/admin-api' "$FRONT"/apps/web-antdv-next/dist/_app-config-*.js >/dev/null
install -d "$BUILD_DIR/web"
cp -a "$FRONT/apps/web-antdv-next/dist" "$BUILD_DIR/web/"
install -m 0644 "$TPL/default.conf" "$BUILD_DIR/web/default.conf"
docker build -f "$TPL/Web.Dockerfile" -t "datahub/web:$RELEASE_TAG" "$BUILD_DIR/web"
docker images --filter "reference=datahub/*:$RELEASE_TAG"
```

预计有九个 Java 镜像、一个 Web 镜像、单独的 Runner JAR。进入生产发布前，将通过验收的镜像推至单位私有镜像仓或用 `docker save` 备份，在其他机器复用同一批制品；同时记录第三方镜像 digest。

## 7. 部署 DS、DataX 和 DB Switch 插件

执行[DS 与插件部署手册](dolphinscheduler.md)的 Docker 部分。DS 与平台分开维护元数据库，DS API 和执行 Worker 接入第 3 节的 `datahub` 网络。DataForge 到 DS 的地址是 `http://ds-api:12345/dolphinscheduler`。Worker 配置的 JDBC 地址必须从 **Worker 容器**能连通，业务数据库 ID 要与平台新增的数据源一致。

按该手册装好 DS 3.4.2、部署插件 JAR、安装 Runner 和匹配架构的 Java 25、创建 DS 项目、执行租户、令牌、Worker 分组及环境，将本次环境编号和有权限的连接 ID 登记到 DataForge。待平台启动并能创建数据源后，完成依赖真实 ID 的绑定，并重新加载 DataForge 配置。

按同一 [DS 手册第 5 节](dolphinscheduler.md) 安装 **DataX 202308**、运行所需的 Java 8、Python 3、源库 Reader 和目标 Writer。在 Worker 只读挂载 DataX 发行包，为 Doris 安装并验证 `doriswriter` 与项目要求的受管入口，配置 FE 地址、数据库 ID 及专用分组。

## 8. 启动并验收

先启动基础服务，再启业务与网关。启动命令返回表示容器已创建。逐个检查 `/actuator/health`，等到九个服务均为 `UP`。以下探针在 `datahub` 私网使用服务 DNS，经内部 CA 验证证书。初次建 Flowable 表、加载缓存或设备较慢时需要等待，失败可以修复原因后只重跑探针。

```bash
datahub-compose up -d system infra
datahub-compose up -d bpm dataforge modeling governance supply asset gateway
datahub-compose ps
docker pull curlimages/curl:8.12.1
for pair in system:48081 infra:49082 bpm:48183 dataforge:50024 modeling:50014 governance:50004 supply:50001 asset:50003 gateway:48083; do
  s=${pair%:*}
  scheme=https
  case "$s" in bpm|gateway) scheme=http;; esac
  echo "检查 $s"
  docker run --rm --network datahub --user 0:0 \
    -v /etc/datahub/config/rpc-ca.crt:/rpc-ca.crt:ro curlimages/curl:8.12.1 \
    --cacert /rpc-ca.crt --retry 45 --retry-all-errors --retry-delay 3 --max-time 5 \
    -fsS "$scheme://$pair/actuator/health" | jq -er '.status | select(.=="UP")'
done
datahub-compose up -d web
datahub-compose exec -T web nginx -t
. /etc/datahub/platform.env
curl --fail --head "$ADMIN_ORIGIN/"
```

在浏览器打开 `ADMIN_ORIGIN`，用第 5 节设置的管理员账号登录。核对菜单、数据源列表及一个需要跨服务读取的详情页。在「数据开发 → 整库同步」新增任务（执行引擎固定为 SeaTunnel Zeta，Worker 按 [SeaTunnel 整库同步部署说明](../../deploy/dolphinscheduler-local/FULL_SYNC_SEATUNNEL.md) 准备），以一张已知行数的源表和一张空目标表手动运行；在 DS 查看同一次工作流实例、Worker、每张表节点日志，并到目标库对照结果。这些检查完成后再放开用户访问。数仓连接按 [Doris 容器验收](doris-docker.md) 核对，业务与 Worker 使用 `doris-fe:9030`，导入走 `doris-fe:8030` 并访问 BE 的 `8040`。再新增一项 **DataX** 同步验收，PostgreSQL 到 PostgreSQL 检查 DS 原生 `DATAX` 节点；DataX 写入 ODS 的 Doris 路径由 DS 的受管 `SHELL` 节点调用真正的 DataX，在实例日志和目标库核对实际写入行数。启用 SeaTunnel 或其他扩展时按 DS 手册配置其 Worker 和连接插件。XXL-Job 负责平台业务定时处理器，详见下一节。

## 9. XXL-Job、维护与排障

元数据定时采集、业务状态对账等 `@XxlJob` 处理器需要 XXL-Job Admin 2.4.0，与 DS 使用独立的调度中心。按[共用配置手册](platform-config.md)的 XXL-Job 段部署对应的 MySQL、Admin 和执行器，验证一次手动执行后再开启周期调度。[执行器名、处理器名与 Cron 表](../jobs/xxl-job-tasks.md)

| 现象 | 检查命令和处理 |
| --- | --- |
| 管理端空白或仍请求本机 | 浏览器 Network 查看 `_app-config-*.js` 和 API 域名，核对第 6 节构建输入、重新构建并发布 web 镜像，清缓存 |
| 网关 502 或服务发现失败 | `datahub-compose logs --tail=120 gateway system nacos`，在 Nacos 控制台 public → 服务管理核对服务名与实例 IP。检查 `DB_HOST`、`NACOS_ADDR` 等容器地址 |
| Java 报 PKIX、主机名或握手错误 | `docker network inspect datahub` 对比固定 IP、服务 DNS、证书 SAN、客户端证书、系统时间及挂载文件权限；核对配置后重建相应容器 |
| 平台库关系不存在 | `datahub-compose exec -T postgres psql -U postgres -d datahub -c '\dn'`，检查生产 JDBC 使用 `currentSchema=datahub-center`，并查 `/opt/datahub/docker/baseline-install.log` 首个错误 |
| DS 任务等待或插件找不到 | 在 DS 查看工作流对应的 Worker 分组与节点类型。核对 Worker 注册、插件制品、Runner/JDK 路径，确认 Worker 容器能访问两端业务库 |
| 执行容器突然退出 | `datahub-compose ps -a`，`docker stats --no-stream`，`journalctl -u docker --since '-15 minutes'`，核对内存、磁盘和占用；通过 `datahub-compose logs --tail=150 服务短名` 看首个异常 |
| 修改了 env 文件、应用配置或证书 | 更新后用 `datahub-compose up -d --force-recreate dataforge` 等命令重建相应服务；变更 Nginx 证书后执行 `datahub-compose exec -T web nginx -t` 再执行 `datahub-compose exec -T web nginx -s reload` |

备份示例在服务器执行，文件仅 root 可读。另行加密异机备份 `/etc/datahub`、`/opt/datahub/docker/compose.env`、证书签发材料、`/var/lib/datahub`、文件存储、Nacos、Redis、DS 和 XXL-Job 的持久卷。对运行中的数据库优先用其原生备份接口，需要冷备数据卷时先停止写入并按组件文档操作。

```bash
umask 077
install -d -m 0700 /var/backups/datahub
backup=/var/backups/datahub/platform-$(date -u +%Y%m%d-%H%M%S).dump
datahub-compose exec -T postgres pg_dump -U postgres -d datahub -Fc >"$backup"
datahub-compose exec -T postgres pg_restore -l <"$backup" >/dev/null
sha256sum "$backup" >"$backup.sha256"
```

升级时保留上一批镜像标签、配置和数据库快照，先在恢复出的独立数据库验收对应编号的迁移，再换新镜像标签并 `datahub-compose up -d`。回退应用前确认旧版本兼容当前库结构。日常临时停机使用 `datahub-compose stop`，恢复已创建的容器用 `datahub-compose start`。`down -v` 会连同命名卷中的数据库、缓存和 Nacos 数据一起删除。
