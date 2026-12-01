#!/usr/bin/env python3
"""为部署手册的全新单机拓扑生成 Spring prod 配置和独立的服务身份。"""

import argparse
import grp
import hashlib
import ipaddress
import os
from pathlib import Path
import secrets
import shutil
import ssl
import subprocess
import tempfile

SERVICES = {
    "gateway": (48083, None), "system": (48081, 11), "infra": (49082, 12),
    "bpm": (48183, None), "dataforge": (50024, 14), "modeling": (50014, 15),
    "governance": (50004, 16), "supply": (50001, 17), "asset": (50003, 18),
}
# 客户端通过专用 Feign 上下文取证书，提供方按业务通道核验叶证书指纹。
CHANNELS = [
    ("supply", "dataforge", "dataforge.published-query", "supplyPublishedQueryApi"),
    ("dataforge", "supply", "supply.write-claim", "dataforgeWriteClaimApi"),
    ("dataforge", "governance", "governance.data-operation", "safetyOperationApi"),
    ("supply", "governance", "governance.data-operation", "safetyOperationApi"),
    ("dataforge", "governance", "governance.lineage-report", "lineageReportApi"),
    ("governance", "dataforge", "dataforge.metadata-collection", "metadataCollectionApi"),
    ("governance", "dataforge", "dataforge.sync-evidence", "dataforge-sync-batch-evidence-v1"),
    ("asset", "dataforge", "dataforge.etl-batch", "dataforge-etl-target-batch-v1"),
    ("supply", "dataforge", "dataforge.etl-batch", "dataforge-etl-target-batch-v1"),
    ("asset", "supply", "supply.grant-source", "supply-grant-source-v2 supply-consumption-quota-v1"),
    ("asset", "governance", "governance.standard-term", "standardTermApi standardAssociationApi safetyClassificationApi"),
    ("governance", "asset", "asset.sensitive-policy", "assetSensitivePolicyApi"),
    ("governance", "modeling", "modeling.rule-context", "modelRuleContextApi"),
    ("governance", "system", "system.user-option", "adminUserOptionApi"),
    ("dataforge", "infra", "rpc", "managedFileApi"),
    ("asset", "infra", "rpc", "managedFileApi"),
]
COMMON = """# 读取由 systemd 或 Compose 注入的生产环境变量。
spring.cloud.nacos.server-addr=${NACOS_ADDR}
spring.cloud.nacos.username=${NACOS_USER}
spring.cloud.nacos.password=${NACOS_PASSWORD}
spring.cloud.nacos.discovery.group=DEFAULT_GROUP
spring.cloud.nacos.config.group=DEFAULT_GROUP
spring.data.redis.host=${REDIS_HOST}
spring.data.redis.port=${REDIS_PORT}
spring.data.redis.password=${REDIS_PASSWORD}
spring.datasource.dynamic.primary=master
spring.datasource.dynamic.datasource.master.name=datahub-center
spring.datasource.dynamic.datasource.master.driver-class-name=org.postgresql.Driver
spring.datasource.dynamic.datasource.master.url=jdbc:postgresql://${DB_HOST}:${DB_PORT}/${DB_NAME}?currentSchema=datahub-center
spring.datasource.dynamic.datasource.master.username=${DB_USER}
spring.datasource.dynamic.datasource.master.password=${DB_PASSWORD}
spring.datasource.dynamic.datasource.slave.url=${spring.datasource.dynamic.datasource.master.url}
spring.datasource.dynamic.datasource.slave.driver-class-name=org.postgresql.Driver
spring.datasource.dynamic.datasource.slave.username=${DB_USER}
spring.datasource.dynamic.datasource.slave.password=${DB_PASSWORD}
spring.datasource.dynamic.datasource.slave.lazy=true
spring.datasource.dynamic.druid.initial-size=1
spring.datasource.dynamic.druid.min-idle=1
spring.datasource.dynamic.druid.max-active=8
spring.datasource.dynamic.druid.validation-query=SELECT 1
spring.datasource.dynamic.druid.pool-prepared-statements=false
spring.datasource.dynamic.druid.max-pool-prepared-statement-per-connection-size=0
mybatis-plus.encryptor.password=${MP_KEY}
yudao.web.admin-ui.url=${ADMIN_ORIGIN}
yudao.security.mock-enable=false
yudao.captcha.enable=true
yudao.tenant.enable=false
yudao.api-encrypt.enable=false
xxl.job.enabled=false
spring.boot.admin.context-path=/admin
spring.boot.admin.client.enabled=false
management.endpoints.web.base-path=/actuator
management.endpoints.web.exposure.include=health,info
management.endpoint.health.show-details=never
springdoc.swagger-ui.enabled=false
springdoc.api-docs.enabled=false
knife4j.enable=false
spring.datasource.druid.stat-view-servlet.enabled=false
"""

def run(*args):
    result = subprocess.run([str(arg) for arg in args], capture_output=True, text=True)
    if result.returncode:
        raise SystemExit(result.stderr.strip() or result.stdout.strip() or f"{args[0]} 执行失败")


def issue_cert(admin, folder, name, address):
    key, cert = folder / "service.key", folder / "service.crt"
    request, ext = admin / "request.csr", admin / "extensions.cnf"
    ext.write_text("basicConstraints=critical,CA:FALSE\nkeyUsage=critical,digitalSignature,keyEncipherment\n"
                   "extendedKeyUsage=serverAuth,clientAuth\n"
                   f"subjectAltName=DNS:{name},DNS:{name}-server,IP:{address}\n")
    run("openssl", "req", "-new", "-newkey", "rsa:3072", "-nodes", "-subj", f"/CN={name}-server",
        "-keyout", key, "-out", request)
    run("openssl", "x509", "-req", "-in", request, "-CA", admin / "ca.crt", "-CAkey", admin / "ca.key",
        "-set_serial", "0x" + secrets.token_hex(16), "-days", "365", "-sha256", "-extfile", ext, "-out", cert)
    request.unlink()
    ext.unlink()
    return hashlib.sha256(ssl.PEM_cert_to_DER_cert(cert.read_text())).hexdigest()


def prepare(args, stage):
    mode = args.mode
    base = Path("/etc/datahub")
    conf, admin, services = stage / "config", stage / "pki-admin", stage / "services"
    for path in (conf, admin, services):
        path.mkdir()
    ca_ext = admin / "ca.cnf"
    ca_ext.write_text("[req]\ndistinguished_name=dn\n[dn]\n[issuer]\nbasicConstraints=critical,CA:TRUE,pathlen:0\n"
                      "keyUsage=critical,keyCertSign,cRLSign\nsubjectKeyIdentifier=hash\n")
    run("openssl", "req", "-x509", "-newkey", "rsa:3072", "-nodes", "-days", "1825", "-sha256",
        "-subj", "/CN=DataHub internal RPC CA", "-config", ca_ext, "-extensions", "issuer",
        "-keyout", admin / "ca.key", "-out", admin / "ca.crt")
    ca_ext.unlink()
    shutil.copy(admin / "ca.crt", conf / "rpc-ca.crt")
    java_home = args.java_home
    if not java_home:
        if not shutil.which("keytool"):
            raise SystemExit("需要 JDK 的 keytool，见平台配置手册")
        java_home = Path(shutil.which("keytool")).resolve().parent.parent
    keytool = java_home / "bin/keytool"
    store = conf / "platform-trust.p12"
    run(keytool, "-importkeystore", "-srckeystore", java_home / "lib/security/cacerts", "-srcstorepass",
        "changeit", "-destkeystore", store, "-deststoretype", "PKCS12", "-deststorepass", "changeit", "-noprompt")
    run(keytool, "-importcert", "-alias", "datahub-rpc-ca", "-keystore", store, "-storepass", "changeit",
        "-file", conf / "rpc-ca.crt", "-noprompt")
    (conf / "application-prod.properties").write_text(COMMON)
    settings, fingerprints = {}, {}
    for name, (port, suffix) in SERVICES.items():
        folder = services / name
        folder.mkdir()
        settings[name] = cfg = {"server.port": port}
        imports = [f"optional:file:{base}/services/{name}/jobs.properties"]
        if name == "system":
            # 上游社交客户端在账号密码登录模式也会随 Spring 容器实例化。
            cfg.update({"wx.mp.app-id": "${WECHAT_MP_APP_ID:unconfigured-mp}",
                        "wx.mp.secret": "${WECHAT_MP_SECRET:unconfigured}",
                        "wx.miniapp.appid": "${WECHAT_MINI_APP_ID:unconfigured-mini}",
                        "wx.miniapp.secret": "${WECHAT_MINI_SECRET:unconfigured}",
                        "justauth.enabled": "false"})
        if mode == "linux":
            cfg.update({"server.address": "127.0.0.1", "spring.cloud.nacos.discovery.ip": "127.0.0.1"})
        if suffix is not None:
            address = "127.0.0.1" if mode == "linux" else str(args.subnet[suffix])
            fingerprints[name] = issue_cert(admin, folder, name, address)
            bundle = "spring.ssl.bundle.pem.service"
            cfg.update({f"{bundle}.keystore.certificate": f"file:{base}/services/{name}/service.crt",
                        f"{bundle}.keystore.private-key": f"file:{base}/services/{name}/service.key",
                        f"{bundle}.truststore.certificate": f"file:{base}/config/rpc-ca.crt",
                        "server.ssl.bundle": "service", "server.ssl.client-auth": "want",
                        "spring.cloud.nacos.discovery.secure": "true",
                        "spring.cloud.nacos.discovery.metadata.secure": "true",
                        "spring.cloud.nacos.discovery.ip": address})
        if name == "dataforge":
            imports.append(f"optional:file:{base}/services/dataforge/ds.properties")
            cfg.update({"dolphinscheduler.username": "", "dolphinscheduler.password": ""})
        cfg["spring.config.import"] = ",".join(imports)
    for client, server, channel, contexts in CHANNELS:
        prefix = "yudao." + channel
        owner = "asset-server" if channel == "rpc" and client == "asset" else client
        peer = prefix if channel == "rpc" else prefix + ".rpc"
        settings[server][f"{peer}.peers.{owner}[0]"] = fingerprints[client]
        settings[client][prefix + ".client.ssl-bundle"] = "service"
        host = "127.0.0.1" if mode == "linux" else server
        for context in contexts.split():
            settings[client][f"spring.cloud.openfeign.client.config.{context}.url"] = f"https://{host}:{SERVICES[server][0]}"
    for name, properties in settings.items():
        (services / name / "application-prod.properties").write_text("".join(f"{k}={v}\n" for k, v in properties.items()))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("mode", choices=["linux", "docker"])
    parser.add_argument("--group", required=True, help="服务进程可读的组名或 GID")
    parser.add_argument("--java-home", type=Path, help="带有 keytool 和 cacerts 的 JDK 目录")
    parser.add_argument("--subnet", type=ipaddress.IPv4Network, default=ipaddress.IPv4Network("172.30.75.0/24"))
    parser.add_argument("--root", type=Path, default=Path("/etc/datahub"), help="文件输出目录，运行时统一挂载到 /etc/datahub")
    args = parser.parse_args()
    if args.subnet.prefixlen != 24:
        parser.error("Docker 静态地址示例使用 /24 网段")
    gid = int(args.group) if args.group.isdigit() else grp.getgrnam(args.group).gr_gid
    os.umask(0o077)
    root = args.root.resolve()
    root.mkdir(parents=True, exist_ok=True)
    if any((root / name).exists() for name in ("config", "services", "pki-admin")):
        parser.error("config、services 或 pki-admin 已存在。复用原部署的配置；本命令用于全新安装")
    with tempfile.TemporaryDirectory(dir=root) as tmp:
        stage = Path(tmp)
        prepare(args, stage)
        for top in ("config", "services"):
            subtree = stage / top
            for path in [subtree, *subtree.rglob("*")]:
                os.chown(path, -1, gid)
                path.chmod(0o750 if path.is_dir() else 0o640)
        for name in ("pki-admin", "config", "services"):
            (stage / name).rename(root / name)
    print(f"已创建配置与证书：{root}（{args.mode}）。CA 私钥位于仅管理员可读的 pki-admin。")


if __name__ == "__main__":
    main()
