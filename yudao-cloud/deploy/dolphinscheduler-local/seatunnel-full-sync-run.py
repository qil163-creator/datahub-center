#!/usr/bin/python3
"""从 DolphinScheduler 原生 SeaTunnel 节点启动受管批任务：JDBC 读取，写入 JDBC 目标或 Doris。"""

import json
import os
from pathlib import Path
import re
import signal
import subprocess
import sys
import tempfile
from urllib.parse import parse_qsl, unquote, urlsplit
import uuid


SEATUNNEL_HOME = Path("/opt/seatunnel")
JAVA_HOME = Path("/opt/java17")
BINDINGS_FILE = Path("/opt/datahub/seatunnel/conf/connections.json")
DRIVERS = {
    "POSTGRESQL": ("postgresql", "org.postgresql.Driver", 5432),
    "MYSQL": ("mysql", "com.mysql.cj.jdbc.Driver", 3306),
    "MARIADB": ("mariadb", "org.mariadb.jdbc.Driver", 3306),
}
# Doris 只作为目标：数据经 FE 的 HTTP 端口 Stream Load 导入，绑定里的 JDBC 地址只用来核对库名和查询端口。
DORIS = "DORIS"
DORIS_QUERY = ("mysql", None, 9030)
FE_NODE = re.compile(r"(?:[A-Za-z0-9.-]+|\[[0-9a-fA-F:]+\]):([0-9]{1,5})")
PLAN_FIELDS = {
    "sourceDatabaseId", "targetDatabaseId", "sourceProduct", "targetProduct", "sourceSchema",
    "sourceTable", "targetSchema", "targetTable", "columns", "batchSize", "upsertKeys",
}
IDENTIFIER = re.compile(r"[A-Za-z_][A-Za-z0-9_]{0,62}")
DATABASE_ID = re.compile(r"[1-9][0-9]{0,18}")
REQUEST_ID = re.compile(r"full_sync_request_id=RUN:[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
LOGGING = """status = warn
name = DataHubSeaTunnelWorker
appender.console.type = Console
appender.console.name = console
appender.console.layout.type = PatternLayout
appender.console.layout.pattern = %p %c - %m%n
rootLogger.level = info
rootLogger.appenderRef.console.ref = console
"""
HAZELCAST = """hazelcast:
  cluster-name: {cluster}
  network:
    port:
      port: 15801
      auto-increment: true
    interfaces:
      enabled: true
      interfaces:
        - 127.0.0.1
    join:
      auto-detection:
        enabled: false
      multicast:
        enabled: false
      tcp-ip:
        enabled: false
    rest-api:
      enabled: false
"""
ENGINE = """seatunnel:
  engine:
    http:
      enable-http: false
    checkpoint:
      storage:
        type: localfile
        plugin-config:
          namespace: {checkpoint}
    telemetry:
      logs:
        scheduled-deletion-enable: false
"""


class InvalidPlan(ValueError):
    pass


def unique_fields(entries):
    result = {}
    for key, value in entries:
        if key in result:
            raise InvalidPlan("配置包含重复字段")
        result[key] = value
    return result


def read_json(path, max_bytes):
    with path.open("rb") as handle:
        raw = handle.read(max_bytes + 1)
    if len(raw) > max_bytes:
        raise InvalidPlan("配置文件超过大小上限")
    return json.loads(raw, object_pairs_hook=unique_fields)


def identifier(value):
    return isinstance(value, str) and IDENTIFIER.fullmatch(value) is not None


def identifiers(value, minimum, maximum):
    return (isinstance(value, list) and minimum <= len(value) <= maximum
            and all(identifier(item) for item in value) and len(set(value)) == len(value))


def validate_plan(plan):
    if not isinstance(plan, dict) or plan.keys() != PLAN_FIELDS:
        raise InvalidPlan("同步计划字段无效")
    for side in ("source", "target"):
        database_id = plan[side + "DatabaseId"]
        if not isinstance(database_id, str) or not DATABASE_ID.fullmatch(database_id) or int(database_id) >= 2**63:
            raise InvalidPlan("同步计划的数据源编号无效")
        product = plan[side + "Product"]
        if not isinstance(product, str) or product not in DRIVERS and (side == "source" or product != DORIS):
            raise InvalidPlan("同步计划的数据库产品无效")
        if not identifier(plan[side + "Schema"]) or not identifier(plan[side + "Table"]):
            raise InvalidPlan("同步计划的库名或表名无效")
    if not identifiers(plan["columns"], 1, 1600):
        raise InvalidPlan("字段列表无效")
    # 空列表表示追加；周期任务由平台按目标表主键给出写入键，键必须来自同步字段。
    keys = plan["upsertKeys"]
    if not identifiers(keys, 0, len(plan["columns"])) or not set(keys) <= set(plan["columns"]):
        raise InvalidPlan("按主键写入的键字段无效")
    if type(plan["batchSize"]) is not int or not 1 <= plan["batchSize"] <= 10000:
        raise InvalidPlan("批次大小须为 1 至 10000")


def connection(bindings, plan, side):
    product = plan[side + "Product"]
    schema = plan[side + "Schema"]
    binding = bindings.get(plan[side + "DatabaseId"])
    if not isinstance(binding, dict) or binding.get("product") != product:
        raise InvalidPlan("Worker 未配置与计划产品匹配的数据连接")
    schemas = binding.get("schemas")
    if not identifiers(schemas, 1, 256) or schema not in schemas:
        raise InvalidPlan("Worker 绑定未授权此物理库或模式")
    url, username, password = (binding.get(key) for key in ("jdbcUrl", "username", "password"))
    if not isinstance(username, str) or not username.strip() or not isinstance(password, str):
        raise InvalidPlan("Worker 连接凭据不完整")
    scheme, driver, default_port = DORIS_QUERY if product == DORIS else DRIVERS[product]
    if not isinstance(url, str) or not url.startswith("jdbc:") or any(ord(ch) < 33 for ch in url):
        raise InvalidPlan("Worker JDBC 地址无效")
    address = urlsplit(url[5:])
    if (address.scheme != scheme or not address.hostname or address.username is not None
            or address.password is not None or address.fragment or not address.path.startswith("/")
            or not address.path[1:] or product != "POSTGRESQL" and address.path != "/" + schema):
        raise InvalidPlan("Worker JDBC 地址与发布计划不符")
    if any(key.lower() in {"user", "username", "password", "passwd"} for key, _ in parse_qsl(address.query)):
        raise InvalidPlan("Worker 凭据须独立于 JDBC 地址")
    database_path = unquote(address.path, errors="strict")
    endpoint = (scheme, address.hostname.lower().rstrip("."), address.port or default_port, database_path, schema)
    if product == DORIS:
        return doris_sink(binding, plan, address.port or default_port, username, password), endpoint
    return {"plugin_name": "Jdbc", "url": url, "driver": driver, "username": username, "password": password}, endpoint


def doris_sink(binding, plan, query_port, username, password):
    nodes = binding.get("dorisFeNodes")
    if not isinstance(nodes, list) or not 1 <= len(nodes) <= 16:
        raise InvalidPlan("Worker 未配置 Doris FE 的 HTTP 地址")
    for node in nodes:
        matched = FE_NODE.fullmatch(node) if isinstance(node, str) else None
        if matched is None or not 1 <= int(matched.group(1)) <= 65535:
            raise InvalidPlan("Doris FE 的 HTTP 地址须使用主机和端口")
    # 开启两阶段提交，数据在 SeaTunnel 提交后才对查询可见；标签前缀每次运行唯一，重跑不会撞上旧标签。
    # 严格模式加零容错：任何一行转换失败都让导入失败，而不是把值写成 NULL。
    # 表模型由平台在发布时核对：DUPLICATE KEY 表追加，UNIQUE KEY 表由 Doris 按键覆盖，这里不需要写入键。
    return {"plugin_name": "Doris", "fenodes": ",".join(nodes), "query-port": query_port,
            "username": username, "password": password,
            "database": plan["targetSchema"], "table": plan["targetTable"],
            "sink.label-prefix": "dh_fs_" + uuid.uuid4().hex, "sink.enable-2pc": True, "sink.max-retries": 0,
            "doris.batch.size": plan["batchSize"],
            "schema_save_mode": "ERROR_WHEN_SCHEMA_NOT_EXIST", "data_save_mode": "APPEND_DATA",
            "doris.config": {"format": "json", "read_json_by_line": "true",
                             "strict_mode": "true", "max_filter_ratio": "0"}}


def quote(product, name):
    delimiter = '"' if product == "POSTGRESQL" else "`"
    return f"{delimiter}{name}{delimiter}"


def table_sql(plan, side):
    product = plan[side + "Product"]
    return ".".join(quote(product, plan[side + suffix]) for suffix in ("Schema", "Table"))


def sink_statement(plan):
    product = plan["targetProduct"]
    columns = plan["columns"]
    keys = plan["upsertKeys"]
    projection = ", ".join(quote(product, name) for name in columns)
    values = ", ".join("?" for _ in columns)
    statement = f"INSERT INTO {table_sql(plan, 'target')} ({projection}) VALUES ({values})"
    if not keys:
        return statement
    # 占位符只出现在 VALUES 中并与字段一一对应，冲突分支引用待写入行，不增加参数。
    updates = [quote(product, name) for name in columns if name not in keys]
    if product == "POSTGRESQL":
        conflict = ", ".join(quote(product, name) for name in keys)
        action = ("DO UPDATE SET " + ", ".join(f"{name} = EXCLUDED.{name}" for name in updates)
                  if updates else "DO NOTHING")
        return f"{statement} ON CONFLICT ({conflict}) {action}"
    # MySQL 系产品没有只针对主键的冲突子句；全部字段都是主键时用自赋值保持原行。
    first_key = quote(product, keys[0])
    assignments = [f"{name} = VALUES({name})" for name in updates] or [f"{first_key} = {first_key}"]
    return f"{statement} ON DUPLICATE KEY UPDATE {', '.join(assignments)}"


def make_job(plan, bindings):
    if not isinstance(bindings, dict):
        raise InvalidPlan("Worker 数据连接配置无效")
    source, source_endpoint = connection(bindings, plan, "source")
    sink, target_endpoint = connection(bindings, plan, "target")
    if source_endpoint == target_endpoint and plan["sourceTable"] == plan["targetTable"]:
        raise InvalidPlan("来源和目标是同一个物理表")
    source_projection = ", ".join(quote(plan["sourceProduct"], name) for name in plan["columns"])
    source["query"] = f"SELECT {source_projection} FROM {table_sql(plan, 'source')}"
    if plan["targetProduct"] != DORIS:
        sink.update({"query": sink_statement(plan), "batch_size": plan["batchSize"], "max_retries": 0,
                     "schema_save_mode": "IGNORE", "data_save_mode": "APPEND_DATA"})
    return {"env": {"job.mode": "BATCH", "parallelism": 1, "job.retry.times": 0},
            "source": [source], "transform": [], "sink": [sink]}


def run_engine(config, work):
    stopped = False

    def request_stop(_signum, _frame):
        nonlocal stopped
        stopped = True

    for signum in (signal.SIGTERM, signal.SIGINT):
        signal.signal(signum, request_stop)
    log_config = work / "log4j2.properties"
    log_config.write_text(LOGGING, encoding="utf-8")
    hazelcast = work / "hazelcast.yaml"
    hazelcast.write_text(HAZELCAST.format(cluster=work.name), encoding="utf-8")
    engine = work / "seatunnel.yaml"
    engine.write_text(ENGINE.format(checkpoint=work / "checkpoint"), encoding="utf-8")
    options = (f"-Dlog4j2.configurationFile={log_config} -Dseatunnel.logs.path={work} "
               "-Xms128m -Xmx512m -XX:ActiveProcessorCount=4 -XX:-HeapDumpOnOutOfMemoryError")
    command = [str(SEATUNNEL_HOME / "bin/seatunnel.sh"), "--config", str(config), "-m", "local",
               f"-DJvmOption={options}"]
    environment = {"SEATUNNEL_HOME": str(SEATUNNEL_HOME), "JAVA_HOME": str(JAVA_HOME),
                   "HAZELCAST_CONFIG": str(hazelcast), "SEATUNNEL_CONFIG": str(engine),
                   "PATH": str(JAVA_HOME / "bin") + ":/usr/bin:/bin", "LANG": "C.UTF-8", "TZ": "UTC"}
    # 引擎可能打印作业配置或 JDBC 错误内容，DS 只接收包装程序的状态日志。
    with subprocess.Popen(command, cwd=work, env=environment, stdin=subprocess.DEVNULL,
                          stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, start_new_session=True) as child:
        while not stopped:
            try:
                return child.wait(timeout=0.25)
            except subprocess.TimeoutExpired:
                pass
        try:
            os.killpg(child.pid, signal.SIGTERM)
            child.wait(timeout=10)
        except ProcessLookupError:
            pass
        except subprocess.TimeoutExpired:
            try:
                os.killpg(child.pid, signal.SIGKILL)
            except ProcessLookupError:
                pass
            child.wait()
        return 143


def config_path(args):
    if len(args) not in (2, 4) or args[0] not in ("--config", "-c"):
        raise InvalidPlan("需要 DolphinScheduler 生成的受管同步计划")
    # 原生任务会把手动运行的关联编号放到 -i；该编号只用于 DS 对账，不传给引擎。
    if len(args) == 4 and (args[2] != "-i" or not REQUEST_ID.fullmatch(args[3])):
        raise InvalidPlan("调度参数不符合整库同步约定")
    return Path(args[1])


def main(args):
    try:
        os.umask(0o077)
        plan = read_json(config_path(args), 128 * 1024)
        validate_plan(plan)
        job = make_job(plan, read_json(BINDINGS_FILE, 256 * 1024))
        with (tempfile.TemporaryDirectory(prefix="datahub-seatunnel-", dir="/dev/shm") as secret,
              tempfile.TemporaryDirectory(prefix="datahub-seatunnel-") as work):
            config = Path(secret) / "job.json"
            config.write_text(json.dumps(job, ensure_ascii=True), encoding="utf-8")
            print("SeaTunnel 开始执行受管批同步", flush=True)
            status = run_engine(config, Path(work))
    except InvalidPlan as failure:
        print(f"SeaTunnel {failure}", file=sys.stderr)
        return 2
    except (OSError, ValueError, RecursionError):
        print("SeaTunnel 无法读取配置或启动 Zeta 批任务", file=sys.stderr)
        return 2
    if status == 0:
        print("SeaTunnel 批同步成功", flush=True)
        return 0
    if status == 143:
        print("SeaTunnel 已停止，请核对目标库中已提交的批次", file=sys.stderr)
        return 143
    print(f"SeaTunnel 批同步失败，进程退出状态={status}，请核对目标表已提交数据", file=sys.stderr)
    return 1


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
