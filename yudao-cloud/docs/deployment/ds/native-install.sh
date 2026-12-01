#!/usr/bin/env bash
# 在一台新的 Ubuntu 24.04 主机部署独立角色的 DS 3.4.2，使用现有本机 PostgreSQL。
set -euo pipefail
[[ $(id -u) == 0 ]] || { echo '请用 sudo bash 运行此脚本'; exit 1; }
script_dir=$(cd "$(dirname "$0")" && pwd)
backend=$(cd "$script_dir/../../.." && pwd)
ds=/opt/dolphinscheduler
state=/etc/datahub-ds
install_base=/opt/datahub/ds-software
runner_dir="$backend/yudao-framework/yudao-dbswitch/yudao-dbswitch-runner/target"
shopt -s nullglob
runners=("$runner_dir"/*-worker.jar)
[[ ${#runners[@]} == 1 ]] || { echo '请先在 Linux 主手册中构建唯一的 *-worker.jar'; exit 1; }
[[ -x /opt/datahub/jdk25/bin/java ]] || { echo '请先安装平台 JDK 25'; exit 1; }
for path in "$ds" "$state" "$install_base" /opt/datahub/dbswitch /etc/systemd/system/datahub-ds@.service /etc/systemd/system/datahub-zookeeper.service /tmp/dolphinscheduler /var/lib/datahub-ds-work; do
  [[ ! -e $path ]] || { echo "路径已存在，请按手册升级或从失败阶段恢复：$path"; exit 1; }
done
for port in 2181 12345 1234 1235 5678 5679 50052 50053; do
  [[ -z $(ss -H -ltn "sport = :$port") ]] || { echo "已有程序监听端口 $port"; exit 1; }
done
for name in dssvc dhsync dszk; do
  if getent passwd "$name" >/dev/null || getent group "$name" >/dev/null; then echo "账号名称已占用：$name"; exit 1; fi
done
[[ -z $(runuser -u postgres -- psql -XAt -v ON_ERROR_STOP=1 -d postgres -c "SELECT rolname FROM pg_roles WHERE rolname='dsmeta'") ]]
[[ -z $(runuser -u postgres -- psql -XAt -v ON_ERROR_STOP=1 -d postgres -c "SELECT datname FROM pg_database WHERE datname='dolphinscheduler'") ]]
apt-get update
apt-get install -y ca-certificates curl jq psmisc sudo openssl netcat-openbsd
case $(uname -m) in x86_64) arch=x64;; aarch64) arch=aarch64;; *) echo '本示例支持 x86_64 / aarch64'; exit 1;; esac
stage=$(mktemp -d)
trap 'rm -rf -- "$stage"' EXIT
cd "$stage"
fetch_apache() {
  local base=$1 artifact=$2 sum
  curl -fLSs --retry 3 "$base/$artifact" -o "$artifact"
  sum=$(curl -fLSs --retry 3 "$base/$artifact.sha512" | grep -Eo '[[:xdigit:]]{128}' | head -1)
  printf '%s  %s\n' "$sum" "$artifact" | sha512sum -c -
}
fetch_apache https://archive.apache.org/dist/dolphinscheduler/3.4.2 apache-dolphinscheduler-3.4.2-bin.tar.gz
fetch_apache https://archive.apache.org/dist/zookeeper/zookeeper-3.9.3 apache-zookeeper-3.9.3-bin.tar.gz
curl -fLSs --retry 3 "https://api.adoptium.net/v3/assets/latest/8/hotspot?architecture=$arch&image_type=jdk&os=linux" -o jdk.json
url=$(jq -er '.[0].binary.package.link' jdk.json)
sum=$(jq -er '.[0].binary.package.checksum' jdk.json)
curl -fLSs --retry 3 "$url" -o java8.tgz
printf '%s  java8.tgz\n' "$sum" | sha256sum -c -
install -d -m 0755 "$ds" "$install_base/java8" "$install_base/zookeeper"
tar --no-same-owner -xzf apache-dolphinscheduler-3.4.2-bin.tar.gz --strip-components=1 -C "$ds"
tar --no-same-owner -xzf apache-zookeeper-3.9.3-bin.tar.gz --strip-components=1 -C "$install_base/zookeeper"
tar --no-same-owner -xzf java8.tgz --strip-components=1 -C "$install_base/java8"
export JAVA_HOME="$install_base/java8" PATH="$install_base/java8/bin:$PATH"
spi=$(find -L "$ds" -path '*/libs/dolphinscheduler-task-api-3.4.2.jar' -print -quit)
[[ -n $spi ]] || { echo '发行目录缺少 3.4.2 task-api'; exit 1; }
install -d "$ds/plugins/task-plugins"
DOLPHINSCHEDULER_HOME=$(dirname "$(dirname "$spi")") sh "$backend/yudao-framework/yudao-spring-boot-starter-biz-dolphinscheduler/runtime/dbswitch/build.sh" "$ds/plugins/task-plugins/datahub-task-dbswitch-3.4.2.jar"
useradd --system --user-group --create-home --home-dir /var/lib/dssvc --shell /usr/sbin/nologin dssvc
useradd --system --user-group --create-home --home-dir /var/lib/dhsync --shell /bin/bash dhsync
useradd --system --user-group --create-home --home-dir /var/lib/datahub-zookeeper --shell /usr/sbin/nologin dszk
install -d -m 0755 /opt/datahub/dbswitch/{bin,lib,drivers}
install -d -o root -g dhsync -m 0750 /opt/datahub/dbswitch/conf
install -m 0755 "$backend/deploy/dolphinscheduler-local/dbswitch-run.sh" /opt/datahub/dbswitch/bin/run
install -m 0644 "${runners[0]}" /opt/datahub/dbswitch/lib/runner.jar
# 首次启动时连接文件为空。后续由管理员录入实际的源和目标。
printf '{}\n' > /opt/datahub/dbswitch/conf/connections.json
chown root:dhsync /opt/datahub/dbswitch/conf/connections.json
chmod 0640 /opt/datahub/dbswitch/conf/connections.json
printf 'dhsync ALL=(dhsync) NOPASSWD: ALL\n' > "$stage/dhsync-sudoers"
visudo -cf "$stage/dhsync-sudoers"
install -m 0440 "$stage/dhsync-sudoers" /etc/sudoers.d/datahub-dhsync
install -d -m 0700 "$state"
umask 077
DS_META_PASSWORD=$(openssl rand -hex 32)
export DS_META_PASSWORD
cd /tmp
runuser -u postgres --preserve-environment -- /bin/bash -s < "$script_dir/init-meta.sh"
# 数据库密码仅供调度服务进程读取；Worker 的 EnvironmentFile 使用独立公共配置。
cat > "$state/ds-db.env" <<EOF
SPRING_DATASOURCE_URL=jdbc:postgresql://127.0.0.1:5432/dolphinscheduler
SPRING_DATASOURCE_USERNAME=dsmeta
SPRING_DATASOURCE_PASSWORD=$DS_META_PASSWORD
EOF
unset DS_META_PASSWORD
cat > "$state/ds-common.env" <<EOF
JAVA_HOME=$JAVA_HOME
DATABASE=postgresql
SPRING_PROFILES_ACTIVE=postgresql
REGISTRY_TYPE=zookeeper
REGISTRY_ZOOKEEPER_CONNECT_STRING=127.0.0.1:2181
TZ=Asia/Shanghai
SPRING_JACKSON_TIME_ZONE=UTC
JAVA_OPTS="-Xms256m -Xmx1g"
EOF
umask 022
cat > "$install_base/zookeeper/conf/zoo.cfg" <<'EOF'
tickTime=2000
dataDir=/var/lib/datahub-zookeeper
clientPort=2181
clientPortAddress=127.0.0.1
admin.enableServer=false
EOF
cat > /etc/systemd/system/datahub-zookeeper.service <<EOF
[Unit]
Description=DataHub ZooKeeper for DolphinScheduler
After=network-online.target
[Service]
User=dszk
Environment=JAVA_HOME=$JAVA_HOME
Environment=ZOO_LOG_DIR=/var/lib/datahub-zookeeper
ExecStart=$install_base/zookeeper/bin/zkServer.sh start-foreground
Restart=on-failure
[Install]
WantedBy=multi-user.target
EOF
cat > /etc/systemd/system/datahub-ds@.service <<'EOF'
[Unit]
Description=DataHub DolphinScheduler %i
After=network-online.target postgresql.service datahub-zookeeper.service
Wants=datahub-zookeeper.service
[Service]
User=dssvc
EnvironmentFile=/etc/datahub-ds/ds-common.env
WorkingDirectory=/opt/dolphinscheduler/%i
ExecStart=/bin/bash /opt/dolphinscheduler/%i/bin/start.sh
Restart=on-failure
TimeoutStopSec=90
[Install]
WantedBy=multi-user.target
EOF
for role in master-server alert-server api-server worker-server; do
  runtime_user=dssvc
  confdir="/etc/systemd/system/datahub-ds@$role.service.d"
  install -d "$confdir"
  if [[ $role == worker-server ]]; then
    runtime_user=dhsync
    printf '[Service]\nUser=dhsync\nEnvironment=WORKER_TENANTCONFIG_AUTOCREATETENANTENABLED=false\n' > "$confdir/role.conf"
  else
    printf '[Service]\nEnvironmentFile=/etc/datahub-ds/ds-db.env\n' > "$confdir/role.conf"
    if [[ $role == api-server ]]; then printf 'Environment=SERVER_ADDRESS=127.0.0.1\n' >> "$confdir/role.conf"; fi
  fi
  install -d -o "$runtime_user" -g "$runtime_user" "$ds/$role/logs"
done
install -d -m 2770 -o dssvc -g dhsync /var/lib/datahub-ds-work "$ds/logs"
printf 'L /tmp/dolphinscheduler - - - - /var/lib/datahub-ds-work\n' > /etc/tmpfiles.d/datahub-ds.conf
systemd-tmpfiles --create /etc/tmpfiles.d/datahub-ds.conf
# 引用元数据库的脚本和输出只在控制进程侧使用。
install -d -o dssvc -g dssvc /var/lib/dssvc/schema
cd /var/lib/dssvc/schema
set -a
source "$state/ds-common.env"
source "$state/ds-db.env"
set +a
runuser -u dssvc --preserve-environment -- bash "$ds/tools/bin/upgrade-schema.sh"
unset SPRING_DATASOURCE_PASSWORD
systemctl daemon-reload
systemctl enable --now datahub-zookeeper.service
for i in {1..45}; do nc -z 127.0.0.1 2181 && break; sleep 2; done
nc -z 127.0.0.1 2181
systemctl enable --now datahub-ds@{alert-server,master-server,worker-server,api-server}.service
