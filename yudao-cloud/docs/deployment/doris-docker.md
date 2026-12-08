# 数据仓库 · Docker 部署 Apache Doris 4.0.8

在 [Docker 主手册](docker.md) 第 3 节创建 `datahub` 网络之后执行。**Doris 是本项目的数仓，PostgreSQL 是平台元数据库，两者都需要。** 本章交付一台 Linux 主机上的 1 FE + 1 BE。FE 提供 SQL 和导入入口，BE 存储数据并接收 Stream Load。项目 DB Switch 写入器对 FE、BE 报出的构建版本有精确准入，示例固定到仓库使用的 4.0.8 镜像摘要。

此拓扑只有一份数据，适合首装和验收。生产要求单节点故障后继续提供服务时，使用分布在不同主机的 3 个可选举 FE 和至少 3 个 BE，设置与可用 BE 数量匹配的数据副本，使用企业私有 DNS 与可路由地址。Docker 的本机 bridge 不能直接跨主机复用；外部 Worker、数据库客户端必须能访问 FE 及每一个可能被重定向到的 BE。这种情况下直接接入已规划的集群，跳到[四层数仓绑定与验收](doris.md)。[Doris 环境与容量要求](https://doris.apache.org/docs/4.x/install/preparation/env-checking/) · [Stream Load 工作方式](https://doris.apache.org/docs/4.x/data-operate/import/import-way/stream-load-manual/)

## 1. 准备主机、密码、存储和网络

在目标 Ubuntu 的 root Bash 执行。**为 Doris 额外预留** FE 8 GiB、BE 16 GiB，以及 FE 元数据盘和容纳业务数据及 Compaction 的 BE 数据盘。平台与 DS 也同机时计入总资源。先确认 Docker 数据目录位于预期的持久化磁盘，系统重启后会自动挂载。要将 FE 和 BE 分盘存放，可把后面 Compose 里 `fe-meta`、`be-storage` 的挂载源分别替换为已经创建的宿主机绝对路径，再首次启动。

```bash
set -euo pipefail
set +H
docker network inspect datahub --format '{{json .IPAM.Config}}'
docker info --format 'Docker 数据目录 {{.DockerRootDir}}'
df -h "$(docker info --format '{{.DockerRootDir}}')"
free -h
swapon --show
if [[ -n "$(swapon --noheadings --show=NAME)" ]]; then
  echo 'Doris BE 启动要求关闭 swap。请在内存充足的维护窗口停用 swap 并同步持久化设置，之后再运行本节。'
  exit 1
fi
if (( $(sysctl -n vm.max_map_count) < 2000000 )); then
  echo 'vm.max_map_count = 2000000' >/etc/sysctl.d/91-datahub-doris.conf
  sysctl -p /etc/sysctl.d/91-datahub-doris.conf
fi
backend=/opt/datahub/src/yudao-cloud
dir=/opt/datahub/doris-compose
test ! -e "$dir/.env"
install -d -m 0700 "$dir"
cd "$dir"
install -m 0644 "$backend/docs/deployment/docker/doris-compose.yaml" compose.yaml
install -m 0755 "$backend/docs/deployment/docker/doris-start.sh" doris-start.sh
install -m 0700 "$backend/deploy/doris-local/init.py" prepare-credentials.py
python3 prepare-credentials.py --prepare-only
printf 'DORIS_ODS_WRITER_PASSWORD=%s\n' "$(openssl rand -hex 24)" >>.env
cat >>.env <<'EOF'
DORIS_FE_IP=172.30.75.30
DORIS_BE_IP=172.30.75.31
EOF
chmod 0600 .env
```

如主手册改了网段，在首次启动之前将 `.env` 中两个 IP 改成对应网段的保留地址。FE 选用独立 IP，例如 `.30`，BE 选用另一个 IP，例如 `.31`。默认组网与访问关系如下：

| 入口 | 容器网络地址 | 用途 |
| --- | --- | --- |
| FE SQL | `doris-fe:9030` | 平台登记 Doris 产品的 JDBC 连接，MySQL 协议 |
| FE HTTP | `doris-fe:8030` | 整库同步连接绑定的 `dorisFeNodes` 以及 Stream Load |
| BE HTTP | `172.30.75.31:8040` | Worker 跟随 FE 重定向后，实际发送数据 |
| BE 心跳 | `172.30.75.31:9050` | FE 注册和管理 BE，单实例模板中的固定地址 |

数据库端口保留在私网。服务器上的运维命令通过容器进入，运维电脑可 SSH 登录服务器执行。用户名、口令保存在 `$dir/.env` 的 root 私有文件中。

## 2. 生成配置并启动 FE

下列命令从固定版本的镜像导出原始配置，保留其 Java、GC 和其他启动默认值，修改当前拓扑所需的参数。在 **全新数据卷** 上使用。如果已有 Doris 元数据，请保留其节点身份和原凭据，按对应版本的扩容或恢复流程接入。

```bash
cd /opt/datahub/doris-compose
. ./.env
docker compose config --quiet
FE_IMAGE=$(docker compose config --format json | jq -er '.services["doris-fe"].image')
BE_IMAGE=$(docker compose config --format json | jq -er '.services["doris-be"].image')
docker compose pull
umask 077
docker run --rm --network none --entrypoint cat "$FE_IMAGE" /opt/apache-doris/fe/conf/fe.conf >fe.conf
docker run --rm --network none --entrypoint cat "$BE_IMAGE" /opt/apache-doris/be/conf/be.conf >be.conf
sed -Ei 's/-Xmx[0-9]+[kKmMgG]/-Xmx4096m/g;s/-Xms[0-9]+[kKmMgG]/-Xms2048m/g' fe.conf
cat >>fe.conf <<EOF

priority_networks = $DORIS_FE_IP/32
enable_fqdn_mode = false
initial_root_password = $DORIS_ROOT_PASSWORD_HASH
skip_localhost_auth_check = false
force_olap_table_replication_num = 1
EOF
cat >>be.conf <<EOF

priority_networks = $DORIS_BE_IP/32
mem_limit = 75%
EOF
docker compose up -d doris-fe
doris_sql() {
  MYSQL_PWD="$DORIS_ROOT_PASSWORD" docker compose exec -T -e MYSQL_PWD doris-fe \
    mysql --protocol=tcp -h doris-fe -P9030 -u root --batch "$@"
}
for i in {1..90}; do
  if doris_sql -e 'SELECT 1' >/dev/null 2>&1; then break; fi
  sleep 3
done
doris_sql -e 'SELECT 1'
```

首次 FE 启动后立即设置内置 `admin` 的密码，再注册 BE。下列哈希格式和本仓库 `deploy/doris-local/init.py` 一致。口令变更只针对本次新建的实例。

```bash
mysql_hash() {
  python3 -c 'import sys,hashlib; v=sys.stdin.buffer.read(); print("*"+hashlib.sha1(hashlib.sha1(v).digest()).hexdigest().upper())'
}
admin_hash=$(printf '%s' "$DORIS_ADMIN_PASSWORD" | mysql_hash)
printf "SET PASSWORD FOR 'admin'@'%%' = '%s';\n" "$admin_hash" | doris_sql
doris_sql -e 'SHOW FRONTENDS'
doris_sql -e "ALTER SYSTEM ADD BACKEND '$DORIS_BE_IP:9050'"
docker compose up -d doris-be
for i in {1..90}; do
  if doris_sql -e 'SHOW BACKENDS' | awk -F '\t' -v ip="$DORIS_BE_IP" '
    NR == 1 {for (i=1;i<=NF;i++) c[$i]=i;next}
    $c["Host"]==ip && $c["Alive"]=="true" {ok=1} END{exit !ok}'; then break; fi
  sleep 3
done
for pair in "FRONTENDS:$DORIS_FE_IP" "BACKENDS:$DORIS_BE_IP"; do
  doris_sql -e "SHOW ${pair%:*}" | awk -F '\t' -v ip="${pair#*:}" '
    NR==1 {for(i=1;i<=NF;i++) c[$i]=i; next}
    $c["Host"]==ip {print $c["Host"],$c["Alive"],$c["Version"];
      if($c["Alive"]=="true" && $c["Version"]=="doris-4.0.8-rc02-bc8ea1bac6d") ok=1}
    END{exit !ok}'
done
```

两个命令应分别显示 FE 和 BE 自己的私网 IP、`true` 及完全相同的版本。若已注册过 BE，先 `SHOW BACKENDS` 核对已有记录，跳过重复的 `ADD BACKEND`。看到 `127.0.0.1` 或 BE 为 `false` 时，请先检查注册 IP、主机参数、卷以及 `docker compose logs --tail=100 doris-be`，再接入业务。

## 3. 建四层库并为平台和同步引擎授权

这里执行 Doris SQL，仅作用于本次部署的数仓。使用两个有明确用途的业务账号。平台已有建模发布能力需要在四个分层库读取、建表、修改和按授权删除对象。整库任务只写 ODS 时，在 Worker 上绑定独立的 `ods_writer`。

```bash
app_hash=$(printf '%s' "$DORIS_DATAHUB_PASSWORD" | mysql_hash)
writer_hash=$(printf '%s' "$DORIS_ODS_WRITER_PASSWORD" | mysql_hash)
{
  printf "CREATE USER 'datahub'@'%%' IDENTIFIED BY PASSWORD '%s';\n" "$app_hash"
  printf "CREATE USER 'ods_writer'@'%%' IDENTIFIED BY PASSWORD '%s';\n" "$writer_hash"
  for db in ods dwd dws dim; do
    printf "CREATE DATABASE IF NOT EXISTS %s;\n" "$db"
    printf "GRANT SELECT_PRIV,LOAD_PRIV,ALTER_PRIV,CREATE_PRIV,DROP_PRIV,SHOW_VIEW_PRIV ON %s.* TO 'datahub'@'%%';\n" "$db"
  done
  printf "GRANT SELECT_PRIV,LOAD_PRIV ON ods.* TO 'ods_writer'@'%%';\n"
} | doris_sql
doris_sql -e "SHOW GRANTS FOR 'ods_writer'@'%'"
MYSQL_PWD="$DORIS_DATAHUB_PASSWORD" docker compose exec -T -e MYSQL_PWD doris-fe \
  mysql -h doris-fe -P9030 -u datahub -e 'SHOW DATABASES'
```

看到 `ods`、`dwd`、`dws`、`dim` 后，继续 [Doris 数仓接入和四层配置](doris.md)。Docker 中四条连接使用同一个 FE 主机 `doris-fe`、端口 `9030`，每条选择各自物理库，例如 ODS 的 JDBC URL 为 `jdbc:mysql://doris-fe:9030/ods`。源/目标连接 ID 使用本环境在数据中台中实际保存的编号。DB Switch 具体能力包括独立的版本、拓扑和权限检查；如果某个写入计划需要额外诊断权限，先按该计划提示和[项目适配说明](../doris-warehouse-adaptation.md)逐项核对，保留平台管理员与 Worker 执行身份的区分。

## 4. 从客户端网络验证 Stream Load

在本次新建的 ODS 里创建独立验收表，用受限的 `ods_writer` 从业务容器所在的网络实际导入 2 行。为便于复核，表名每次带时间戳，不覆盖已有业务表。下段先取出 FE 的重定向头，仅向刚刚验收通过的 BE 发送文件和凭据。

```bash
cd /opt/datahub/doris-compose
probe_table=dh_install_$(date -u +%Y%m%d%H%M%S)
doris_sql -e "CREATE TABLE ods.$probe_table (id BIGINT NOT NULL, name VARCHAR(32)) DUPLICATE KEY(id) DISTRIBUTED BY HASH(id) BUCKETS 1 PROPERTIES ('replication_num'='1')"
probe=$(mktemp -d)
chmod 0700 "$probe"
printf 'machine doris-fe login ods_writer password %s\nmachine %s login ods_writer password %s\n' \
  "$DORIS_ODS_WRITER_PASSWORD" "$DORIS_BE_IP" "$DORIS_ODS_WRITER_PASSWORD" >"$probe/netrc"
chmod 0600 "$probe/netrc"
printf '1,A\n2,B\n' >"$probe/input.csv"
load_path="/api/ods/$probe_table/_stream_load"
run_curl() {
  docker run --rm --network datahub --user 0:0 -v "$probe:/probe:ro" curlimages/curl:8.12.1 \
    --netrc-file /probe/netrc --connect-timeout 5 --max-time 60 -sS "$@"
}
location=$(run_curl -D - -o /dev/null -T /probe/input.csv -H 'Expect: 100-continue' \
  "http://doris-fe:8030$load_path" | awk 'tolower($1)=="location:" {gsub(/\r/,"",$2); print $2}')
case "$location" in "http://$DORIS_BE_IP:8040$load_path"*) ;; *) echo 'FE 重定向地址不符合本实例配置'; exit 1 ;; esac
run_curl -f -T /probe/input.csv -H 'Expect: 100-continue' -H 'column_separator:,' \
  -H "label: $probe_table" "$location" | jq -e '{Status, NumberLoadedRows, NumberFilteredRows} | select(.Status=="Success" and .NumberLoadedRows==2 and .NumberFilteredRows==0)'
doris_sql -e "SELECT id,name FROM ods.$probe_table ORDER BY id"
rm -f "$probe/netrc" "$probe/input.csv"
rmdir "$probe"
```

预期返回 `Success`、成功 2 行、过滤 0 行，SQL 查询显示 `1 A`、`2 B`。平台和 DS 服务均已启动后，在它们的实际网络命名空间中再核对 FE 和 BE HTTP 连通性。业务网络跨多台主机时，每台候选 Worker 都做一次。

```bash
df_id=$(datahub-compose ps -q dataforge)
ds_id=$(docker compose -f /opt/datahub/ds-compose/compose.yaml ps -q ds-worker)
for id in "$df_id" "$ds_id"; do
  test -n "$id"
  for target in doris-fe:8030 "$DORIS_BE_IP:8040"; do
    docker run --rm --network "container:$id" curlimages/curl:8.12.1 --connect-timeout 5 \
      --max-time 10 -sS -o /dev/null -w "$target HTTP %{http_code}\n" "http://$target/"
  done
done
```

有 HTTP 响应代表监听端口可达，实际授权和数据写入以上面的两行核对为准。最后回到 [DS 整库同步验收](dolphinscheduler.md#4-把-ds-登记到-dataforge-并验收整库同步) 在向导跑真实任务，Doris 目标的连接绑定把 `dorisFeNodes` 填为 `doris-fe:8030`。

## 5. 保存与恢复

- `docker compose stop` 与 `docker compose start` 在 `/opt/datahub/doris-compose` 执行。先停业务写入和运行中的任务，再维护 BE、FE，恢复时先 FE、后 BE，重新核对 `SHOW BACKENDS`。
- 长期保存 `.env`、配置、Compose 文件与挂载卷的备份。数据和 FE 元数据需在同一恢复点保持一致。为 Doris 配置独立远端仓库做业务库快照，或在完全停写停机后对 FE 和 BE 的持久盘做一致的备份；在另一套隔离实例演练恢复。删除命名卷会删除数据。
- 扩为三副本时，规划有实际路由的跨主机地址并新增 BE；移除验收示例中的 `force_olap_table_replication_num=1`，调整已有表的副本设置并核验副本已分布于不同主机。仅提高新表默认副本数不会修复旧表的单副本风险。
