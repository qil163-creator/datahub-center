#!/usr/bin/env bash
# 为首装生成 KRaft 配置、私有 CA、服务端证书和两个独立的客户端身份。
set -euo pipefail
dir=${1:?请传入全新部署目录}
umask 077
mkdir -p "$dir"
cd "$dir"
for item in broker admin app authority state .env trust.p12; do
    if [[ -e "$item" ]]; then echo "发现已有 $item，沿用现有部署配置"; exit 1; fi
done
mkdir broker admin app authority state
cluster_id=$(openssl rand -base64 16 | tr '/+' '_-' | tr -d '=')
printf 'KAFKA_CLUSTER_ID=%s\n' "$cluster_id" >.env
openssl req -x509 -newkey rsa:3072 -nodes -days 1825 -sha256 -subj '/CN=DataHub Kafka CA' \
  -addext 'basicConstraints=critical,CA:TRUE' -addext 'keyUsage=critical,keyCertSign,cRLSign' \
  -keyout authority/ca.key -out authority/ca.crt
openssl req -new -newkey rsa:3072 -nodes -sha256 -subj '/CN=kafka' -keyout authority/kafka.key -out authority/kafka.csr
cat >authority/kafka.ext <<'EOF'
subjectAltName=DNS:kafka
basicConstraints=critical,CA:FALSE
keyUsage=critical,digitalSignature,keyEncipherment
extendedKeyUsage=serverAuth
EOF
openssl x509 -req -in authority/kafka.csr -CA authority/ca.crt -CAkey authority/ca.key \
  -CAcreateserial -days 365 -sha256 -extfile authority/kafka.ext -out authority/kafka.crt
store_password=$(openssl rand -hex 24)
openssl pkcs12 -export -name kafka -inkey authority/kafka.key -in authority/kafka.crt \
  -certfile authority/ca.crt -passout fd:3 -out broker/broker.p12 3<<<"$store_password"
keytool -importcert -noprompt -alias datahub-kafka -file authority/ca.crt -keystore trust.p12 \
  -storetype PKCS12 -storepass changeit
cp trust.p12 broker/trust.p12
broker_pw=$(openssl rand -hex 24)
admin_pw=$(openssl rand -hex 24)
app_pw=$(openssl rand -hex 24)
cat >broker/server.properties <<EOF
process.roles=broker,controller
node.id=1
controller.quorum.voters=1@127.0.0.1:9093
listeners=CLIENT://0.0.0.0:9092,CONTROLLER://127.0.0.1:9093
advertised.listeners=CLIENT://kafka:9092
listener.security.protocol.map=CLIENT:SASL_SSL,CONTROLLER:SASL_PLAINTEXT
inter.broker.listener.name=CLIENT
controller.listener.names=CONTROLLER
sasl.enabled.mechanisms=PLAIN
sasl.mechanism.inter.broker.protocol=PLAIN
sasl.mechanism.controller.protocol=PLAIN
listener.name.client.plain.sasl.jaas.config=org.apache.kafka.common.security.plain.PlainLoginModule required username="broker" password="$broker_pw" user_broker="$broker_pw" user_datahub_admin="$admin_pw" user_datahub_app="$app_pw";
listener.name.controller.plain.sasl.jaas.config=org.apache.kafka.common.security.plain.PlainLoginModule required username="broker" password="$broker_pw" user_broker="$broker_pw";
ssl.keystore.type=PKCS12
ssl.keystore.location=/run/datahub-kafka/broker.p12
ssl.keystore.password=$store_password
ssl.key.password=$store_password
ssl.truststore.type=PKCS12
ssl.truststore.location=/run/datahub-kafka/trust.p12
ssl.truststore.password=changeit
authorizer.class.name=org.apache.kafka.metadata.authorizer.StandardAuthorizer
super.users=User:broker;User:datahub_admin
allow.everyone.if.no.acl.found=false
auto.create.topics.enable=false
num.partitions=1
offsets.topic.replication.factor=1
transaction.state.log.replication.factor=1
transaction.state.log.min.isr=1
default.replication.factor=1
min.insync.replicas=1
log.retention.hours=168
log.dirs=/data
EOF
for role in admin app; do
    password=$app_pw
    if [[ "$role" == admin ]]; then password=$admin_pw; fi
    cat >"$role/client.properties" <<EOF
security.protocol=SASL_SSL
sasl.mechanism=PLAIN
sasl.jaas.config=org.apache.kafka.common.security.plain.PlainLoginModule required username="datahub_$role" password="$password";
ssl.truststore.type=PKCS12
ssl.truststore.location=/client/trust.p12
ssl.truststore.password=changeit
ssl.endpoint.identification.algorithm=https
EOF
    cp trust.p12 "$role/trust.p12"
done
chown -R 1000:1000 state
chgrp -R 1000 broker admin app
chmod 0750 broker admin app
chmod 0640 broker/* admin/* app/*
