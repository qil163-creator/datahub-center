# Apache Doris 必选数仓 · Linux 原生安装与两种部署方式的接入验收

数据中台用 PostgreSQL 保存平台元数据、权限和任务定义，用 Doris 承载 ODS、DWD、DWS、DIM 四个物理分层。本章使用 Apache Doris **4.0.8 存算一体**模式。先装好数仓，再在数据中台登记四个连接，最后从 DS Worker 跑一笔样例验证。Docker 方式先按 [Doris Docker 安装](doris-docker.md) 部署 FE/BE，再从本章第 4 节核对接入。

| 实际用途 | 可采用的部署 | 验证条件 |
| --- | --- | --- |
| 全新 Linux 单机试装 | 一个 FE + 一个 BE，示例表一份副本 | 一台机器发生故障时，整套数仓都会中断。用于首装、冒烟与预发布 |
| 生产复用已有 Doris 集群 | 跳过第 1–3 节的安装，在私网确认集群版本、端点和授权，直接按第 4–6 节接入 | 存算一体生产通常至少 3 个参与选举的 FE（含 Master）、3 个分布在独立故障域的 BE、3 份数据副本；确认容量、远端备份和恢复演练 |
| 建模、查询与执行 | 项目连接类型选择 `Doris`，通过 FE MySQL 协议端口查询 | 以项目实现逐项验收建表、列变更、查询及普通写入。DB Switch 的 Doris 原生 Stream Load 精确比对 FE 与 BE 的 `Version`，已准入 `doris-4.0.8-rc02-bc8ea1bac6d` |
| 数据中台「整库同步」写 Doris | 由 SeaTunnel Zeta 经 Stream Load 写入：PostgreSQL、MySQL、MariaDB → 已存在的 Doris 表。手动任务追加到 DUPLICATE KEY 表，周期任务按键覆盖 UNIQUE KEY 表 | Worker 需要 SeaTunnel 的 `connector-doris`、MySQL 驱动、受管启动器，以及带 `dorisFeNodes` 的连接绑定。原 DataX 受管入口和 DB Switch 引擎已停用，仅升级前已发布的任务可查看、停用调度和下线 |

新建高可用集群时按官方流程逐机部署，在主 FE 上注册另外两个 Follower，各自首次用 `--helper` 加入，再逐台注册 BE。多机生产不要沿用下方单机的强制单副本和内存上限。FE 元数据和 BE 数据分别使用持久盘，规划 IOPS、数据增长、压缩、Compaction 及副本开销。官方建议的生产起点包含 FE 100 GB、BE 500 GB 的磁盘规划，最终以负载和保留策略确定。[集群规划](https://doris.apache.org/docs/4.x/install/preparation/cluster-planning/) · [存算一体集群部署](https://doris.apache.org/docs/4.x/install/deploy-manually/integrated-storage-compute-deploy-manually/) · [项目 Doris 能力范围](../doris-warehouse-adaptation.md)

## 1. 核对网络、系统和安装包

下面在新 Ubuntu 24.04 数仓主机的 **root Bash** 中执行。与应用同机时复用 [Linux 手册](linux.md) 的 `/opt/datahub/jdk17`。若是独立的空服务器，下面命令会准备 JDK 17 和 MySQL 命令行客户端。先在安全组限制管理端及 Worker 来源，只通过受控私网互通。首次 FE 启动到设置 admin 密码期间，仅本机运维可访问。

| 哪一端访问 | 默认端口及用途 |
| --- | --- |
| DataForge、建模、运维客户端 → FE | 9030，MySQL 协议（建表、查询、连通性检查） |
| DataX/导入客户端 → FE 和任一 BE | 8030，FE 选择承载导入的 BE；8040，客户端跟随重定向向 BE 发送内容。防火墙需覆盖所有可承接导入的 BE |
| 集群内部 | FE 9010/9020，BE 9050/9060/8060 等；Arrow Flight 若启用，对应 FE 8070、BE 8050。保留内网边界 |

```bash
set -euo pipefail
umask 027
apt-get update
apt-get install -y ca-certificates curl jq openssl python3 default-mysql-client iproute2 procps util-linux
install -d -m 0755 /opt/datahub
if [[ ! -x /opt/datahub/jdk17/bin/java ]]; then
  apt-get install -y openjdk-17-jdk-headless
  javac_path=$(dpkg -L openjdk-17-jdk-headless | grep '/bin/javac$')
  ln -s "$(dirname "$(dirname "$javac_path")")" /opt/datahub/jdk17
fi
/opt/datahub/jdk17/bin/java -version
mysql --version
uname -m
ip -o -4 addr show scope global
free -h
swapon --show
timedatectl status
ss -lnt
df -h /opt /var/lib
```

若 `swapon --show` 输出有效交换区，Doris 4.0.8 BE 的启动脚本会拒绝启动。新机可在容量充足、尚未承载业务时关闭交换区，再在 `/etc/fstab` 注释相应 swap 项，并核实系统无其他自动创建 swap 的机制。若同机服务已使用大量 swap，先迁移负载或使用独立 Doris 节点。检查主机时钟同步后配置 mmap 限制。透明大页、时钟、CPU 及防火墙的生产建议见上游说明。[4.0.8 BE 启动检查](https://github.com/apache/doris/blob/4.0.8/bin/start_be.sh) · [系统设置](https://doris.apache.org/docs/4.x/install/preparation/os-checking/)

```bash
test -z "$(swapon --noheadings --show=NAME)" || { echo '请在维护窗口处理 swap 后重试'; exit 1; }
if (( $(sysctl -n vm.max_map_count) < 2000000 )); then
  printf '%s\n' 'vm.max_map_count=2000000' > /etc/sysctl.d/80-datahub-doris.conf
  sysctl -p /etc/sysctl.d/80-datahub-doris.conf
fi
getent passwd dhdoris >/dev/null || useradd --system --no-create-home --shell /usr/sbin/nologin dhdoris
install -d -m 0700 /etc/datahub-doris /var/cache/datahub-doris
install -d -o dhdoris -g dhdoris -m 0750 /var/lib/datahub-doris /var/lib/datahub-doris/{fe-meta,be-storage}
cd /var/cache/datahub-doris
case "$(uname -m)" in
  x86_64)
    if grep -qw avx2 /proc/cpuinfo; then
      variant=x64
      sha=c7c0e607858aae3342f11a1d03f4e0b80f8886eec6a41ef1f8ac3010e04844044b8db96fb44c75de0a60c86c5bdbf58b430dd56dff8e01010738f3037ddc95c8
    else
      variant=x64-noavx2
      sha=a2ed271663ad4861295a91e55594b4fb38cd8559919ebaf51cccd7915153ca98402552b10bc2270b82affc8f951f875df7a86092dffea2c065f5e10258d5ebec
    fi ;;
  aarch64)
    variant=arm64
    sha=fe5484579d80e1a2dcc2376385465828bd0f3b1e816c446500c58a45bfb5ee7f99989f3cb96f6babf24cda57cb33decd2cea6d8eaf5e764ff09b13d0f60a1b01 ;;
  *) echo '请选用 x86_64 或 aarch64 主机'; exit 1 ;;
esac
pkg="apache-doris-4.0.8-bin-$variant.tar.gz"
curl -fL --retry 3 -C - -o "$pkg" "https://apache-doris-downloads.oss-accelerate.aliyuncs.com/$pkg"
printf '%s  %s\n' "$sha" "$pkg" | sha512sum -c -
test ! -e /opt/datahub/doris-4.0.8
unpack=$(mktemp -d /opt/datahub/.doris-unpack.XXXXXX)
tar -xzf "$pkg" -C "$unpack" --no-same-owner
fe_start=$(find "$unpack" -type f -path '*/fe/bin/start_fe.sh' -print -quit)
test -n "$fe_start"
release_dir=${fe_start%/fe/bin/start_fe.sh}
test -f "$release_dir/be/bin/start_be.sh"
mv "$release_dir" /opt/datahub/doris-4.0.8
chown -R dhdoris:dhdoris /opt/datahub/doris-4.0.8
```

三个 SHA-512 分别来自该版本官方二进制校验文件。离线部署可在联网机器下载相同架构的软件包，传到 `/var/cache/datahub-doris`，执行上面的校验和解压部分。[Apache Doris 下载和签名说明](https://doris.apache.org/download/)

## 2. 配置 FE、BE 和 systemd

在同一 root Bash 输入本机**固定的私网 IPv4**（上一节 `ip -o -4 addr` 中的地址）。Worker 所在网络必须能访问此地址；不能把其他机器眼中的 `127.0.0.1` 配成 BE 地址。示例限制 FE 堆为 2 GiB，BE 进程内存上限 4 GiB，其余内存供 OS、JVM 及其他进程使用，适合试装。生产使用独立计算预算并压测。

```bash
read -rp 'Doris 主机实际固定内网 IPv4：' DORIS_HOST
python3 -c 'import ipaddress,sys; ipaddress.IPv4Address(sys.argv[1])' "$DORIS_HOST"
ip -o -4 addr show scope global | awk '{print $4}' | cut -d/ -f1 | grep -Fx "$DORIS_HOST"
test ! -f /etc/datahub-doris/credentials.env
(umask 077
 cat > /etc/datahub-doris/credentials.env <<ENV
DORIS_HOST=$DORIS_HOST
DORIS_ROOT_PASSWORD=$(openssl rand -hex 24)
DORIS_ADMIN_PASSWORD=$(openssl rand -hex 24)
DORIS_DATAHUB_PASSWORD=$(openssl rand -hex 24)
DORIS_WRITER_PASSWORD=$(openssl rand -hex 24)
ENV
)
. /etc/datahub-doris/credentials.env
pw_hash() { python3 -c 'import hashlib,sys; value=sys.stdin.buffer.read(); print("*"+hashlib.sha1(hashlib.sha1(value).digest()).hexdigest().upper())'; }
root_hash=$(printf '%s' "$DORIS_ROOT_PASSWORD" | pw_hash)
ddir=/opt/datahub/doris-4.0.8
sed -i -E '/^JAVA_OPTS_FOR_JDK_17=/s/-Xm([sx])[0-9]+[mMgG]/-Xm\12048m/g' "$ddir/fe/conf/fe.conf"
sed -i -E '/^JAVA_OPTS_FOR_JDK_17=/s/-Xmx[0-9]+[mMgG]/-Xmx512m/g' "$ddir/be/conf/be.conf"
cat >> "$ddir/fe/conf/fe.conf" <<FE
priority_networks = $DORIS_HOST/32
enable_fqdn_mode = false
meta_dir = /var/lib/datahub-doris/fe-meta
initial_root_password = $root_hash
skip_localhost_auth_check = false
force_olap_table_replication_num = 1
FE
cat >> "$ddir/be/conf/be.conf" <<BE
priority_networks = $DORIS_HOST/32
storage_root_path = /var/lib/datahub-doris/be-storage
mem_limit = 4G
BE
chmod 0640 "$ddir/fe/conf/fe.conf"
for role in fe be; do
  path="$ddir/$role"
  cat > "/etc/systemd/system/datahub-doris-$role.service" <<UNIT
[Unit]
Description=DataHub Doris $role
After=network-online.target
Wants=network-online.target
RequiresMountsFor=/var/lib/datahub-doris

[Service]
Type=simple
User=dhdoris
Group=dhdoris
WorkingDirectory=$path
Environment=JAVA_HOME=/opt/datahub/jdk17
ExecStart=/bin/bash $path/bin/start_$role.sh --console
ExecStop=/bin/bash $path/bin/stop_$role.sh --grace
LimitNOFILE=1000000
Restart=on-failure
RestartSec=10
TimeoutStopSec=120
UMask=0027

[Install]
WantedBy=multi-user.target
UNIT
done
systemctl daemon-reload
systemctl enable --now datahub-doris-fe
root_sql() { MYSQL_PWD="$DORIS_ROOT_PASSWORD" mysql --protocol=tcp -h "$DORIS_HOST" -P9030 -uroot --connect-timeout=3 "$@"; }
ready=0
for attempt in $(seq 1 100); do
  if root_sql -N -e 'SELECT 1' >/dev/null 2>&1; then ready=1; break; fi
  sleep 2
done
(( ready )) || { journalctl -u datahub-doris-fe -n 80 --no-pager; exit 1; }
admin_hash=$(printf '%s' "$DORIS_ADMIN_PASSWORD" | pw_hash)
root_sql <<SQL
SET PASSWORD FOR 'admin'@'%' = '$admin_hash';
ALTER SYSTEM ADD BACKEND '$DORIS_HOST:9050';
SQL
systemctl enable --now datahub-doris-be
ready=0
for attempt in $(seq 1 90); do
  if root_sql --batch -e 'SHOW BACKENDS' |
       awk -F '\t' -v host="$DORIS_HOST" 'NR==1{for(i=1;i<=NF;i++)c[$i]=i;next} $(c["Host"])==host && $(c["Alive"])=="true"{ok=1} END{exit !ok}'; then
    ready=1; break
  fi
  sleep 2
done
(( ready )) || { journalctl -u datahub-doris-be -n 80 --no-pager; exit 1; }
root_sql -e 'SHOW FRONTENDS\G'
root_sql -e 'SHOW BACKENDS\G'
```

FE 与 BE 的 `Alive` 应为 `true`，FE 还需 `IsMaster=true`，记下两个 `Version`。重启已注册的节点只执行 `systemctl restart datahub-doris-fe` 或 `systemctl restart datahub-doris-be`；扩容时每个新节点仅注册一次。保管 root 专属 `credentials.env`。若启动故障请先查 `journalctl`，以及 `/opt/datahub/doris-4.0.8/fe/log`、`be/log`。

## 3. 创建四个层库和受限账号

在**本次新建的 Doris** 上执行。已有集群让 DBA 先核对用户名、已有授权、数据库及网络策略，只补缺少的对象。`datahub` 用于四个层库的元数据和授权建模，`ods_writer` 只用于向已有的 ODS 表人工导入。进一步隔离时，可按库及服务分别建账号，授权以实际操作为准。密码不要填进普通 SQL 文本仓库或 DS 任意参数。

```bash
. /etc/datahub-doris/credentials.env
platform_hash=$(printf '%s' "$DORIS_DATAHUB_PASSWORD" | pw_hash)
writer_hash=$(printf '%s' "$DORIS_WRITER_PASSWORD" | pw_hash)
root_sql <<SQL
CREATE DATABASE ods;
CREATE DATABASE dwd;
CREATE DATABASE dws;
CREATE DATABASE dim;
CREATE USER 'datahub'@'%' IDENTIFIED BY PASSWORD '$platform_hash';
CREATE USER 'ods_writer'@'%' IDENTIFIED BY PASSWORD '$writer_hash';
GRANT SELECT_PRIV, LOAD_PRIV, ALTER_PRIV, CREATE_PRIV, DROP_PRIV, SHOW_VIEW_PRIV ON ods.* TO 'datahub'@'%';
GRANT SELECT_PRIV, LOAD_PRIV, ALTER_PRIV, CREATE_PRIV, DROP_PRIV, SHOW_VIEW_PRIV ON dwd.* TO 'datahub'@'%';
GRANT SELECT_PRIV, LOAD_PRIV, ALTER_PRIV, CREATE_PRIV, DROP_PRIV, SHOW_VIEW_PRIV ON dws.* TO 'datahub'@'%';
GRANT SELECT_PRIV, LOAD_PRIV, ALTER_PRIV, CREATE_PRIV, DROP_PRIV, SHOW_VIEW_PRIV ON dim.* TO 'datahub'@'%';
GRANT SELECT_PRIV, LOAD_PRIV ON ods.* TO 'ods_writer'@'%';
SHOW GRANTS FOR 'datahub'@'%';
SHOW GRANTS FOR 'ods_writer'@'%';
SQL
MYSQL_PWD="$DORIS_DATAHUB_PASSWORD" mysql --protocol=tcp -h "$DORIS_HOST" -P9030 -udatahub -e 'SHOW DATABASES'
```

上面的 `SELECT_PRIV/LOAD_PRIV` 满足普通查询和导入。某些需要查目录、物理对象身份或 Stream Load 版本的 DB Switch 操作另有明确权限要求；读取具体失败信息并按操作授权，不用 root 作为平台或 Worker 连接。[项目本地分层库权限与真实验收记录](../../deploy/doris-local/README.md)

## 4. 在数据中台登记层库和 ODS 路由（两种部署共用）

1. 应用启动并完成管理员初始化后，进入平台数据源/数据库连接管理。分别新建四条连接，类型选择 **Doris**，用途选择 **中台库**，状态设为启用。命名为 `ODS 原始层`、`DWD 明细层`、`DWS 汇总层`、`DIM 维度层`。数据库名分别填 `ods`、`dwd`、`dws`、`dim`，Schema 可留空。端口填 9030，使用建模账号；Linux 版填 DataForge 可达的 FE 固定内网地址，Docker 版填容器可达的集群地址。
2. 每条连接分别执行「测试连接」、保存、打开详情获取表信息，并在生产记录中保存 **DataHub 连接 ID**。这些 ID 由生产数据库分配。对接已有仓库时，也要把备份恢复后的平台连接指向正确的实例。
3. **在线填报的 ODS 目标**使用 `yudao.dataforge.fill.ods-database-id`。填写上一步 `ods` 对应的十进制 ID，服务端会核对该连接已启用且用途为中台库，并为新建填报表规范化 `ods_` 表名前缀。先完成连接登记再启用填报。仅设置默认 ODS 连接不代表该产品已满足所有填报操作的事务能力，应独立测试表发布、数据提交及绑定规则。[填报目标的服务端契约](../../yudao-module-dataforge/yudao-module-dataforge-server/src/main/java/cn/iocoder/yudao/module/dataforge/service/filltable/FillTableServiceImpl.java)
4. **整库同步**在创建向导中明确选择实际源和目标连接，写入 Doris 时目标可选已经登记的 ODS。**物理模型发布**须选择对应层库，并检查引擎、表的键模型、分桶、分区和副本。业务库连接、数仓连接、DS 数据源 ID 是三类独立配置。各绑定都使用各自系统实际生成的 ID。

在应用宿主机的 root Bash 执行；示例在共用手册生成的服务属性文件末尾新增这一个键。若该键已在生产配置中心管理，请在原配置源更新它。Docker 和 Linux 的生产属性宿主机路径一致。应用重新加载后打开「在线填报 → 新增」检查回显的目标连接。

```bash
read -rp '平台中 ODS Doris 连接的实际十进制 ID：' ODS_ID
[[ "$ODS_ID" =~ ^[1-9][0-9]{0,18}$ ]]
prop=/etc/datahub/services/dataforge/application-prod.properties
test -s "$prop"
if grep -q '^yudao\.dataforge\.fill\.ods-database-id=' "$prop"; then
  sed -i "s/^yudao\.dataforge\.fill\.ods-database-id=.*/yudao.dataforge.fill.ods-database-id=$ODS_ID/" "$prop"
else
  printf '\nyudao.dataforge.fill.ods-database-id=%s\n' "$ODS_ID" >> "$prop"
fi
```

Linux 执行 `systemctl restart datahub@dataforge`；Docker 按 [Docker 主手册](docker.md) 的 Compose 项目路径重建或重启 `dataforge`，核查载入的文件。云上的 Nacos 远程配置如覆盖同名键，应保持两者一致。

## 5. 验收 SQL 查询与真实 Stream Load（两种部署共用）

使用能访问 FE 的 MySQL 客户端。在**与 Worker 相同的网络**执行导入，或者按 Docker 手册在相同网络启动验收客户端。下例在 ODS 创建唯一命名的空测试表，写两行已知数据、检查导入回执再查行数和金额。有生产表建模权限的账号创建表，只有 ODS 读写权限的账号导入。通过私网直连专用 FE/BE；跨不受信网络时由 DBA 开启并验证相应加密通道。测试使用临时操作目录和由 FE 返回的可信集群重定向地址。已有集群请把样例副本数改为自身策略。

```bash
set -euo pipefail
read -rp '本客户端可达的 FE 主机名或 IP（不含端口）：' FE_HOST
read -rp '库的副本数（单 BE 输入 1，三副本生产输入 3）：' COPIES
[[ "$COPIES" =~ ^[1-9][0-9]?$ ]]
probe="ods_install_$(date -u +%Y%m%d%H%M%S)_$(openssl rand -hex 3)"
mysql --protocol=tcp -h "$FE_HOST" -P9030 -udatahub -p <<SQL
CREATE TABLE ods.$probe (
  id BIGINT NOT NULL,
  amount INT NOT NULL
) ENGINE=OLAP DUPLICATE KEY(id)
DISTRIBUTED BY HASH(id) BUCKETS 1
PROPERTIES ("replication_num"="$COPIES");
SQL
probe_dir=$(mktemp -d)
printf '1,7\n2,11\n' > "$probe_dir/sample.csv"
read -rp 'ODS 导入用户名（Linux 示例为 ods_writer，请填写实际账号）：' LOAD_USER
curl --fail --show-error --silent --location-trusted --max-redirs 1 --proto '=http,https' --proto-redir '=http,https' \
  --user "$LOAD_USER" --header 'Expect: 100-continue' --header 'format: csv' --header 'column_separator: ,' \
  --header "label: $probe" --header 'strict_mode: true' --header 'max_filter_ratio: 0' \
  --upload-file "$probe_dir/sample.csv" --output "$probe_dir/receipt.json" \
  "http://$FE_HOST:8030/api/ods/$probe/_stream_load"
jq '{Status,Label,TxnId,NumberTotalRows,NumberLoadedRows,NumberFilteredRows,Message}' "$probe_dir/receipt.json"
jq -e '.Status=="Success" and .NumberTotalRows==2 and .NumberLoadedRows==2 and .NumberFilteredRows==0' "$probe_dir/receipt.json"
result=$(mysql --protocol=tcp -h "$FE_HOST" -P9030 -u"$LOAD_USER" -p -N -B \
  -e "SELECT COUNT(*), SUM(amount) FROM ods.$probe")
[[ "$result" = $'2\t18' ]]
printf '验收通过，表 ods.%s，2 行，合计 18，回执在 %s\n' "$probe" "$probe_dir/receipt.json"
```

`curl --user` 与 `mysql -p` 会提示输入该账号密码，终端输入不回显。若返回 `Publish Timeout` 或 `Label Already Exists`，先用原标签查状态、按样例表核对数据，再决定如何处理。不要为同一批追加数据直接换标签重发。成功的表和回执可保留到交付验收；需要清理时只处理打印出来的那张专用验收表。[官方 Stream Load 返回字段与重试语义](https://doris.apache.org/docs/4.x/data-operate/import/import-way/stream-load-manual/)

## 6. 验收从数据中台经 DS 到 Doris

> **本节的 DataX 步骤已停用：** 整库同步已统一由 SeaTunnel Zeta 执行，向导不再提供 DataX。新任务写入 Doris 的 Worker 安装、连接绑定（`dorisFeNodes`）、表模型和类型要求见 [SeaTunnel 整库同步部署说明](../../deploy/dolphinscheduler-local/FULL_SYNC_SEATUNNEL.md)；验收思路不变：用一张行数已知的源表和一张空的 Doris 目标表手动运行一次，在 DS 实例中查看 `SEATUNNEL` 节点，再到 Doris 核对行数。平台不再保留 DataX 的整库同步任务，下面的步骤仅供回收 Worker 上的旧程序时参考。

1. 完成 [DS 与任务插件部署](dolphinscheduler.md) 中的 DataX Doris 步骤。Worker 需具备 `/opt/datax`、相应 reader、`doriswriter`、`/opt/java/openjdk/bin/java`、Python 3.8+ 和受管 `/opt/datahub/datax/bin/run`。给可执行的组配置 `datax-doris-worker-groups`，给已经挂载真实绑定的源、目标 ID 配置 `datax-doris-database-ids`。
2. 在 Worker 的只读 `/opt/datahub/datax/conf/connections.json` 绑定实际源与 Doris 目标 ID；`datax.<Doris目标ID>.dorisLoadUrls` 填同一集群**FE** 的 `host:8030`。DS 和 DataForge 接收任务参数中的编号和投影，密码保存在受管 Worker 文件。先验证 Worker 到 FE SQL/HTTP、再验证 Worker 到所有返回的 BE HTTP 地址。
3. 按 DS 手册的样例源和新建的空目标表，在「整库同步 → 新增」选择 **DataX → 手工执行**，选择刚登记的 Doris ODS 目标，并选择已绑定的 Worker 组。打开 DS 实例查看节点日志，核对读取数、写入数和错误数，并在 Doris 执行 `SELECT COUNT(*)` 加业务字段合计。记录 DataHub 任务 ID、DS 实例 ID 和 Worker 地址。
4. 这个 DataX Doris 实现使用受管 Shell 节点启动 DataX，可以从日志核实 `doriswriter` 的实际工作。原生 `DBSWITCH` 节点有自己的插件、运行程序、数据库产品组合和键语义。第 5 节直接导入成功只证明仓储网络、认证和表可写，验收整库同步还要取得本节的 DS 实例证据。[项目中的 DataX Doris 绑定与限制](../../deploy/dolphinscheduler-local/README.md#datax-写入-doris)

现场故障可从以下证据定位。

| 症状 | 检查 |
| --- | --- |
| 9030 查得出表，导入连接超时 | 从 Worker 网络测试 FE:8030，以及 `SHOW BACKENDS` 中每个在线 BE 的 Host 与 HttpPort。注册成其他机器的环回地址或仅有容器可见的地址会让重定向失败 |
| BE 不上线、建表报告副本不足 | `journalctl -u datahub-doris-be`、`SHOW BACKENDS`、磁盘路径权限、空闲空间、swap、mmap 和实际 Alive 的节点数。单副本仅用于明确接受风险的试装 |
| UI 中找不到 ODS 或任务不支持目标 | 核对连接类型、启用状态、用途中台库、实际 DataHub ID，Worker 分组和源/目标 ID 双端绑定，以及目标是否已有普通 Duplicate Key 表 |
| DB Switch 提示版本或结构能力不匹配 | 对照 FE 和所有 BE 的精确 `Version`、驱动、目标键及字段类型。切换 Doris 版本须重验能力矩阵；保留 DS 终态与目标表实际内容作为证据 |
| 系统重启后数仓为空 | 先核对挂载点和集群身份。FE 元数据位于 `/var/lib/datahub-doris/fe-meta`，BE 存储在 `/var/lib/datahub-doris/be-storage`。按备份方案恢复原元数据、数据及凭据；不要在原集群路径重新做首装注册 |

**现场记录**。仓库留有 Doris 4.0.8 单 FE/BE 的真实验收：四库建表和查询、项目原生 Stream Load 的 4 行数据回读，以及容器重建后的持久性均有记录。以上 Linux 手册的命令用于在新目标环境取得该机器自己的证据。[已有验收数据](../../deploy/doris-local/README.md#本次验证记录)
