#!/usr/bin/python3
"""按发布的表投影调用受管 DataX Doris Writer。"""

import base64
from contextlib import contextmanager
import json
import os
from pathlib import Path
import re
import selectors
import signal
import subprocess
import sys
import tempfile
from urllib.parse import parse_qsl, urlsplit
import uuid


DATAX_HOME = Path("/opt/datax")
JAVA = Path("/opt/java/openjdk/bin/java")
BINDINGS_FILE = "/opt/datahub/datax/conf/connections.json"
READERS = {"POSTGRESQL": "postgresqlreader", "MYSQL": "mysqlreader", "MARIADB": "mysqlreader"}
JDBC_SCHEMES = {"POSTGRESQL": "postgresql", "MYSQL": "mysql", "MARIADB": "mariadb", "DORIS": "mysql"}
REQUIRED_FIELDS = {
    "sourceDatabaseId", "targetDatabaseId", "sourceProduct", "sourceSchema",
    "sourceTable", "targetSchema", "targetTable", "columns",
}
IDENTIFIER = re.compile(r"[A-Za-z_][A-Za-z0-9_]{0,62}")
DATABASE_ID = re.compile(r"[1-9][0-9]{0,18}")
COUNT = re.compile(r"\s*(读出记录总数|读写失败总数)\s*:\s*([0-9]{1,19})\s*")
MAX_LINE_BYTES = 16384
LOGGING = b"""<configuration>
    <appender name="console" class="ch.qos.logback.core.ConsoleAppender">
        <encoder><charset>UTF-8</charset><pattern>%msg%n</pattern></encoder>
    </appender>
    <root level="INFO"><appender-ref ref="console"/></root>
</configuration>"""


class InvalidPlan(ValueError):
    pass


def unique_keys(items):
    result = {}
    for key, value in items:
        if key in result:
            raise InvalidPlan("配置包含重复字段")
        result[key] = value
    return result


def parse_plan(payload):
    if not 0 < len(payload) <= 96 * 1024 or not re.fullmatch(r"[A-Za-z0-9_-]+", payload):
        raise InvalidPlan("任务计划编码无效")
    raw = base64.b64decode(payload + "=" * (-len(payload) % 4), altchars=b"-_", validate=True)
    plan = json.loads(raw, object_pairs_hook=unique_keys)
    if not isinstance(plan, dict) or not REQUIRED_FIELDS <= plan.keys() <= REQUIRED_FIELDS | {"batchSize"}:
        raise InvalidPlan("任务计划字段无效")
    for key in ("sourceDatabaseId", "targetDatabaseId"):
        value = plan[key]
        if not isinstance(value, str) or not DATABASE_ID.fullmatch(value) or int(value) >= 2**63:
            raise InvalidPlan("任务数据库编号无效")
    if (plan["sourceDatabaseId"] == plan["targetDatabaseId"] or not isinstance(plan["sourceProduct"], str)
            or plan["sourceProduct"] not in READERS):
        raise InvalidPlan("来源连接或数据库产品无效")
    columns = plan["columns"]
    if not isinstance(columns, list) or not 1 <= len(columns) <= 1600:
        raise InvalidPlan("来源与目标的物理字段无效")
    for name in (*columns, plan["sourceSchema"], plan["sourceTable"], plan["targetSchema"], plan["targetTable"]):
        if not isinstance(name, str) or not IDENTIFIER.fullmatch(name):
            raise InvalidPlan("任务只支持普通物理标识符")
    if len(set(columns)) != len(columns):
        raise InvalidPlan("物理字段重复")
    batch = plan.get("batchSize", 1000)
    if type(batch) is not int or not 1 <= batch <= 10000:
        raise InvalidPlan("批次大小须为 1 至 10000")
    plan["batchSize"] = batch
    return plan


def read_bindings(path):
    with open(path, "rb") as config:
        value = config.read(256 * 1024 + 1)
    if len(value) > 256 * 1024:
        raise InvalidPlan("Worker 数据源配置超出大小限制")
    root = json.loads(value, object_pairs_hook=unique_keys)
    if not isinstance(root, dict) or not isinstance(root.get("datax", {}), dict):
        raise InvalidPlan("Worker 数据源配置无效")
    return root


def jdbc_binding(url, expected, database=None):
    if not isinstance(url, str) or not url.startswith("jdbc:") or any(ord(ch) < 33 for ch in url):
        raise InvalidPlan("Worker 数据源地址无效")
    parsed = urlsplit(url[5:])
    if (parsed.scheme != expected or not parsed.hostname or parsed.username or parsed.password or parsed.fragment
            or database is not None and parsed.path != "/" + database):
        raise InvalidPlan("Worker 数据源地址与发布计划不符")
    if any(key.lower() in {"user", "username", "password", "passwd"} for key, _ in parse_qsl(parsed.query)):
        raise InvalidPlan("Worker 数据源凭据须独立于 JDBC 地址")
    return parsed.hostname.lower(), parsed.port or (5432 if expected == "postgresql" else 3306), parsed.path


def credentials(bindings, key, product, source):
    record = bindings.get(key)
    if not isinstance(record, dict) or record.get("product", "POSTGRESQL") != product:
        raise InvalidPlan("未配置与发布计划匹配的 Worker 数据源")
    user, password = record.get("username"), record.get("password")
    if not isinstance(user, str) or not user.strip() or not isinstance(password, str) or source and not password.strip():
        raise InvalidPlan("Worker 数据源凭据不完整")
    return record["jdbcUrl"], user, password


def load_endpoints(bindings, target_id):
    target = bindings.get("datax", {}).get(target_id, {})
    endpoints = target.get("dorisLoadUrls") if isinstance(target, dict) else None
    if not isinstance(endpoints, list) or not 1 <= len(endpoints) <= 16:
        raise InvalidPlan("未配置 Doris Stream Load 地址")
    for endpoint in endpoints:
        if not isinstance(endpoint, str) or not re.fullmatch(r"(?:[A-Za-z0-9.-]+|\[[0-9a-fA-F:]+\]):[0-9]{1,5}", endpoint):
            raise InvalidPlan("Doris Stream Load 地址须使用主机和端口")
        if not 1 <= int(endpoint.rsplit(":", 1)[1]) <= 65535:
            raise InvalidPlan("Doris Stream Load 端口无效")
    return endpoints


def make_job(plan, bindings):
    source_id, target_id = plan["sourceDatabaseId"], plan["targetDatabaseId"]
    product = plan["sourceProduct"]
    source_url, source_user, source_password = credentials(bindings, source_id, product, True)
    target_url, target_user, target_password = credentials(bindings, target_id, "DORIS", False)
    source_schema = plan["sourceSchema"]
    target_schema = plan["targetSchema"]
    source_address = jdbc_binding(source_url, JDBC_SCHEMES[product],
                                  None if product == "POSTGRESQL" else source_schema)
    jdbc_binding(target_url, JDBC_SCHEMES["DORIS"], target_schema)
    endpoints = load_endpoints(bindings, target_id)
    if product == "MARIADB":
        datax_source = bindings.get("datax", {}).get(source_id, {})
        if not isinstance(datax_source, dict):
            raise InvalidPlan("MariaDB DataX 连接配置无效")
        source_url = datax_source.get("jdbcUrl", "jdbc:mysql:" + source_url[len("jdbc:mariadb:"):])
        if jdbc_binding(source_url, "mysql", source_schema) != source_address:
            raise InvalidPlan("MariaDB DataX 连接必须指向源端相同数据库")
    quote = '"' if product == "POSTGRESQL" else "`"
    projection = ", ".join(quote + field + quote for field in plan["columns"])
    relation = quote + source_schema + quote + "." + quote + plan["sourceTable"] + quote
    return {"job": {
        "setting": {"speed": {"channel": 1}, "errorLimit": {"record": 0, "percentage": 0}},
        "content": [{
            "reader": {"name": READERS[product], "parameter": {
                "username": source_user, "password": source_password,
                "connection": [{"jdbcUrl": [source_url], "querySql": [f"SELECT {projection} FROM {relation}"]}],
            }},
            "writer": {"name": "doriswriter", "parameter": {
                "username": target_user, "password": target_password, "loadUrl": endpoints,
                "column": plan["columns"], "preSql": [], "postSql": [], "maxRetries": 0,
                "labelPrefix": "dh_datax_" + uuid.uuid4().hex,
                "maxBatchRows": plan["batchSize"],
                "connection": [{"jdbcUrl": target_url, "selectedDatabase": target_schema,
                                "table": [plan["targetTable"]]}],
                "loadProps": {"format": "json", "strip_outer_array": "true", "line_delimiter": "\\x02",
                              "strict_mode": "true", "max_filter_ratio": "0"},
            }},
        }],
    }}


@contextmanager
def private_file(name, content):
    descriptor = os.memfd_create(name, os.MFD_CLOEXEC)
    try:
        os.fchmod(descriptor, 0o600)
        with os.fdopen(os.dup(descriptor), "wb") as output:
            output.write(content)
        os.lseek(descriptor, 0, os.SEEK_SET)
        yield descriptor
    finally:
        os.close(descriptor)


class DataxSummary:
    def __init__(self):
        self.partial = b""
        self.dropping = False
        self.counts = {}

    def accept(self, chunk):
        lines = (self.partial + chunk).split(b"\n")
        self.partial = lines.pop()
        for line in lines:
            if not self.dropping and len(line) <= MAX_LINE_BYTES:
                observed = COUNT.fullmatch(line.decode("utf-8", errors="replace"))
                if observed:
                    self.counts[observed[1]] = int(observed[2])
            self.dropping = False
        if len(self.partial) > MAX_LINE_BYTES:
            self.partial = b""
            self.dropping = True


def launch(job_descriptor, logging_path):
    command = [
        str(JAVA), "-server", "-Xms128m", "-Xmx512m", "-XX:-HeapDumpOnOutOfMemoryError",
        "-Dfile.encoding=UTF-8", "-Djava.security.egd=file:///dev/urandom",
        f"-Ddatax.home={DATAX_HOME}", f"-Dlogback.configurationFile={logging_path}",
        "-Dlogback.statusListenerClass=ch.qos.logback.core.status.NopStatusListener",
        "-classpath", str(DATAX_HOME / "lib" / "*"), "com.alibaba.datax.core.Engine",
        "-mode", "standalone", "-jobid", "-1", "-job", f"/proc/self/fd/{job_descriptor}",
    ]
    summary = DataxSummary()
    stopping = False

    def on_stop(_signal, _frame):
        nonlocal stopping
        stopping = True

    for handled in (signal.SIGTERM, signal.SIGINT):
        signal.signal(handled, on_stop)
    with subprocess.Popen(command, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                          pass_fds=(job_descriptor,), start_new_session=True, cwd=DATAX_HOME,
                          env={"PATH": "/usr/bin:/bin", "JAVA_HOME": str(JAVA.parent.parent), "LANG": "C.UTF-8"}) as child:
        try:
            with selectors.DefaultSelector() as watcher:
                watcher.register(child.stdout, selectors.EVENT_READ)
                while not stopping:
                    events = watcher.select(0.25)
                    if not events:
                        continue
                    block = os.read(child.stdout.fileno(), 8192)
                    if not block:
                        watcher.unregister(child.stdout)
                        while not stopping:
                            try:
                                return child.wait(timeout=0.25), summary.counts
                            except subprocess.TimeoutExpired:
                                continue
                        break
                    summary.accept(block)
            return 143, summary.counts
        finally:
            if child.poll() is None:
                child.terminate()
                try:
                    child.wait(timeout=10)
                except subprocess.TimeoutExpired:
                    child.kill()
                    child.wait()


def main():
    if len(sys.argv) != 2:
        print("DataX 需要一个受管同步计划", file=sys.stderr)
        return 2
    try:
        plan = parse_plan(sys.argv[1])
        bindings = read_bindings(os.environ.get("DATAHUB_DATAX_CONNECTIONS_FILE", BINDINGS_FILE))
        job = make_job(plan, bindings)
        with private_file("datax-job", json.dumps(job, ensure_ascii=False).encode("utf-8")) as config:
            with tempfile.TemporaryDirectory(prefix="dh-datax-") as directory:
                logback = Path(directory) / "logback.xml"
                logback.write_bytes(LOGGING)
                print("DataX 开始执行 Doris 已有表追加", flush=True)
                status, counts = launch(config, logback)
    except InvalidPlan as failure:
        print(f"DataX {failure}", file=sys.stderr)
        return 2
    except (OSError, ValueError, KeyError, TypeError, AttributeError):
        print("DataX 受管任务准备或启动失败", file=sys.stderr)
        return 2
    read_count = counts.get("读出记录总数")
    failures = counts.get("读写失败总数")
    if status == 0 and read_count is not None and failures == 0:
        print(f"DataX 同步成功，读出记录总数={read_count}，读写失败总数=0", flush=True)
        return 0
    if status in (143, -signal.SIGTERM):
        print("DataX 已停止，已完成的批次请在目标库核对", file=sys.stderr)
        return 143
    print(f"DataX 同步失败，进程退出状态={status}，请核对目标表已提交数据", file=sys.stderr)
    return 1


if __name__ == "__main__":
    sys.exit(main())
