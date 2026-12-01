# 消息队列 · Docker 部署 Apache Kafka

完成 [Docker 主手册](docker.md) 第 3 节的网络创建后执行。Kafka 是本部署的消息队列。消息业务通过客户端读写主题，整库同步实例的状态和日志由 DataForge 查询 DolphinScheduler。两个功能各自有验收步骤。

**本例将 Kafka 3.9.1 作为一个 KRaft Broker 和 Controller 运行**，固定使用仓库已有真实 Kafka 读写验收采用的官方镜像摘要。数据目录同时保存消息、消费者位点和集群元数据。对业务容器宣告 `kafka:9092`，启用 TLS 和 SASL/PLAIN 登录，由 Kafka ACL 控制读写。Controller 的 9093 只监听 Kafka 容器内的回环地址。计算与容器网络限制为单机，此实例停机期间消息服务不可用。需要跨主机容错的生产请接入多节点集群，通常部署 3 个 Controller、至少 3 个 Broker，关键主题副本数 3、最小同步副本数 2，发送端使用 `acks=all`。每个 Broker 的 advertised 地址都须从客户端可解析可达，证书 SAN 包含对应名字。[项目 Kafka 验收](../../deploy/dolphinscheduler-local/COMPONENT_EXECUTION_20261102.md) · [Kafka KRaft](https://kafka.apache.org/39/operations/kraft/) · [传输加密](https://kafka.apache.org/39/security/encryption-and-authentication-using-ssl/)

## 1. 首次生成集群身份和凭据

在服务器 root Bash 运行。Docker 主手册已安装 OpenSSL 和提供 keytool 的 JRE。此处为全新实例生成新集群 ID、独立私有 CA、有效期一年的 Broker 证书，以及互不相同的 Broker、运维、业务密码。若已安装，应保留原目录和凭据。已有受管 Kafka 集群可直接转第 4 节，用其实际 DNS、协议、CA 和业务账号。

```bash
set -euo pipefail
dir=/opt/datahub/kafka-compose
tpl=/opt/datahub/src/yudao-cloud/docs/deployment/docker
docker network inspect datahub --format '{{.Name}}'
command -v openssl
command -v keytool
install -d -m 0700 "$dir"
bash "$tpl/kafka-prepare.sh" "$dir"
install -m 0644 "$tpl/kafka-compose.yaml" "$dir/compose.yaml"
cd "$dir"
docker compose config --quiet
docker compose --profile init pull
docker compose run --rm kafka-format
docker compose up -d kafka
docker compose ps
```

`kafka-format` 只对第一次安装的空数据目录运行。以后重新拉起或升级 Broker 直接 `docker compose up -d kafka`。旧数据恢复时同时恢复 `.env`、`state/` 和凭据。正常启动后保留约 1 GiB JVM 堆以外的文件缓存内存，并按吞吐量和保留天数规划磁盘。本例的主题默认保留七天。不要将 Kafka 所在的 Docker bridge 发布到公网。

## 2. 用运维账号建主题，以最小权限授权应用账号

下面的函数调用官方镜像中的 Kafka 命令，每次启动一个独立的客户端容器，从 `datahub` 网络连接 Broker。每个客户端只挂载自身的 `client.properties` 及信任库，不获取 Broker 私钥或另一个用户的凭据。后续段落在同一终端执行，重新登录后需先重跑此函数定义及变量赋值。

```bash
cd /opt/datahub/kafka-compose
kafka_image=$(docker compose config --format json | jq -er '.services.kafka.image')
ks() {
  local identity="$1" tool="$2"; shift 2
  docker run --rm -i --network datahub --user 1000:1000 \
     -v "$PWD/$identity:/client:ro" --entrypoint "/opt/kafka/bin/$tool.sh" "$kafka_image" "$@"
}
endpoint=kafka:9092
cfg=/client/client.properties
topic=datahub.install.$(date -u +%Y%m%d%H%M%S)
group="$topic.read"
for i in {1..10}; do
  if ks admin kafka-topics --bootstrap-server "$endpoint" --command-config "$cfg" --list; then break; fi
  sleep 3
done
ks admin kafka-topics --bootstrap-server "$endpoint" --command-config "$cfg" \
   --create --topic "$topic" --partitions 1 --replication-factor 1
ks admin kafka-acls --bootstrap-server "$endpoint" --command-config "$cfg" \
   --add --allow-principal User:datahub_app --operation Read --operation Write --topic "$topic"
ks admin kafka-acls --bootstrap-server "$endpoint" --command-config "$cfg" \
   --add --allow-principal User:datahub_app --operation Read --group "$group"
ks admin kafka-acls --bootstrap-server "$endpoint" --command-config "$cfg" \
   --add --allow-principal User:datahub_app --operation Describe --cluster
ks app kafka-cluster cluster-id --bootstrap-server "$endpoint" --config "$cfg"
ks admin kafka-topics --bootstrap-server "$endpoint" --command-config "$cfg" --describe --topic "$topic"
```

预期有 `Created topic`，主题详情列出 `Leader: 1` 和 `Isr: 1`。本次 ACL 允许 `datahub_app` 读写这个具名主题、使用指定消费者组，并通过只读的集群描述权限完成 DataForge 的 `describeCluster()` 探测。新业务主题和组由管理员按同样方式逐个授权。[Kafka ACL](https://kafka.apache.org/39/security/authorization-and-acls/)

## 3. 实际生产、消费两条消息

这段验证客户端能解析元数据中宣告的 Broker、TLS 校验证书、SASL 登录及主题与组的授权。一条主题只有一个分区，消费结果应保持发送顺序。命令关闭该验收 Producer 的幂等特性以适配上面的具名 ACL，启用事务或幂等写入的业务应按客户端与 Broker 版本另验事务 ID、集群权限与重复投递语义。

```bash
printf 'datahub-message-1\ndatahub-message-2\n' | ks app kafka-console-producer \
   --bootstrap-server "$endpoint" --topic "$topic" --producer.config "$cfg" \
   --producer-property acks=all --producer-property enable.idempotence=false
observed=$(ks app kafka-console-consumer --bootstrap-server "$endpoint" --topic "$topic" \
   --group "$group" --consumer.config "$cfg" --from-beginning --max-messages 2 --timeout-ms 20000)
printf '%s\n' "$observed"
test "$observed" = $'datahub-message-1\ndatahub-message-2'
```

运维记录中保存本次 `topic`、`group` 和两行结果。重跑整套验收时生成一个新主题和消费者组，以免沿用旧位点。首次安装尚未接入任何业务时，可重启验证持久化，命令如下。运行中的生产集群应安排维护窗口。

```bash
docker compose restart kafka
ks admin kafka-topics --bootstrap-server "$endpoint" --command-config "$cfg" --describe --topic "$topic"
```

## 4. 在数据中台登记 Kafka，核对具体功能

1. **导入 CA。** 主手册第 5 节的 `prepare-platform.py` 生成 JVM 信任库后，在宿主机执行下段。企业 Kafka 用企业提供且已核验指纹的 CA 文件替换示例 CA。已有同名别名时应核对指纹，证书轮换时单独治理。
2. **平台建连接。** 数据研发的数据源管理选择 Kafka，Bootstrap 填 `kafka:9092`，安全协议选 `SASL_SSL`，机制选 `PLAIN`，账号 `datahub_app`，密码在本机 `/opt/datahub/kafka-compose/app/client.properties` 中，Topic 填第 2 节授权的具体名字。点测试连接并保存。管理员只在私有终端或机密系统中读取密码；业务服务使用应用身份。
3. **区分连接与运行。** 数据中台 Kafka 连接器使用 Kafka AdminClient 做元数据/Topic 探测。消息的生产、消费以第 3 节的消息及业务真实回执为准。仓库的集成画布已有无凭据 Kafka 输入/输出组件验收，目前其托管 Flink SQL 绑定要求 `credentialFree`。生产的 SASL/TLS 集群如需走这类作业，需适配引擎侧受管密钥与信任库并验收，或使用已有能安全传递凭据的业务 Kafka 客户端。保留 Broker 的认证和 ACL。[实际连接器契约](../../yudao-module-dataforge/CONNECTION_CONNECTORS.md) · [Kafka 节点运行记录](../../deploy/dolphinscheduler-local/COMPONENT_EXECUTION_20261102.md)

```bash
cd /opt/datahub/kafka-compose
store=/etc/datahub/config/platform-trust.p12
test -s "$store"
openssl x509 -in authority/ca.crt -noout -fingerprint -sha256
if ! keytool -list -keystore "$store" -storetype PKCS12 -storepass changeit -alias datahub-kafka >/dev/null 2>&1; then
  keytool -importcert -noprompt -alias datahub-kafka -file authority/ca.crt \
    -keystore "$store" -storetype PKCS12 -storepass changeit
fi
keytool -list -v -alias datahub-kafka -keystore "$store" -storepass changeit
chgrp 10001 "$store"
chmod 0640 "$store"
```

首装时继续主手册第 6–8 节启动平台。若是在已启动的环境接入，执行 `datahub-compose restart dataforge`，让 DataForge 重新加载 JVM 信任库。其他真正发起 Kafka 调用的客户端也要信任同一 CA。DS 工作流状态回显继续按 DS 实例和节点日志单独验收。

## 5. 重启、备份与错误定位

| 现象 | 处理 |
| --- | --- |
| Bootstrap 可连，获取 metadata 后超时 | 在真正客户端网络核对 `kafka:9092` 及 DNS。跨服务器请为各 Broker 配置路由可达的名称和证书 SAN |
| SSL 握手失败 | 检查 `openssl x509 -in authority/kafka.crt -noout -dates -ext subjectAltName`，核对客户端时间、CA 指纹、DNS 和信任库读权限 |
| SASL 登录失败 | 比对用户名、密码和 `PLAIN` 机制，应用用 `app/client.properties`。轮换凭据时同步更新服务器配置与客户端，重启相应进程 |
| TopicAuthorization / GroupAuthorization | 用 admin 检查 `ks admin kafka-acls --bootstrap-server kafka:9092 --command-config /client/client.properties --list`，核对本次实际的主题和组名 |
| Kafka 重启异常或格式化冲突 | `docker compose logs --tail=100 kafka`，检查 `./state/meta.properties` 中的 cluster ID、可用磁盘、目录 UID 1000。保留原元数据和集群 ID |
| 规划备份 | 加密备份 `authority`、`.env`、`broker`、`admin`、`app` 和信任库。单节点在停止生产消费、关闭 Broker 后对 `state` 取一致快照，在隔离环境演练恢复。记录证书到期日和消息保留策略 |

业务系统读写 Kafka、DS 整库同步状态查询、Redis 缓存分别验证。部署 Kafka 后，仍需按各业务的消息格式、Group、重试策略和幂等要求完成端到端验收。
