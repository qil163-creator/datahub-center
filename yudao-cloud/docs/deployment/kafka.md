# Apache Kafka · Linux 原生安装、平台接入与消息验收

Kafka 是本次数据中台交付的消息基础设施。以下命令安装与仓库真实连接器验收一致的 **Apache Kafka 3.9.1，Scala 2.13 发行包**。本文的单节点示例使用 KRaft、JDK 17、systemd、本地持久盘和 SASL_SSL 客户端。Kafka 自身使用 KRaft 控制器管理元数据，无需为它再装 ZooKeeper。DS 注册中心由 [DS 手册](dolphinscheduler.md) 独立部署。已有 Kafka 集群可直接执行第 4、5 节。容器方式见 [Docker 版 Kafka](kafka-docker.md)。[版本化 KRaft 文档](https://kafka.apache.org/39/operations/kraft/) · [项目使用的镜像版本](../../deploy/dolphinscheduler-local/compose.kafka.yaml)

## 1. 准备机器、版本和网络

本例使用 Ubuntu 24.04。先在防火墙仅允许管理端、DataForge、需要 Kafka 的引擎及应用网段访问 TCP 9092；控制器在同机 `127.0.0.1:9093`。`advertised.listeners` 是客户端取得集群元数据后真正使用的地址。Linux 单机照填可路由的固定内网 IP；Docker 容器之间可用同网络服务名与内部端口；容器外客户端必须拿到从容器外可达的 IP 或 DNS。多网络场景设置独立命名的监听器和各自的广播地址。TLS 证书 SAN 必须覆盖广播地址。不要把 `0.0.0.0`、客户端自己的回环或仅 Broker 能解析的主机名广播给远端客户端。

单机 1 个 Broker 同时承担 Controller、Topic 一份副本，仅适合验收或能承担停机的部署。生产高可用使用独立持久盘、至少三台 Broker、三台或五台仲裁 Controller，规划节点 ID、稳定监听地址和多故障域；Topic 副本 3，最小同步副本 2，生产者 `acks=all`。多机 Controller 之间也须加密、认证并隔离管理网。给 Kafka 单独预算 JVM 堆、文件系统页缓存、磁盘与数据保留天数，容量按峰值写入速率 × 保留时间 × 副本数并留出重平衡空间。本例只保留 72 小时消息并使用 1 GiB 堆。[Kafka KRaft 集群角色与边界](https://kafka.apache.org/39/operations/kraft/)

在 Kafka 主机的 root Bash 执行。这里的 `/var/lib/datahub-kafka` 应在开机自动挂载的持久盘上。工程将 3.9.1 用作兼容性参照，已有更高版本集群需在预发布验证客户端、连接器及实际消息读写。

```bash
set -euo pipefail
umask 027
apt-get update
apt-get install -y ca-certificates curl openssl python3 iproute2
install -d -m 0755 /opt/datahub
if [[ ! -x /opt/datahub/jdk17/bin/keytool ]]; then
  apt-get install -y openjdk-17-jdk-headless
  jdk_bin=$(dpkg -L openjdk-17-jdk-headless | grep '/bin/javac$')
  ln -s "$(dirname "$(dirname "$jdk_bin")")" /opt/datahub/jdk17
fi
/opt/datahub/jdk17/bin/java -version
ip -o -4 addr show scope global
df -h /var/lib
ss -lnt
getent passwd dhkafka >/dev/null || useradd --system --no-create-home --shell /usr/sbin/nologin dhkafka
install -d -m 0700 /var/cache/datahub-kafka /etc/datahub-kafka-admin
install -d -o root -g dhkafka -m 0750 /etc/datahub-kafka
install -d -o dhkafka -g dhkafka -m 0750 /var/lib/datahub-kafka{,/log,/metadata} /var/log/datahub-kafka
cd /var/cache/datahub-kafka
pkg=kafka_2.13-3.9.1.tgz
curl -fL --retry 3 -C - -o "$pkg" "https://archive.apache.org/dist/kafka/3.9.1/$pkg"
sha=1ea204ba73411737a275429ca976d440f007ff0957b90b19be41dc5a4bae52617267769be9f0b5791714d0b3c4c760605bd426faea39edd90763585523fa2cfe
printf '%s  %s\n' "$sha" "$pkg" | sha512sum -c -
test ! -e /opt/datahub/kafka_2.13-3.9.1
tar -xzf "$pkg" --no-same-owner -C /opt/datahub
chmod -R a+rX /opt/datahub/kafka_2.13-3.9.1
test -x /opt/datahub/kafka_2.13-3.9.1/bin/kafka-storage.sh
```

哈希来自 [Apache Kafka 3.9.1 官方 SHA-512](https://archive.apache.org/dist/kafka/3.9.1/kafka_2.13-3.9.1.tgz.sha512)。离线部署时，将同一包经制品库转运到 `/var/cache/datahub-kafka`，保留校验步骤。

## 2. 创建证书、管理用户和应用用户

以下在新节点首次执行。对外监听使用 SASL_SSL/PLAIN，密码在 TLS 隧道内传输；控制器占用独立的环回监听器并使用 SASL 认证。`broker` 用作内部服务身份，`datahub_admin` 管理 Topic 和授权，`datahub_app` 仅有明确授予的 Topic 和消费者组权限。示例用一套专门的 Kafka CA 签发 365 天证书。企业已有证书时可使用覆盖实际地址 SAN 的证书和可信 CA，并接入企业轮换流程。[Kafka SASL 配置](https://kafka.apache.org/39/security/authentication-using-sasl/) · [Kafka TLS 配置](https://kafka.apache.org/39/security/encryption-and-authentication-using-ssl/)

```bash
read -rp '请输入本机实际固定私网 IPv4：' KAFKA_HOST
python3 -c 'import ipaddress,sys; ipaddress.IPv4Address(sys.argv[1])' "$KAFKA_HOST"
ip -o -4 addr show scope global | awk '{print $4}' | cut -d/ -f1 | grep -Fx "$KAFKA_HOST"
cfg=/etc/datahub-kafka
ops=/etc/datahub-kafka-admin
test ! -f "$ops/secrets.env"
test ! -f "$cfg/server.properties"
(umask 077
 cat > "$ops/secrets.env" <<ENV
KAFKA_HOST=$KAFKA_HOST
STORE_PASSWORD=$(openssl rand -hex 24)
BROKER_PASSWORD=$(openssl rand -hex 24)
ADMIN_PASSWORD=$(openssl rand -hex 24)
APP_PASSWORD=$(openssl rand -hex 24)
ENV
)
. "$ops/secrets.env"
(umask 077
 openssl req -x509 -newkey rsa:3072 -nodes -days 3650 -sha256 -subj '/CN=DataHub Kafka Internal CA' \
   -keyout "$ops/ca.key" -out "$cfg/ca.crt" -addext 'basicConstraints=critical,CA:TRUE' \
   -addext 'keyUsage=critical,keyCertSign,cRLSign'
 openssl req -new -newkey rsa:3072 -nodes -subj "/CN=$KAFKA_HOST" -keyout "$ops/broker.key" -out "$ops/broker.csr"
 printf 'basicConstraints=CA:FALSE\nkeyUsage=digitalSignature,keyEncipherment\nextendedKeyUsage=serverAuth,clientAuth\nsubjectAltName=IP:%s\n' "$KAFKA_HOST" > "$ops/broker.ext"
 openssl x509 -req -in "$ops/broker.csr" -CA "$cfg/ca.crt" -CAkey "$ops/ca.key" -CAcreateserial \
   -days 365 -sha256 -extfile "$ops/broker.ext" -out "$ops/broker.crt"
 export STORE_PASSWORD
 openssl pkcs12 -export -name kafka -in "$ops/broker.crt" -inkey "$ops/broker.key" -certfile "$cfg/ca.crt" \
   -out "$cfg/broker.p12" -passout env:STORE_PASSWORD
)
/opt/datahub/jdk17/bin/keytool -importcert -noprompt -alias kafka-ca -file "$cfg/ca.crt" \
  -keystore "$cfg/trust.p12" -storetype PKCS12 -storepass changeit
cat > "$cfg/server.properties" <<CFG
node.id=1
process.roles=controller,broker
controller.quorum.voters=1@127.0.0.1:9093
controller.listener.names=CONTROLLER
listeners=CLIENT://$KAFKA_HOST:9092,CONTROLLER://127.0.0.1:9093
advertised.listeners=CLIENT://$KAFKA_HOST:9092
inter.broker.listener.name=CLIENT
listener.security.protocol.map=CLIENT:SASL_SSL,CONTROLLER:SASL_PLAINTEXT
sasl.enabled.mechanisms=PLAIN
sasl.mechanism.inter.broker.protocol=PLAIN
sasl.mechanism.controller.protocol=PLAIN
listener.name.client.plain.sasl.jaas.config=org.apache.kafka.common.security.plain.PlainLoginModule required username="broker" password="$BROKER_PASSWORD" user_broker="$BROKER_PASSWORD" user_datahub_admin="$ADMIN_PASSWORD" user_datahub_app="$APP_PASSWORD";
listener.name.controller.plain.sasl.jaas.config=org.apache.kafka.common.security.plain.PlainLoginModule required username="broker" password="$BROKER_PASSWORD" user_broker="$BROKER_PASSWORD";
ssl.keystore.type=PKCS12
ssl.keystore.location=$cfg/broker.p12
ssl.keystore.password=$STORE_PASSWORD
ssl.key.password=$STORE_PASSWORD
ssl.truststore.type=PKCS12
ssl.truststore.location=$cfg/trust.p12
ssl.truststore.password=changeit
authorizer.class.name=org.apache.kafka.metadata.authorizer.StandardAuthorizer
super.users=User:broker;User:datahub_admin
allow.everyone.if.no.acl.found=false
log.dirs=/var/lib/datahub-kafka/log
metadata.log.dir=/var/lib/datahub-kafka/metadata
auto.create.topics.enable=false
default.replication.factor=1
offsets.topic.replication.factor=1
transaction.state.log.replication.factor=1
transaction.state.log.min.isr=1
log.retention.hours=72
CFG
for account in admin app; do
  if [[ "$account" == admin ]]; then secret=$ADMIN_PASSWORD; else secret=$APP_PASSWORD; fi
  (umask 077
   cat > "$ops/$account.properties" <<CLIENT
security.protocol=SASL_SSL
sasl.mechanism=PLAIN
sasl.jaas.config=org.apache.kafka.common.security.plain.PlainLoginModule required username="datahub_$account" password="$secret";
ssl.endpoint.identification.algorithm=https
ssl.truststore.type=PKCS12
ssl.truststore.location=$cfg/trust.p12
ssl.truststore.password=changeit
CLIENT
  )
done
unset secret
chown root:dhkafka "$cfg"/{ca.crt,broker.p12,trust.p12,server.properties}
chmod 0640 "$cfg"/{ca.crt,broker.p12,trust.p12,server.properties}
```

`/etc/datahub-kafka-admin` 只有 root 可读。备份 CA 私钥、`secrets.env`、集群 ID 和配置，使用发布机构规定的密钥管理系统交付应用口令。`changeit` 只保护仅含公开 CA 的信任库；Broker 私钥使用独立随机密码保护。

## 3. 一次性格式化并用 systemd 启动

存储格式化用于这个**全新空实例**。两份 `meta.properties` 和节点的数据应一起持久化。已有关联数据时沿用原集群 ID 和节点 ID，正常重启只用 systemd。

```bash
. /etc/datahub-kafka-admin/secrets.env
kbin=/opt/datahub/kafka_2.13-3.9.1/bin
export JAVA_HOME=/opt/datahub/jdk17
test -z "$(find /var/lib/datahub-kafka/log /var/lib/datahub-kafka/metadata -mindepth 1 -print -quit)"
test ! -e /etc/datahub-kafka-admin/cluster.id
"$kbin/kafka-storage.sh" random-uuid > /etc/datahub-kafka-admin/cluster.id
runuser -u dhkafka -- env JAVA_HOME="$JAVA_HOME" LOG_DIR=/var/log/datahub-kafka \
  "$kbin/kafka-storage.sh" format -t "$(cat /etc/datahub-kafka-admin/cluster.id)" -c /etc/datahub-kafka/server.properties
cat > /etc/systemd/system/datahub-kafka.service <<'UNIT'
[Unit]
Description=DataHub Kafka 3.9.1
After=network-online.target
Wants=network-online.target
RequiresMountsFor=/var/lib/datahub-kafka

[Service]
Type=simple
User=dhkafka
Group=dhkafka
WorkingDirectory=/var/lib/datahub-kafka
Environment=JAVA_HOME=/opt/datahub/jdk17
Environment=LOG_DIR=/var/log/datahub-kafka
Environment="KAFKA_HEAP_OPTS=-Xms1g -Xmx1g"
ExecStart=/opt/datahub/kafka_2.13-3.9.1/bin/kafka-server-start.sh /etc/datahub-kafka/server.properties
KillSignal=SIGTERM
TimeoutStopSec=120
Restart=on-failure
RestartSec=10
LimitNOFILE=100000
UMask=0027

[Install]
WantedBy=multi-user.target
UNIT
systemctl daemon-reload
systemctl enable --now datahub-kafka
ready=0
for attempt in $(seq 1 35); do
  if timeout 8 "$kbin/kafka-topics.sh" --bootstrap-server "$KAFKA_HOST:9092" \
       --command-config /etc/datahub-kafka-admin/admin.properties --list >/dev/null 2>&1; then ready=1; break; fi
  sleep 2
done
(( ready )) || { journalctl -u datahub-kafka -n 80 --no-pager; exit 1; }
```

## 4. 授权并做一次真实收发

下面在 Linux Broker 的 root Bash 里运行，使用部署产生的两个不同用户。每次执行创建一个带随机后缀的空 Topic 和消费者组，管理员仅将本次所需的 ACL 授给应用用户。应用账号生产一条带唯一标记的消息，再用同一应用身份实际消费并逐字校验。单机填 1，已有三副本生产集群填 3；外接集群请将 `--bootstrap-server` 与用户属性替换为 DBA 交付的地址和客户端配置。

```bash
. /etc/datahub-kafka-admin/secrets.env
export JAVA_HOME=/opt/datahub/jdk17
kbin=/opt/datahub/kafka_2.13-3.9.1/bin
ops=/etc/datahub-kafka-admin
broker="$KAFKA_HOST:9092"
adm=(--bootstrap-server "$broker" --command-config "$ops/admin.properties")
tid="$(date -u +%Y%m%d%H%M%S).$(openssl rand -hex 4)"
topic="datahub.accept.$tid"
group="datahub.accept.$tid"
read -rp 'Topic 副本数（本手册单机输入 1）：' RF
[[ "$RF" =~ ^[1-9][0-9]?$ ]]
"$kbin/kafka-topics.sh" "${adm[@]}" --create --topic "$topic" --partitions 1 --replication-factor "$RF"
"$kbin/kafka-acls.sh" "${adm[@]}" --add --allow-principal User:datahub_app --operation Describe --cluster
"$kbin/kafka-acls.sh" "${adm[@]}" --add --allow-principal User:datahub_app --topic "$topic" --operation Read --operation Write --operation Describe
"$kbin/kafka-acls.sh" "${adm[@]}" --add --allow-principal User:datahub_app --group "$group" --operation Read
msg="datahub-kafka-accept-$tid"
printf '%s\n' "$msg" | "$kbin/kafka-console-producer.sh" --bootstrap-server "$broker" --topic "$topic" \
  --producer.config "$ops/app.properties" --producer-property acks=all
got=$("$kbin/kafka-console-consumer.sh" --bootstrap-server "$broker" --topic "$topic" --group "$group" \
  --consumer.config "$ops/app.properties" --from-beginning --timeout-ms 25000 --max-messages 1)
[[ "$got" == "$msg" ]]
"$kbin/kafka-topics.sh" "${adm[@]}" --describe --topic "$topic"
printf 'Kafka 已回读同一条消息，topic=%s group=%s message=%s\n' "$topic" "$group" "$got"
```

保留打印的 Topic、Group 和唯一标记作为现场证据。这个 Topic 的消息按保留策略过期，Topic 和 ACL 本身仍在。正式业务使用单独命名的 Topic/Group 和按需授权；不得让普通账号管理集群。需要验证持久化时，在维护窗口重启同一 Broker，再用新授权的消费者组从头回读保留期内的同一标记。其他主机的验收应从实际应用或 Worker 的网络执行，用相同的 CA 和应用凭据；Broker 本机成功不能证明远端能访问广播端点。

## 5. 在数据中台登记 Kafka 连接

1. 在平台的 DataForge「数据连接/数据库管理」新增 **Kafka** 类型。`Bootstrap Servers` 填 `可达主机:9092`，多 Broker 按表单支持的逗号分隔填写实际地址。安全协议选 `SASL_SSL`，SASL 机制选 `PLAIN`，用户名填 `datahub_app`，密码向运维获取。该类型使用原生消息协议，不填 JDBC URL、Schema 或关系数据库名。
2. 企业公共 CA 已受 Java 信任时直接连接。使用上文私有 CA 时，将**公开证书** `ca.crt` 传给实际发起探测的 DataForge JVM。以下在 Linux **平台宿主机**运行，输入已经通过可信渠道获得的 Kafka CA 文件，先和 Kafka 维护方比对 SHA-256 指纹，再在第 8 节生成的业务信任库上增量导入。若 Docker 部署，见容器专章的证书分发命令。客户端保留主机名校验，服务名或 IP 必须出现在证书 SAN。
3. 在页面先「测试连接」，再保存并记下生产连接 ID。当前 DataForge 使用 Kafka AdminClient 的 `describeCluster` 做只读元数据探测。要证明业务可读或可写，另外以实际 Topic、Group、网络和应用身份执行第 4 节，并按业务任务验收。[Kafka 连接表单](../../../yudao-ui-admin-vben/apps/web-antdv-next/src/views/dataforge/database/data.ts) · [Kafka 测连实现](../../yudao-framework/yudao-spring-boot-starter-mq/src/main/java/cn/iocoder/yudao/framework/mq/core/connection/ExternalMqConnectionProbe.java)
4. 集成画布提供「Kafka 输入组件」「Kafka 输出组件」。DS 原生 Flink/Spark Kafka 编译还需要管理员按连接 ID 登记 `dataforge.integration.native-kafka-bindings` 的地址、允许读/写的 Topic、连接器安装和认证模式。当前编译器验证过仅无凭据的隔离运行环境，不接受需要认证的绑定。登记生产 SASL_SSL 数据源不会自动让 DS 原生 SQL 消费它；继续保持真实认证和 ACL，待接入受管凭据传递后再验收该路径。已有独立引擎验收记录注明了连接器版本和认证边界。[绑定契约](../../yudao-framework/yudao-spring-boot-starter-biz-etl/src/main/java/cn/iocoder/yudao/framework/etl/core/compile/EtlNativeConnectorCompiler.java) · [Flink 实际运行记录](../../deploy/dolphinscheduler-local/verification/native-kafka-components-20261102.json)

```bash
read -rp 'Kafka CA 公共证书绝对路径：' KAFKA_CA
openssl x509 -in "$KAFKA_CA" -noout -fingerprint -sha256
read -rp '输入已从 Kafka 管理方单独核实的 SHA-256（可带冒号）：' EXPECTED_CA_SHA
actual=$(openssl x509 -in "$KAFKA_CA" -outform DER | sha256sum | cut -d' ' -f1)
expected=$(printf '%s' "$EXPECTED_CA_SHA" | tr -d ' :\t\r\n' | tr A-F a-f)
[[ "$actual" == "$expected" ]]
trust=/etc/datahub/config/platform-trust.p12
test -s "$trust"
/opt/datahub/jdk25/bin/keytool -importcert -alias "kafka-ca-$actual" -file "$KAFKA_CA" -keystore "$trust" \
  -storetype PKCS12 -storepass changeit -noprompt
chgrp datahub "$trust"
chmod 0640 "$trust"
systemctl restart datahub@dataforge
curl --retry 25 --retry-connrefused --retry-delay 2 --cacert /etc/datahub/config/rpc-ca.crt \
  -fsS https://127.0.0.1:50024/actuator/health
```

出现 `PKIX path building failed` 先核对 DataForge 实际 JVM 的信任库；出现主机名错误检查 SAN 与广播地址；`SaslAuthenticationException` 检查用户名、密码、机制与监听器；`TopicAuthorizationException` / `GroupAuthorizationException` 检查对应资源的 ACL。`kafka-topics.sh --describe` 中 Leader 为空或 ISR 数不足时先处理 Broker 可用性和副本健康。Kafka 数据段与元数据在 `/var/lib/datahub-kafka`，运行日志在 `/var/log/datahub-kafka` 及 `journalctl -u datahub-kafka`。备份配置、密钥、Topic/ACL 定义，并对生产集群制定跨节点与异地恢复方案。

**本次核验**。已在无外部网络、无业务卷的临时 Kafka 3.9.1 实例，使用从本手册提取的 Broker 认证配置、StandardAuthorizer、客户端配置及第 4 节收发命令进行实际验证。内部 Controller 和 Broker 成功加入 KRaft，管理账号创建测试 Topic，普通账号用 SASL_SSL/PLAIN 成功发送并逐字回读一条消息，分区报告 Leader=1、ISR=1。该测试使用临时证书和环回地址；目标 Ubuntu 主机的 systemd、业务网段、业务凭据和平台页面连接要按现场步骤分别验收。
