#!/usr/bin/python3
"""从 DolphinScheduler 原生 SeaTunnel 节点运行整库同步的受管任务。

批任务（手动、周期）：每张表一个节点，在 Worker 本机启动一次 Zeta，JDBC 读取后写入 JDBC 目标或 Doris。
来源和目标的数据库产品见 PRODUCTS：每种产品登记驱动、JDBC 地址形态、标识符引用符和写入方式。
实时同步（CDC）：整个任务一个节点，向常驻的 Zeta 服务提交一个多表流作业并守护它；
DS 实例在即作业在，停止 DS 实例时由本程序停止 Zeta 作业。
"""

import base64
from datetime import date
from decimal import Decimal
import fcntl
import json
import os
from pathlib import Path
import re
import select
import signal
import ssl
import stat
import subprocess
import sys
import tempfile
import time
from urllib import error as urlerror
from urllib import request as urlrequest
from urllib.parse import parse_qsl, quote as urlquote, unquote, urlencode, urlsplit
import uuid


SEATUNNEL_HOME = Path("/opt/seatunnel")
JAVA_HOME = Path("/opt/java17")
BINDINGS_FILE = Path("/opt/datahub/seatunnel/conf/connections.json")
# 带凭据的作业配置只放在内存文件系统里，不落盘。
SECRET_DIR = "/dev/shm"
# 并发名额放在内存文件系统里：每个名额是一个文件锁，持有它的进程一结束系统就放开，重启后也不留痕迹。
SLOT_DIR = "/dev/shm"
SLOT_POLL_SECONDS = 1
MAX_CONCURRENCY = 100


def product(scheme, driver, port, quotes, form="path", scope="schema", read=True, write=True, upsert=None,
            options=None, jvm="", target_parameter=""):
    """登记一种数据库产品。

    form    JDBC 地址形态，见 parse_address。
    scope   database 表示计划里的 schema 就是地址中的库名（MySQL 系）；schema 表示库名写在地址里，
            计划里的 schema 是库内的模式或属主，由绑定的 schemas 授权。
    read    能否经 SeaTunnel 的 Jdbc 来源读取。
    write   能否用 INSERT 语句追加写入。
    upsert  周期任务按主键写入的方式：duplicate、conflict 由本程序写语句，dialect 交给 SeaTunnel 的
            方言生成（MERGE 等），None 表示只能追加。
    options 该产品必须附带的 SeaTunnel JDBC 选项。
    jvm     该产品作为来源时，引擎进程须附带的 JVM 选项。
    target_parameter  该产品作为目标时，附加到 JDBC 地址上的参数。
    """
    return {"scheme": scheme, "driver": driver, "port": port, "quotes": quotes, "form": form, "scope": scope,
            "read": read, "write": write, "upsert": upsert, "options": options or {}, "jvm": jvm,
            "target_parameter": target_parameter}


# 批任务的引擎进程固定使用的时区：不带时区的时间按字面值原样读写，与 Worker 所在时区无关。
ENGINE_TIME_ZONE = "UTC"
MYSQL_DRIVER = "com.mysql.cj.jdbc.Driver"
POSTGRESQL_DRIVER = "org.postgresql.Driver"
SQLSERVER_DRIVER = "com.microsoft.sqlserver.jdbc.SQLServerDriver"
BACKTICK, DOUBLE_QUOTE, BRACKETS = ("`", "`"), ('"', '"'), ("[", "]")
# 驱动类、地址前缀与平台登记的数据库产品一致；引用符取各产品在默认会话设置下都能识别的写法
# （SQL Server、Sybase 的方括号不依赖 QUOTED_IDENTIFIER）。
PRODUCTS = {
    "MYSQL": product("mysql", MYSQL_DRIVER, 3306, BACKTICK, scope="database", upsert="duplicate"),
    "MARIADB": product("mariadb", "org.mariadb.jdbc.Driver", 3306, BACKTICK, scope="database", upsert="duplicate"),
    "TIDB": product("mysql", MYSQL_DRIVER, 4000, BACKTICK, scope="database", upsert="duplicate"),
    # OceanBase 只适配 MySQL 租户；SeaTunnel 要求显式给出兼容模式。它的驱动默认把写入的时间从引擎进程的
    # 时区换算到服务端时区（实测 2.4.12：服务端为东八区时 DATETIME 整体多 8 小时），这里把驱动认定的
    # 服务端时区固定为引擎进程的时区（见 ENGINE_TIME_ZONE），读写都不换算。
    "OCEANBASE": product("oceanbase", "com.oceanbase.jdbc.Driver", 2881, BACKTICK, scope="database",
                         upsert="duplicate",
                         options={"compatible_mode": "mysql", "properties": {"serverTimezone": ENGINE_TIME_ZONE}}),
    "GBASE8A": product("gbase", "com.gbase.jdbc.Driver", 5258, BACKTICK, scope="database"),
    # Doris 目标走 Stream Load（见 doris_sink），StarRocks 的明细表支持 JDBC 追加。
    "DORIS": product("mysql", MYSQL_DRIVER, 9030, BACKTICK, scope="database", write=False),
    "STARROCKS": product("mysql", MYSQL_DRIVER, 9030, BACKTICK, scope="database"),
    # ClickHouse（实测 clickhouse-jdbc 0.11.3）：Jdbc 来源在执行前要取结果集结构，驱动的新版实现给得出，
    # 来源走它。新版实现写入时把参数拼成文本语句，浮点极值和带时区的时间列会被改写；它的二进制写入选项
    # 又不看插入语句的字段列表，值按表结构的位置错位。所以目标一侧用地址参数切到同一驱动包里的旧版实现
    # （按字段列表以 RowBinary 写入）。
    "CLICKHOUSE": product("clickhouse", "com.clickhouse.jdbc.ClickHouseDriver", 8123, BACKTICK, scope="database",
                          target_parameter="clickhouse.jdbc.v1=true"),
    # TDengine、InfluxDB 3 没有适合逐行 INSERT 的写入方式，只作为来源。
    # TDengine 的驱动在执行前给不出结果集结构（实测 taos-jdbcdriver 3.10.0），由适配驱动
    # TdengineSourceDriver（源码与本程序同目录，编译后放进 SeaTunnel 的 lib）转交官方 WebSocket 驱动。
    "TDENGINE": product("taos-ws", "cn.iocoder.yudao.datahub.seatunnel.TdengineSourceDriver", 6041, BACKTICK,
                        scope="database", write=False),
    # InfluxDB 3 走 Arrow Flight SQL 驱动（实测 20.0.0）：库名写在地址参数 database 里，令牌作为密码；
    # 驱动要求引擎进程开放 java.nio，否则初始化失败。
    "INFLUXDB3": product("arrow-flight-sql", "org.apache.arrow.driver.jdbc.ArrowFlightJdbcDriver", 8181,
                         DOUBLE_QUOTE, form="flight", write=False,
                         jvm="--add-opens=java.base/java.nio=ALL-UNNAMED"),
    "HIVE": product("hive2", "org.apache.hive.jdbc.HiveDriver", 10000, BACKTICK, scope="database", write=False),
    "POSTGRESQL": product("postgresql", POSTGRESQL_DRIVER, 5432, DOUBLE_QUOTE, upsert="conflict"),
    # Greenplum 的 ON CONFLICT 依赖版本和分布键，只追加。
    "GREENPLUM": product("postgresql", POSTGRESQL_DRIVER, 5432, DOUBLE_QUOTE),
    "KINGBASE": product("kingbase8", "com.kingbase8.Driver", 54321, DOUBLE_QUOTE, upsert="conflict"),
    "HIGHGO": product("highgo", "com.highgo.jdbc.Driver", 5866, DOUBLE_QUOTE, upsert="conflict"),
    "UXDB": product("uxdb", "com.uxsino.uxdb.Driver", 5432, DOUBLE_QUOTE, upsert="conflict"),
    "OPENGAUSS": product("opengauss", "org.opengauss.Driver", 5432, DOUBLE_QUOTE, upsert="dialect"),
    "OSCAR": product("oscar", "com.oscar.Driver", 2003, DOUBLE_QUOTE),
    "DB2": product("db2", "com.ibm.db2.jcc.DB2Driver", 50000, DOUBLE_QUOTE, upsert="dialect"),
    "DM": product("dm", "dm.jdbc.driver.DmDriver", 5236, DOUBLE_QUOTE, form="dm", upsert="dialect"),
    "ORACLE": product("oracle", "oracle.jdbc.driver.OracleDriver", 1521, DOUBLE_QUOTE, form="oracle",
                      upsert="dialect"),
    "SQLSERVER": product("sqlserver", SQLSERVER_DRIVER, 1433, BRACKETS, form="sqlserver", upsert="dialect"),
    # SQL Server 2000、2005 没有 MERGE，只追加。
    "SQLSERVER2000": product("sqlserver", SQLSERVER_DRIVER, 1433, BRACKETS, form="sqlserver"),
    # Sybase 只作为来源：SeaTunnel 的通用方言用 setObject(列, null) 写空值，jConnect 直接拒绝（实测 16.0 SP02）。
    "SYBASE": product("sybase", "com.sybase.jdbc4.jdbc.SybDriver", 5000, BRACKETS, form="sybase", write=False),
    "SQLITE3": product("sqlite", "org.sqlite.JDBC", 0, DOUBLE_QUOTE, form="sqlite", upsert="conflict"),
}
# Doris 目标：数据经 FE 的 HTTP 端口 Stream Load 导入，绑定里的 JDBC 地址只用来核对库名和查询端口。
DORIS = "DORIS"
HOST = r"(?:[A-Za-z0-9](?:[A-Za-z0-9.-]{0,253}[A-Za-z0-9])?|\[[0-9A-Fa-f:]+\])"
ORACLE_URL = re.compile(rf"jdbc:oracle:thin:@(?://)?({HOST})(?::([0-9]{{1,5}}))?[:/]([A-Za-z0-9_.$#-]{{1,128}})")
SQLSERVER_URL = re.compile(rf"jdbc:sqlserver://({HOST})(?::([0-9]{{1,5}}))?((?:;[A-Za-z]+=[^;{{}}]*)*);?")
SYBASE_URL = re.compile(rf"jdbc:sybase:Tds:({HOST}):([0-9]{{1,5}})/([A-Za-z0-9_]{{1,128}})(\?.*)?")
SQLITE_URL = re.compile(r"jdbc:sqlite:(/[A-Za-z0-9_./-]{1,1024})")
CREDENTIAL_KEYS = {"user", "username", "password", "passwd", "token", "accesstoken", "authorization"}
# MySQL 协议的驱动默认按 Worker 进程的时区收发时间，并给会话加上严格模式，越界或超长的值会让任务失败。
# 下列地址参数会改变这两点：时区参数使写入的 DATETIME 整体偏移，关闭严格模式后越界值被静默改写。
MYSQL_PROTOCOL = {"mysql", "mariadb", "oceanbase", "gbase"}
SESSION_KEYS = {"servertimezone", "connectiontimezone", "forceconnectiontimezonetosession", "preserveinstants",
                "timezone", "uselegacydatetimecode", "usetimezone", "jdbccomplianttruncation", "sessionvariables"}
# ClickHouse、TDengine 的驱动按地址里的时区参数换算读出的时间（实测：指定东八区后 ClickHouse 读出的时间
# 多 8 小时，TDengine 按本地时间取值时同样多 8 小时）；ClickHouse 驱动用哪一版实现由本程序按读写方向决定。
# 地址的参数部分（参数名或参数值）含下列字样的一律拒绝。
RESERVED_PARAMETER_TEXT = {"clickhouse": ("time_zone", "timezone", "clickhouse.jdbc.v"), "taos-ws": ("timezone",)}
FE_NODE = re.compile(r"(?:[A-Za-z0-9.-]+|\[[0-9a-fA-F:]+\]):([0-9]{1,5})")
PLAN_FIELDS = {
    "sourceDatabaseId", "targetDatabaseId", "sourceProduct", "targetProduct", "sourceSchema",
    "sourceTable", "targetSchema", "targetTable", "columns", "sourceColumns", "batchSize", "upsertKeys",
}
# 实时同步：计划的 mode 固定为 CDC，其余字段与批计划不同，两种计划各自按固定字段精确匹配。
CDC_MODE = "CDC"
CLUSTER_FILE = Path("/opt/datahub/seatunnel/conf/cluster.json")
CDC_PLAN_FIELDS = {
    "mode", "taskId", "sourceDatabaseId", "targetDatabaseId", "sourceProduct", "targetProduct", "sourceSchema",
    "targetSchema", "tables", "batchSize", "startupMode", "syncDelete", "retryTimes", "retryIntervalSeconds",
}
CDC_SOURCES = {"MYSQL": "MySQL-CDC", "POSTGRESQL": "Postgres-CDC"}
CDC_TARGETS = ("MYSQL", "POSTGRESQL")
CDC_STARTUP = {"INITIAL": "initial", "LATEST": "latest"}
# Zeta 作业编号 = 任务编号 × 1000000 + 启动序号；平台按同一公式展示，序号不复用所以编号唯一。
JOB_ID_SPAN = 1_000_000
MAX_TASK_ID = (2**63 - 1) // JOB_ID_SPAN - 1
STREAM_NAME = "dh_full_sync_{task}"
STREAM_REQUEST = re.compile(r"STREAM_ON:[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
STREAM_NUMBER = re.compile(r"[1-9][0-9]{0,5}")
STREAM_PARAMETERS = {"full_sync_request_id", "full_sync_run", "full_sync_base"}
TIME_ZONE = re.compile(r"[A-Za-z0-9_+:/-]{1,64}")
# 恢复时最多回看的历史启动次数：连续这么多次启动都没留下断点时，按没有断点处理。
RESTORE_LOOKBACK = 20
ENDED = {"FAILED", "CANCELED", "FINISHED", "SAVEPOINT_DONE", "UNKNOWABLE"}
POLL_SECONDS = 5
HEARTBEAT_SECONDS = 300
UNREACHABLE_SECONDS = 300
# DS 停止实例时先发 SIGINT，约 10 秒后 SIGTERM，再约 10 秒后 SIGKILL；停止 Zeta 作业必须在此之前完成。
STOP_WAIT_SECONDS = 15
PREVIOUS_STOP_WAIT_SECONDS = 60
SECRET = re.compile(r"(?i)(password|passwd|pwd|secret|token|credential)(\S*?\s*[=:]\s*)\S+")
URL_USER = re.compile(r"//[^/@\s]+@")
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
    optional = {"createTable", "dirtyDataStrategy", "concurrency"}
    if not isinstance(plan, dict) or not PLAN_FIELDS <= plan.keys() <= PLAN_FIELDS | optional:
        raise InvalidPlan("同步计划字段无效")
    # “错误继续”的任务各表并行，平台用它限制同一任务在一台 Worker 上同时同步的表数。
    if "concurrency" in plan:
        concurrency = plan["concurrency"]
        if (not isinstance(concurrency, dict) or concurrency.keys() != {"taskId", "limit"}
                or not isinstance(concurrency["taskId"], str) or not DATABASE_ID.fullmatch(concurrency["taskId"])
                or type(concurrency["limit"]) is not int or not 1 <= concurrency["limit"] <= MAX_CONCURRENCY):
            raise InvalidPlan("同步计划的并发设置无效")
    if "dirtyDataStrategy" in plan and (plan["targetProduct"] != DORIS or plan["dirtyDataStrategy"] != "IGNORE"):
        raise InvalidPlan("仅 Doris 批量 Stream Load 支持显式忽略其拒绝的行")
    for side in ("source", "target"):
        database_id = plan[side + "DatabaseId"]
        if not isinstance(database_id, str) or not DATABASE_ID.fullmatch(database_id) or int(database_id) >= 2**63:
            raise InvalidPlan("同步计划的数据源编号无效")
        name = plan[side + "Product"]
        if (not isinstance(name, str) or name not in PRODUCTS
                or side == "source" and not PRODUCTS[name]["read"]
                or side == "target" and name != DORIS and not PRODUCTS[name]["write"]):
            raise InvalidPlan("同步计划的数据库产品无效")
        if not identifier(plan[side + "Schema"]) or not identifier(plan[side + "Table"]):
            raise InvalidPlan("同步计划的库名或表名无效")
    # columns 是目标表的字段名，sourceColumns 是同一位置上来源表的字段名（两边只允许大小写不同）。
    if (not identifiers(plan["columns"], 1, 1600) or not identifiers(plan["sourceColumns"], 1, 1600)
            or len(plan["sourceColumns"]) != len(plan["columns"])):
        raise InvalidPlan("字段列表无效")
    # 空列表表示追加；周期任务由平台按目标表主键给出写入键，键必须来自同步字段。
    keys = plan["upsertKeys"]
    if not identifiers(keys, 0, len(plan["columns"])) or not set(keys) <= set(plan["columns"]):
        raise InvalidPlan("按主键写入的键字段无效")
    if keys and plan["targetProduct"] != DORIS and PRODUCTS[plan["targetProduct"]]["upsert"] is None:
        raise InvalidPlan("目标库只支持追加写入，不能用于周期任务")
    if type(plan["batchSize"]) is not int or not 1 <= plan["batchSize"] <= 10000:
        raise InvalidPlan("批次大小须为 1 至 10000")
    if plan.get("createTable") is not None:
        validate_create_table(plan)


CREATE_TARGETS = {"DORIS", "STARROCKS", "CLICKHOUSE"}
OLAP_KEY_TYPES = {"TINYINT", "SMALLINT", "INT", "BIGINT", "DATE", "DATETIME", "VARCHAR"}
CH_PARTITION_FUNCTIONS = {"month": "toYYYYMM", "day": "toYYYYMMDD", "year": "toYear"}


def sql_comment(text):
    if text is None or text == "":
        return ""
    if (not isinstance(text, str) or len(text.encode("utf-8")) > 1000 or
            any(c == "\\" or ord(c) < 32 or ord(c) == 127 for c in text)):
        raise InvalidPlan("表或字段备注格式无效")
    return " COMMENT '" + text.replace("'", "''") + "'"


def validate_ranges(ranges):
    if not isinstance(ranges, list) or not 1 <= len(ranges) <= 256:
        raise InvalidPlan("范围分区必须有 1 至 256 个分区")
    names, previous = set(), ""
    for item in ranges:
        if (not isinstance(item, dict) or item.keys() != {"name", "lessThan"} or not identifier(item["name"])
                or item["name"].lower() in names):
            raise InvalidPlan("分区名无效或重复")
        names.add(item["name"].lower())
        bound = item["lessThan"]
        if bound != "MAXVALUE":
            if not isinstance(bound, str) or not re.fullmatch(r"[0-9]{4}-[0-9]{2}-[0-9]{2}", bound):
                raise InvalidPlan("分区上界格式无效")
            try:
                date.fromisoformat(bound)
            except ValueError:
                raise InvalidPlan("分区上界不是有效日期") from None
        if previous == "MAXVALUE" or previous >= bound:
            raise InvalidPlan("分区上界必须严格递增")
        previous = bound


def create_column_type(product_name, value):
    """检查平台映射后的有界类型，返回基础类型名供分区和分桶校验。"""
    if not isinstance(value, str) or len(value) > 40:
        raise InvalidPlan("建表列类型无效")
    if product_name == "CLICKHOUSE":
        if value in {"Int8", "Int16", "Int32", "Int64", "UInt8", "UInt16", "UInt32", "UInt64",
                     "Float32", "Float64", "Bool", "String", "Date", "Date32", "DateTime"}:
            return value
        if re.fullmatch(r"DateTime64\([0-9]\)", value):
            return "DateTime64"
        decimal = re.fullmatch(r"Decimal\(([1-9][0-9]?), ?(0|[1-9][0-9]?)\)", value)
    else:
        if value in {"BOOLEAN", "TINYINT", "SMALLINT", "INT", "BIGINT", "FLOAT", "DOUBLE", "DATE", "DATETIME"}:
            return value
        if product_name == DORIS and value == "STRING":
            return value
        if product_name == DORIS and re.fullmatch(r"DATETIME\([0-6]\)", value):
            return "DATETIME"
        varchar = re.fullmatch(r"VARCHAR\(([1-9][0-9]{0,4})\)", value)
        if varchar and int(varchar[1]) <= 65533:
            return "VARCHAR"
        decimal = re.fullmatch(r"DECIMAL\(([1-9][0-9]?), ?(0|[1-9][0-9]?)\)", value)
    if decimal and int(decimal[2]) <= int(decimal[1]) <= 38:
        return "DECIMAL"
    raise InvalidPlan("目标产品不支持计划中的建表列类型")


def validate_create_table(plan):
    template = plan["createTable"]
    target = plan["targetProduct"]
    if target not in CREATE_TARGETS or plan["upsertKeys"]:
        raise InvalidPlan("该写入计划不能自动建表")
    if (not isinstance(template, dict) or "columns" not in template or
            template.keys() - {"columns", "partitionColumn", "partitionRanges", "partitionUnit", "bucketColumn",
                               "bucketColumns", "bucketCount", "appendColumns", "replicaCount", "comment"}):
        raise InvalidPlan("自动建表计划字段无效")
    sql_comment(template.get("comment"))
    columns = template["columns"]
    if not isinstance(columns, list) or len(columns) != len(plan["columns"]):
        raise InvalidPlan("建表列与写入列不一致")
    types = {}
    for expected, col in zip(plan["columns"], columns):
        if (not isinstance(col, dict) or col.keys() != {"name", "type", "nullable"} or
                col["name"] != expected or type(col["nullable"]) is not bool):
            raise InvalidPlan("建表列与写入列不一致")
        types[expected] = (create_column_type(target, col["type"]), col["nullable"])
    if len({name.lower() for name in types}) != len(types):
        raise InvalidPlan("建表列名不能仅大小写不同")
    if target != "CLICKHOUSE" and types[plan["columns"][0]][0] not in OLAP_KEY_TYPES:
        raise InvalidPlan("目标明细表的首列不能作为排序键")
    partition = template.get("partitionColumn")
    if partition is not None and (not identifier(partition) or partition not in types or types[partition][1] or
                                  types[partition][0].upper() not in {"DATE", "DATE32", "DATETIME", "DATETIME64"}):
        raise InvalidPlan("时间分区需要一个非空的日期或时间戳列")
    if "partitionRanges" in template:
        if target == "CLICKHOUSE" or not partition:
            raise InvalidPlan("范围分区需要 Doris 或 StarRocks 的日期列")
        validate_ranges(template["partitionRanges"])
    if "partitionUnit" in template:
        unit = template["partitionUnit"]
        if target != "CLICKHOUSE" or not partition or not isinstance(unit, str) or unit not in CH_PARTITION_FUNCTIONS:
            raise InvalidPlan("ClickHouse 时间分区单位无效")
    buckets, single, count = template.get("bucketColumns"), template.get("bucketColumn"), template.get("bucketCount")
    if buckets is not None:
        if single is not None or not identifiers(buckets, 2, 1600):
            raise InvalidPlan("多列分桶字段无效")
    if single is not None or buckets is not None or count is not None:
        keys = buckets if buckets is not None else [single]
        if (target == "CLICKHOUSE" or type(count) is not int or not 1 <= count <= 1024 or
                any(not identifier(k) or k not in types or types[k][0] not in OLAP_KEY_TYPES - {"DATETIME"} for k in keys)):
            raise InvalidPlan("目标分桶字段或桶数无效")
    replicas = template.get("replicaCount")
    if replicas is not None and (target == "CLICKHOUSE" or type(replicas) is not int or not 1 <= replicas <= 100):
        raise InvalidPlan("目标表的副本数无效")
    extras = template.get("appendColumns")
    if extras is None:
        extras = []
    if not isinstance(extras, list) or len(extras) > 100 or len(columns) + len(extras) > 1600:
        raise InvalidPlan("目标表追加字段无效")
    names = {name.lower() for name in types}
    for col in extras:
        if (not isinstance(col, dict) or not {"name", "type", "value"} <= col.keys() or
                col.keys() - {"name", "type", "value", "length", "scale", "description"} or
                not identifier(col["name"]) or col["name"].lower() in names):
            raise InvalidPlan("追加字段名无效或与现有列重名")
        names.add(col["name"].lower())
        sql_comment(col.get("description"))
        fixed_column(target, col)


def fixed_column(target, column):
    kind, value = column["type"], column["value"]
    if not isinstance(value, str):
        raise InvalidPlan("固定字段默认值必须是字符串")
    clickhouse = target == "CLICKHOUSE"
    length_supported = kind == "DECIMAL" or (kind == "STRING" and not clickhouse)
    if ("length" in column and not length_supported) or ("scale" in column and kind != "DECIMAL"):
        raise InvalidPlan("所选追加字段类型不支持长度或小数位")
    if kind == "DECIMAL":
        precision, scale = column.get("length", 18), column.get("scale", 2)
        digits = re.fullmatch(r"-?(0|[1-9][0-9]*)(?:\.([0-9]+))?", value)
        if (type(precision) is not int or type(scale) is not int or not 1 <= precision <= 38 or
                not 0 <= scale <= precision or not digits or len(digits[1].lstrip("0")) > precision - scale or
                len(digits[2] or "") > scale):
            raise InvalidPlan("追加小数字段的精度、小数位或默认值无效")
        return f"{'Decimal' if clickhouse else 'DECIMAL'}({precision},{scale})", value
    if kind == "STRING":
        length = column.get("length", 255)
        if (type(length) is int and 1 <= length <= 65533 and len(value.encode("utf-8")) <= length
                and all(ord(c) >= 32 and ord(c) != 127 and c != "\\" for c in value)):
            # Doris 4.0 的列 DEFAULT 会保留分隔符的转义字符。选用内容里没有的引号，以保留原值。
            if target == DORIS and "'" in value:
                if '"' in value:
                    raise InvalidPlan("Doris 固定字符串不能同时包含单引号和双引号")
                return f"VARCHAR({length})", '"' + value + '"'
            return ("String" if clickhouse else f"VARCHAR({length})"), "'" + value.replace("'", "''") + "'"
    if kind == "INTEGER" and re.fullmatch(r"0|-?[1-9][0-9]{0,9}", value) and -2**31 <= int(value) < 2**31:
        return ("Int32" if clickhouse else "INT"), value
    if kind == "BOOLEAN" and value in ("true", "false"):
        return ("Bool" if clickhouse else "BOOLEAN"), ("1" if value == "true" else "0")
    raise InvalidPlan("固定字段类型或默认值无效")


def create_statement(plan):
    """仅使用通过校验的计划生成建表语句，保留数据库的副本配置。"""
    target, template = plan["targetProduct"], plan["createTable"]
    clauses = []
    for column in template["columns"]:
        datatype = column["type"]
        if target == "CLICKHOUSE":
            datatype = f"Nullable({datatype})" if column["nullable"] else datatype
        else:
            datatype += " NULL" if column["nullable"] else " NOT NULL"
        clauses.append(f"{quote(target, column['name'])} {datatype}")
    for column in template.get("appendColumns") or []:
        datatype, literal = fixed_column(target, column)
        if target != "CLICKHOUSE":
            datatype += " NOT NULL"
            # OLAP 的默认值采用字符串字面量，FE 按列类型解析。
            if column["type"] != "STRING":
                literal = "'" + literal + "'"
        elif column["type"] == "DECIMAL":
            literal = "'" + literal + "'"
        clauses.append(f"{quote(target, column['name'])} {datatype} DEFAULT {literal}" + sql_comment(column.get("description")))
    sql = f"CREATE TABLE IF NOT EXISTS {table_sql(plan, 'target')} ({', '.join(clauses)}) "
    partition = template.get("partitionColumn")
    if target == "CLICKHOUSE":
        sql += "ENGINE = MergeTree() "
        if partition:
            function = CH_PARTITION_FUNCTIONS[template.get("partitionUnit", "month")]
            sql += f"PARTITION BY {function}({quote(target, partition)}) "
        return sql + "ORDER BY tuple()" + sql_comment(template.get("comment"))
    sql += f"ENGINE=OLAP DUPLICATE KEY({quote(target, plan['columns'][0])}) "
    if template.get("comment"):
        sql += sql_comment(template["comment"]).strip() + " "
    if template.get("partitionRanges"):
        ranges = []
        for item in template["partitionRanges"]:
            bound = item["lessThan"]
            limit = "MAXVALUE" if bound == "MAXVALUE" else f"('{bound}')"
            ranges.append(f"PARTITION {quote(target, item['name'])} VALUES LESS THAN {limit}")
        sql += f"PARTITION BY RANGE({quote(target, partition)}) ({', '.join(ranges)}) "
    elif partition:
        col = quote(target, partition)
        sql += (f"AUTO PARTITION BY RANGE (date_trunc({col}, 'month')) () " if target == DORIS else
                f"PARTITION BY date_trunc('month', {col}) ")
    bucket = template.get("bucketColumn")
    keys = template.get("bucketColumns") or ([bucket] if bucket else [])
    if keys:
        sql += f"DISTRIBUTED BY HASH({', '.join(quote(target, k) for k in keys)}) BUCKETS {template['bucketCount']}"
    else:
        sql += "DISTRIBUTED BY RANDOM BUCKETS AUTO" if target == DORIS else "DISTRIBUTED BY RANDOM"
    replicas = template.get("replicaCount")
    return sql + (f' PROPERTIES ("replication_num" = "{replicas}")' if replicas is not None else "")


def catalog_type(value, expected):
    name = re.sub(r"\s+", "", value).upper()
    if expected == "BOOLEAN" and name in {"TINYINT(1)", "BOOL"}:
        return "BOOLEAN"
    # MySQL 协议的显示位宽不是列容量。不同 FE 版本会展示 SQL 名称或原生别名。
    name = re.sub(r"^(TINYINT|SMALLINT|INT|BIGINT)\([0-9]+\)$", r"\1", name)
    name = re.sub(r"^DECIMAL(?:32|64|128|V2|V3)\(", "DECIMAL(", name)
    name = name.replace("DATEV2", "DATE").replace("DATETIMEV2", "DATETIME")
    return "DATETIME" if name == "DATETIME(0)" else name


def verify_range_layout(clauses, column, ranges):
    """FE 可能回显 LESS THAN，或将其规范化为前闭后开的上下界。两种格式都逐项比对。"""
    match = re.search(rf"^PARTITION BY RANGE\s*\(\s*`{column}`\s*\)\s*\((.*?)\)\s*^DISTRIBUTED BY ",
                      clauses, re.I | re.M | re.S)
    mismatch = InvalidPlan("目标表的 RANGE 分区名或边界与建表计划不一致")
    if not match:
        raise mismatch
    body = match[1].strip()
    # 日期列和 DATETIME 列的 FE 回显可分别带或省略整点时间与零小数秒。
    def endpoint(value):
        if value == "MAXVALUE":
            token = "MAXVALUE"
        else:
            token = rf"""['"]{value}(?: 00:00:00(?:\.0+)?)?['"]"""
            if value == "0000-01-01":
                token = f"(?:MINVALUE|{token})"
        return rf"(?:\(\s*{token}\s*\)|{token})"

    position, previous = 0, "0000-01-01"
    for index, item in enumerate(ranges):
        name, upper = item["name"], endpoint(item["lessThan"])
        lower = endpoint(previous)
        separator = r"\s*,\s*" if index else ""
        part = re.compile(separator + rf"PARTITION\s+(?:`{name}`|{name})\s+VALUES\s+"
                          rf"(?:LESS\s+THAN\s+{upper}|\[\s*{lower}\s*,\s*{upper}\s*\))", re.I)
        row = part.match(body, position)
        if not row:
            raise mismatch
        position, previous = row.end(), item["lessThan"]
    if body[position:].strip():
        raise mismatch


def verify_layout(plan, layout):
    template, product_name = plan["createTable"], plan["targetProduct"]
    partition = template.get("partitionColumn")
    mismatch = InvalidPlan("目标表的模型、排序键、分区、分桶或副本与建表计划不一致")
    if product_name == "CLICKHOUSE":
        if len(layout) != 3:
            raise mismatch
        engine, actual_partition, sort_key = layout
        function = CH_PARTITION_FUNCTIONS[template.get("partitionUnit", "month")]
        if (engine != "MergeTree" or sort_key not in ("", "tuple()") or
                actual_partition not in ((f"{function}({partition})", f"{function}(`{partition}`)") if partition else ("",))):
            raise mismatch
        return

    # SHOW CREATE 的布局段从独立的 ENGINE 行开始。字段默认值和列注释不参与布局比较。
    if len(layout) != 1 or not layout[0]:
        raise mismatch
    sections = re.split(r"^\)\s*ENGINE\s*=\s*OLAP\s*$", layout[0], flags=re.I | re.M)
    if len(sections) != 2:
        raise mismatch
    sections = re.split(r"^PROPERTIES\s*\(", sections[1], flags=re.I | re.M)
    if len(sections) != 2:
        raise mismatch
    clauses, properties = sections
    first_column = plan["columns"][0]
    if not re.match(rf"\s*DUPLICATE KEY\s*\(\s*`{first_column}`\s*\)\s*\n", clauses, re.I):
        raise mismatch
    partitions = re.findall(r"^(?:AUTO\s+)?PARTITION BY[^\n]*", clauses, re.I | re.M)
    if template.get("partitionRanges"):
        verify_range_layout(clauses, partition, template["partitionRanges"])
    elif partition:
        column = rf"`{partition}`"
        # FE 版本会用单引号或双引号输出月份常量。
        month = """(?:'month'|"month")"""
        expr = (rf"AUTO PARTITION BY RANGE\s*\(\s*date_trunc\(\s*{column}\s*,\s*{month}\s*\)\s*\)"
                if product_name == DORIS else rf"PARTITION BY date_trunc\(\s*{month}\s*,\s*{column}\s*\)")
        if len(partitions) != 1 or not re.fullmatch(expr, partitions[0].strip(), re.I):
            raise mismatch
    elif partitions:
        raise mismatch
    bucket = template.get("bucketColumn")
    keys = template.get("bucketColumns") or ([bucket] if bucket else [])
    columns = r"\s*,\s*".join(f"`{key}`" for key in keys)
    distribution = (rf"HASH\s*\(\s*{columns}\s*\)\s+BUCKETS\s+{template['bucketCount']}"
                    if keys else r"RANDOM(?:\s+BUCKETS\s+(?:AUTO|[0-9]+))?")
    matches = re.findall(r"^DISTRIBUTED BY ([^\n]*)", clauses, re.I | re.M)
    if len(matches) != 1 or not re.fullmatch(distribution, matches[0].strip(), re.I):
        raise mismatch
    replicas = template.get("replicaCount")
    if replicas is not None:
        if product_name == DORIS:
            prop, value = "replication_allocation", f"tag.location.default: {replicas}"
        else:
            prop, value = "replication_num", str(replicas)
        actual = re.findall(rf'^\s*"{prop}"\s*=\s*"([^"]*)"\s*,?\s*$', properties, re.M)
        if actual != [value]:
            raise mismatch


def verify_created_table(plan, layout, actual):
    target, template = plan["targetProduct"], plan["createTable"]
    clickhouse = target == "CLICKHOUSE"
    verify_layout(plan, layout)
    source_columns = template["columns"]
    extras = template.get("appendColumns") or []
    if len(actual) != len(source_columns) + len(extras):
        raise InvalidPlan("目标实际列数与自动建表计划不一致")
    for i, (name, datatype, nullable, kind, default) in enumerate(actual):
        extra = i >= len(source_columns)
        column = extras[i - len(source_columns)] if extra else source_columns[i]
        expected_type = fixed_column(target, column)[0] if extra else column["type"]
        expected_nullable = False if extra else column["nullable"]
        if clickhouse:
            if expected_nullable:
                expected_type = f"Nullable({expected_type})"
            valid_type = datatype.replace(" ", "") == expected_type.replace(" ", "")
            valid_null = kind in ("", "DEFAULT")
        else:
            normalized = catalog_type(expected_type, expected_type)
            valid_type = catalog_type(datatype, expected_type) == normalized
            valid_null = nullable == ("YES" if expected_nullable else "NO") and "GENERATED" not in (kind or "").upper()
        if name != column["name"] or not valid_type or not valid_null:
            raise InvalidPlan("目标字段名称、类型或可空性与自动建表计划不一致")
        if extra:
            if clickhouse and kind != "DEFAULT":
                raise InvalidPlan("目标追加字段缺少计划中的默认值")
            if clickhouse and column["type"] == "STRING":
                # 目录里返回的是表达式。只接受完整字符串常量；连续两个撇号仍是两个字符。
                if not default or not re.fullmatch(r"'(?:\\'|''|[^'\\])*'", default):
                    raise InvalidPlan("目标追加字段的默认值与自动建表计划不一致")
                default = re.sub(r"\\'|''", "'", default[1:-1])
            if column["type"] == "BOOLEAN":
                valid_default = (default or "").lower() in ({"1", "true"} if column["value"] == "true" else {"0", "false"})
            elif column["type"] == "DECIMAL":
                value = default or ""
                if clickhouse and value.startswith("'") and value.endswith("'"):
                    value = value[1:-1]
                valid_default = bool(re.fullmatch(r"-?[0-9]+(?:\.[0-9]+)?", value)) and Decimal(value) == Decimal(column["value"])
            else:
                valid_default = default == column["value"]
            if not valid_default:
                raise InvalidPlan("目标追加字段的默认值与自动建表计划不一致")


def prepare_target(plan, binding):
    """使用 Worker 自己的绑定建表并复核。连接凭据和 DDL 只经匿名管道传给受管辅助程序。"""
    values = (plan["targetProduct"], binding["jdbcUrl"], binding["username"], binding["password"],
              plan["targetSchema"], plan["targetTable"], create_statement(plan))
    wire = b"\n".join(base64.b64encode(value.encode("utf-8")) for value in values) + b"\n"
    classpath = os.pathsep.join((str(Path(__file__).resolve().parent), str(SEATUNNEL_HOME / "lib/*")))
    command = [str(JAVA_HOME / "bin/java"), "-Xmx96m", "-cp", classpath, "TargetTableJdbc"]
    try:
        result = subprocess.run(command, input=wire, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, timeout=120,
                                env={"PATH": "/usr/bin:/bin", "LANG": "C.UTF-8", "TZ": ENGINE_TIME_ZONE})
    except (OSError, subprocess.TimeoutExpired):
        raise InvalidPlan("目标表创建或核验未完成，请检查 Worker 的 JDBC 环境和目标数据库") from None
    if result.returncode:
        raise InvalidPlan("目标表创建或核验失败，请检查目标库连接、建表权限和 Worker 驱动")
    layout, actual = None, []
    for line in result.stdout.splitlines():
        parts = line.split(b"\t")
        values = [None if value == b"-" else base64.b64decode(value, validate=True).decode("utf-8")
                  for value in parts[1:]]
        if parts[0] == b"LAYOUT" and layout is None:
            layout = values
        elif parts[0] == b"COL" and len(values) == 5:
            actual.append(values)
        else:
            raise InvalidPlan("无法核对目标表结构")
    if not layout or any(value is None for value in layout):
        raise InvalidPlan("目标表模型不可用")
    verify_created_table(plan, layout, actual)


def query_keys(query):
    return {key.lower() for key, _ in parse_qsl(query, keep_blank_values=True)}


def parse_address(name, spec, url, schema):
    """按产品的地址形态核对 JDBC 地址，返回 (主机, 端口, 库)。

    path       jdbc:<前缀>://主机[:端口]/<库>[?参数]
    flight     jdbc:arrow-flight-sql://主机[:端口][/]?database=<库>[&参数]
    dm         jdbc:dm://主机[:端口][/<库>][?参数]
    oracle     jdbc:oracle:thin:@主机:端口:SID 或 jdbc:oracle:thin:@//主机:端口/服务名
    sqlserver  jdbc:sqlserver://主机[:端口];databaseName=<库>[;参数]
    sybase     jdbc:sybase:Tds:主机:端口/<库>[?参数]
    sqlite     jdbc:sqlite:/绝对路径
    """
    mismatch = InvalidPlan("Worker JDBC 地址与发布计划不符")
    separate = InvalidPlan("Worker 凭据须独立于 JDBC 地址")
    form = spec["form"]
    if form == "oracle":
        matched = ORACLE_URL.fullmatch(url)
        if matched is None:
            raise mismatch
        return matched.group(1).lower(), int(matched.group(2) or spec["port"]), matched.group(3)
    if form == "sqlserver":
        matched = SQLSERVER_URL.fullmatch(url)
        if matched is None:
            raise mismatch
        settings = {}
        for item in filter(None, matched.group(3).split(";")):
            key, _, value = item.partition("=")
            if key.lower() in settings:
                raise mismatch
            settings[key.lower()] = value
        if settings.keys() & CREDENTIAL_KEYS:
            raise separate
        database = settings.get("databasename") or settings.get("database")
        if not database or not re.fullmatch(r"[A-Za-z0-9_$#-]{1,128}", database):
            raise mismatch
        return matched.group(1).lower(), int(matched.group(2) or spec["port"]), database
    if form == "sybase":
        matched = SYBASE_URL.fullmatch(url)
        if matched is None:
            raise mismatch
        if query_keys((matched.group(4) or "?")[1:]) & CREDENTIAL_KEYS:
            raise separate
        return matched.group(1).lower(), int(matched.group(2)), matched.group(3)
    if form == "sqlite":
        matched = SQLITE_URL.fullmatch(url)
        if matched is None or ".." in matched.group(1).split("/"):
            raise mismatch
        return "localhost", 0, matched.group(1)
    address = urlsplit(url[5:])
    try:
        port = address.port
    except ValueError:
        raise mismatch from None
    if (address.scheme != spec["scheme"] or not address.hostname or address.username is not None
            or address.password is not None or address.fragment):
        raise mismatch
    keys = query_keys(address.query)
    if keys & CREDENTIAL_KEYS:
        raise separate
    if spec["scheme"] in MYSQL_PROTOCOL and keys & SESSION_KEYS:
        raise InvalidPlan("Worker JDBC 地址不能设置时区、会话变量或关闭截断检查的参数")
    parameters = unquote(address.query).lower()
    if any(text in parameters for text in RESERVED_PARAMETER_TEXT.get(spec["scheme"], ())):
        raise InvalidPlan("Worker JDBC 地址不能设置时区或驱动实现版本的参数")
    if form == "flight":
        named = [value for key, value in parse_qsl(address.query, keep_blank_values=True) if key.lower() == "database"]
        if address.path not in ("", "/") or len(named) != 1 or not named[0]:
            raise mismatch
        return address.hostname.lower().rstrip("."), port or spec["port"], named[0]
    database = unquote(address.path, errors="strict")[1:]
    if form == "path" and (not address.path.startswith("/") or not database):
        raise mismatch
    if spec["scope"] == "database" and database != schema:
        raise mismatch
    return address.hostname.lower().rstrip("."), port or spec["port"], database


def connection(bindings, plan, side):
    name = plan[side + "Product"]
    schema = plan[side + "Schema"]
    binding = bindings.get(plan[side + "DatabaseId"])
    if not isinstance(binding, dict) or binding.get("product") != name:
        raise InvalidPlan("Worker 未配置与计划产品匹配的数据连接")
    schemas = binding.get("schemas")
    if not identifiers(schemas, 1, 256) or schema not in schemas:
        raise InvalidPlan("Worker 绑定未授权此物理库或模式")
    url, username, password = (binding.get(key) for key in ("jdbcUrl", "username", "password"))
    if not isinstance(username, str) or not username.strip() or not isinstance(password, str):
        raise InvalidPlan("Worker 连接凭据不完整")
    if not isinstance(url, str) or not url.startswith("jdbc:") or any(ord(ch) < 33 for ch in url):
        raise InvalidPlan("Worker JDBC 地址无效")
    spec = PRODUCTS[name]
    host, port, database = parse_address(name, spec, url, schema)
    # 第四项保留前导斜杠，实时同步从中取 PostgreSQL 的库名。
    endpoint = (spec["scheme"], host, port, "/" + database, schema)
    if name == DORIS and side == "target":
        return doris_sink(binding, plan, port, username, password), endpoint
    if side == "target" and spec["target_parameter"]:
        url += ("&" if "?" in url else "?") + spec["target_parameter"]
    settings = {"plugin_name": "Jdbc", "url": url, "driver": spec["driver"], "username": username,
                "password": password}
    settings.update(spec["options"])
    return settings, endpoint


def doris_sink(binding, plan, query_port, username, password):
    nodes = binding.get("dorisFeNodes")
    if not isinstance(nodes, list) or not 1 <= len(nodes) <= 16:
        raise InvalidPlan("Worker 未配置 Doris FE 的 HTTP 地址")
    for node in nodes:
        matched = FE_NODE.fullmatch(node) if isinstance(node, str) else None
        if matched is None or not 1 <= int(matched.group(1)) <= 65535:
            raise InvalidPlan("Doris FE 的 HTTP 地址须使用主机和端口")
    # 开启两阶段提交，数据在 SeaTunnel 提交后才对查询可见；标签前缀每次运行唯一，重跑不会撞上旧标签。
    # 始终启用严格转换，默认拒绝容错。只有平台显式授权的 IGNORE 才允许跳过被 Doris 拒绝的行。
    # 表模型由平台在发布时核对：DUPLICATE KEY 表追加，UNIQUE KEY 表由 Doris 按键覆盖，这里不需要写入键。
    return {"plugin_name": "Doris", "fenodes": ",".join(nodes), "query-port": query_port,
            "username": username, "password": password,
            "database": plan["targetSchema"], "table": plan["targetTable"],
            "sink.label-prefix": "dh_fs_" + uuid.uuid4().hex, "sink.enable-2pc": True, "sink.max-retries": 0,
            "doris.batch.size": plan["batchSize"],
            "schema_save_mode": "ERROR_WHEN_SCHEMA_NOT_EXIST", "data_save_mode": "APPEND_DATA",
            "doris.config": {"format": "json", "read_json_by_line": "true",
                             "strict_mode": "true", "max_filter_ratio": "1" if plan.get("dirtyDataStrategy") == "IGNORE" else "0"}}


def quote(product, name):
    opening, closing = PRODUCTS[product]["quotes"]
    return f"{opening}{name}{closing}"


def table_sql(plan, side):
    product = plan[side + "Product"]
    return ".".join(quote(product, plan[side + suffix]) for suffix in ("Schema", "Table"))


def source_query(plan):
    """读取语句。字段名与目标不同时用目标字段名作别名，下游按目标字段名生成写入语句。"""
    product = plan["sourceProduct"]
    projection = ", ".join(
        quote(product, origin) if origin == target else f"{quote(product, origin)} AS {quote(product, target)}"
        for origin, target in zip(plan["sourceColumns"], plan["columns"]))
    return f"SELECT {projection} FROM {table_sql(plan, 'source')}"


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
    if PRODUCTS[product]["upsert"] == "conflict":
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
    source["query"] = source_query(plan)
    target = plan["targetProduct"]
    if target == DORIS and (plan.get("createTable") or {}).get("appendColumns"):
        sink["doris.config"]["columns"] = ",".join(quote(DORIS, column) for column in plan["columns"])
    if target != DORIS:
        sink.update({"batch_size": plan["batchSize"], "max_retries": 0, "data_save_mode": "APPEND_DATA"})
        if plan["upsertKeys"] and PRODUCTS[target]["upsert"] == "dialect":
            # Oracle、达梦、SQL Server、DB2、openGauss 的按主键写入需要 MERGE 等方言语句，
            # 由 SeaTunnel 按目标字段名和主键生成；来源语句已把字段名对齐到目标。
            # 表路径按 SeaTunnel 的约定：库名取自地址；库内另有模式的产品把模式写在表名前。
            scoped = PRODUCTS[target]["scope"] == "schema"
            sink.update({"generate_sink_sql": True, "database": target_endpoint[3][1:] or plan["targetSchema"],
                         "table": f"{plan['targetSchema']}.{plan['targetTable']}" if scoped else plan["targetTable"],
                         "primary_keys": plan["upsertKeys"], "enable_upsert": True,
                         "schema_save_mode": "ERROR_WHEN_SCHEMA_NOT_EXIST"})
        else:
            sink.update({"query": sink_statement(plan), "schema_save_mode": "IGNORE"})
    return {"env": {"job.mode": "BATCH", "parallelism": 1, "job.retry.times": 0},
            "source": [source], "transform": [], "sink": [sink]}


class EngineOutput:
    """引擎输出逐行看过即丢，只记下最后一条异常和读写行数。

    引擎可能打印作业配置、连接地址或 JDBC 错误内容，所以原文既不落盘也不进 DS 日志；
    留下的异常只有一行，并抹掉本次作业用到的账号和密码。
    """

    LINE_BYTES = 4096
    PROBLEM = re.compile(r'(?:^Caused by: |Exception StackTrace:\s*|^Exception in thread "[^"]*" )(\S.*)')
    # 引擎被停止或收尾时抛出的异常不是失败原因。
    AFTERMATH = re.compile(r"InterruptedException|CancellationException|HazelcastInstanceNotActiveException")
    COUNT = re.compile(r"Total (Read|Write|Failed) Count\s*:\s*(\d+)")

    def __init__(self, accounts, passwords):
        # 账号常与产品同名（postgres、mysql），只抹独立出现的，免得把异常类名抹花；密码出现在哪里都抹掉。
        masks = [re.escape(value) for value in sorted(set(passwords), key=len, reverse=True) if value]
        masks += [rf"(?<![A-Za-z0-9_]){re.escape(value)}(?![A-Za-z0-9_])"
                  for value in sorted(set(accounts), key=len, reverse=True) if value]
        self.credentials = re.compile("|".join(masks)) if masks else None
        self.problem = ""
        self.counts = {}
        self.rest = b""

    def feed(self, chunk):
        lines = (self.rest + chunk).split(b"\n")
        # 没有换行的超长输出只留开头，内存占用不随输出增长。
        self.rest = lines.pop()[:self.LINE_BYTES]
        for line in lines:
            self.read(line)

    def end(self):
        self.read(self.rest)
        self.rest = b""

    def read(self, raw):
        line = raw[:self.LINE_BYTES].decode("utf-8", "replace").rstrip()
        problem = self.PROBLEM.search(line)
        if problem:
            # 同一段异常里越靠后的原因越接近根因，所以后出现的覆盖先出现的。
            if not self.AFTERMATH.search(problem.group(1)):
                self.problem = problem.group(1)
            return
        count = self.COUNT.search(line)
        if count:
            self.counts[count.group(1)] = int(count.group(2))

    def reason(self):
        """脱敏后的失败原因；引擎输出里没有可识别的异常时为空。"""
        return safe_text(self.credentials.sub("***", self.problem) if self.credentials else self.problem)

    def rows(self):
        """读写行数的说明；引擎没有给出统计时为空。"""
        if "Read" not in self.counts or "Write" not in self.counts:
            return ""
        text = f"，读取 {self.counts['Read']} 行，写入 {self.counts['Write']} 行"
        unwritten = self.counts.get("Failed", 0)
        return text + (f"，未写入 {unwritten} 行" if unwritten else "")


def take_slot(concurrency, cancelled):
    """占用任务在本机的一个并发名额，返回持有它的文件描述符；cancelled 返回真时放弃，返回 None。

    名额是任务目录下编号文件上的独占锁。描述符不会传给引擎进程，所以名额只跟着启动器走：
    启动器正常结束、失败或被杀掉，系统都会立即放开这把锁。
    """
    directory = Path(SLOT_DIR) / f"datahub-full-sync-{os.getuid()}-{concurrency['taskId']}"
    try:
        os.mkdir(directory, 0o700)
    except FileExistsError:
        pass
    # 目录建在所有用户都能写的位置：不是自己独占的真实目录就不用，免得被人引到别处或占住名额。
    owner = os.lstat(directory)
    if not stat.S_ISDIR(owner.st_mode) or owner.st_uid != os.getuid() or owner.st_mode & 0o022:
        raise InvalidPlan("无法使用本机的并发名额目录，请检查 Worker 上该目录的归属和权限")
    while not cancelled():
        for number in range(concurrency["limit"]):
            slot = os.open(directory / str(number), os.O_RDWR | os.O_CREAT | os.O_NOFOLLOW, 0o600)
            try:
                fcntl.flock(slot, fcntl.LOCK_EX | fcntl.LOCK_NB)
                return slot
            except BlockingIOError:
                os.close(slot)
        time.sleep(SLOT_POLL_SECONDS)
    return None


def wait_for_slot(concurrency):
    """等到本任务有空闲的并发名额；等待期间收到停止信号就放弃，返回 None。"""
    previous = {number: signal.getsignal(number) for number in (signal.SIGTERM, signal.SIGINT)}
    flag = StopFlag()
    rounds = 0

    def cancelled():
        nonlocal rounds
        rounds += 1
        # 每轮开始前问一次：问到第二次说明第一轮没拿到。直接拿到名额的任务不往日志里添内容。
        if rounds == 2:
            print(f"SeaTunnel 等待并发名额：本任务在这台 Worker 上最多同时同步 {concurrency['limit']} 张表", flush=True)
        return flag.requested

    try:
        slot = take_slot(concurrency, cancelled)
    finally:
        for number, handler in previous.items():
            # 不是由 Python 安装的处理方式读出来是 None，无法原样装回，恢复成系统默认。
            signal.signal(number, signal.SIG_DFL if handler is None else handler)
    # 恢复信号处理之前到达的停止信号都记在 flag 里，拿到名额也要放弃。
    if slot is not None and flag.requested:
        os.close(slot)
        return None
    return slot


def follow(child, output, cancelled, seconds=None):
    """读走引擎的输出直到它退出，返回退出状态；被取消或超过 seconds 秒仍未退出时返回 None。

    输出必须一直有人读：管道写满后引擎会卡在打印日志上，既不结束也不响应停止。
    """
    deadline = None if seconds is None else time.monotonic() + seconds
    tail = 64
    while not cancelled() and (deadline is None or time.monotonic() < deadline):
        exited = child.poll() is not None
        if not select.select([child.stdout], [], [], 0 if exited else 0.25)[0]:
            if exited:
                return child.returncode
            continue
        chunk = os.read(child.stdout.fileno(), 65536)
        if chunk:
            output.feed(chunk)
            if exited:
                # 引擎退出后只读完管道里已有的内容，不陪仍握着管道的后代进程读下去。
                tail -= 1
                if tail == 0:
                    return child.returncode
            continue
        # 管道已关闭，引擎不会再有输出，只等它退出。
        try:
            return child.wait(timeout=0.25)
        except subprocess.TimeoutExpired:
            pass
    return None


def run_engine(config, work, output, jvm=""):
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
               f"-Xms128m -Xmx512m -XX:ActiveProcessorCount=4 -XX:-HeapDumpOnOutOfMemoryError {jvm}").rstrip()
    command = [str(SEATUNNEL_HOME / "bin/seatunnel.sh"), "--config", str(config), "-m", "local",
               f"-DJvmOption={options}"]
    environment = {"SEATUNNEL_HOME": str(SEATUNNEL_HOME), "JAVA_HOME": str(JAVA_HOME),
                   "HAZELCAST_CONFIG": str(hazelcast), "SEATUNNEL_CONFIG": str(engine),
                   "PATH": str(JAVA_HOME / "bin") + ":/usr/bin:/bin", "LANG": "C.UTF-8", "TZ": ENGINE_TIME_ZONE}
    # 引擎可能打印作业配置或 JDBC 错误内容：输出只交给 EngineOutput 筛选，DS 只接收包装程序的状态日志。
    with subprocess.Popen(command, cwd=work, env=environment, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE,
                          stderr=subprocess.STDOUT, bufsize=0, start_new_session=True) as child:
        try:
            status = follow(child, output, lambda: stopped)
            if status is not None:
                return status
            try:
                os.killpg(child.pid, signal.SIGTERM)
                if follow(child, output, lambda: False, 10) is None:
                    os.killpg(child.pid, signal.SIGKILL)
                    child.wait()
            except ProcessLookupError:
                pass
            return 143
        finally:
            output.end()


class StreamFailure(Exception):
    """实时同步无法继续；消息直接写入 DS 任务日志，不得包含凭据或引擎原文。"""


class ZetaUnreachable(Exception):
    pass


def validate_stream_plan(plan):
    if plan.keys() != CDC_PLAN_FIELDS:
        raise InvalidPlan("实时同步计划字段无效")
    task = plan["taskId"]
    if not isinstance(task, str) or not DATABASE_ID.fullmatch(task) or int(task) > MAX_TASK_ID:
        raise InvalidPlan("实时同步计划的任务编号无效")
    for side in ("source", "target"):
        database_id = plan[side + "DatabaseId"]
        if not isinstance(database_id, str) or not DATABASE_ID.fullmatch(database_id) or int(database_id) >= 2**63:
            raise InvalidPlan("同步计划的数据源编号无效")
        if not identifier(plan[side + "Schema"]):
            raise InvalidPlan("同步计划的库名或模式名无效")
    if plan["sourceProduct"] not in CDC_SOURCES or plan["targetProduct"] not in CDC_TARGETS:
        raise InvalidPlan("实时同步暂只支持 MySQL、PostgreSQL 来源写入 MySQL、PostgreSQL 目标")
    tables = plan["tables"]
    if (not isinstance(tables, list) or not 1 <= len(tables) <= 100
            or any(not isinstance(item, dict) or item.keys() != {"source", "target"} for item in tables)
            or not identifiers([item["source"] for item in tables], 1, 100)
            or not identifiers([item["target"] for item in tables], 1, 100)):
        raise InvalidPlan("实时同步的表映射无效")
    if type(plan["batchSize"]) is not int or not 1 <= plan["batchSize"] <= 10000:
        raise InvalidPlan("批次大小须为 1 至 10000")
    if plan["startupMode"] not in CDC_STARTUP or type(plan["syncDelete"]) is not bool:
        raise InvalidPlan("实时同步的启动方式或删除处理方式无效")
    if (type(plan["retryTimes"]) is not int or not 0 <= plan["retryTimes"] <= 1000
            or type(plan["retryIntervalSeconds"]) is not int or not 0 <= plan["retryIntervalSeconds"] <= 604800):
        raise InvalidPlan("实时同步的失败重试设置无效")


def make_stream_job(plan, bindings):
    """生成提交给 Zeta 的多表 CDC 作业；凭据只进入提交请求，不落盘、不写日志。"""
    if not isinstance(bindings, dict):
        raise InvalidPlan("Worker 数据连接配置无效")
    source, source_endpoint = connection(bindings, plan, "source")
    sink, target_endpoint = connection(bindings, plan, "target")
    routes = [(item["source"], item["target"]) for item in plan["tables"]]
    if source_endpoint == target_endpoint and any(origin == target for origin, target in routes):
        raise InvalidPlan("来源和目标是同一个物理表")
    task = plan["taskId"]
    name = STREAM_NAME.format(task=task)
    product = plan["sourceProduct"]
    source_schema = plan["sourceSchema"]
    # CDC 连接器用完整路径标识表：MySQL 是 库.表，PostgreSQL 是 库.模式.表。
    if product == "POSTGRESQL":
        database = source_endpoint[3].lstrip("/")
        if not identifier(database):
            raise InvalidPlan("实时同步要求 PostgreSQL 库名为普通英文标识符")
        prefix = f"{database}.{source_schema}."
    else:
        database = source_schema
        prefix = f"{database}."
    reader = {"plugin_name": CDC_SOURCES[product], "plugin_output": "changes", "url": source["url"],
              "username": source["username"], "password": source["password"], "database-names": [database],
              "table-names": [prefix + origin for origin, _ in routes],
              "startup.mode": CDC_STARTUP[plan["startupMode"]], "schema-changes.enabled": False}
    binding = bindings[plan["sourceDatabaseId"]]
    zone = binding.get("serverTimeZone")
    if zone is not None:
        if not isinstance(zone, str) or not TIME_ZONE.fullmatch(zone):
            raise InvalidPlan("Worker 绑定的 serverTimeZone 无效")
        reader["server-time-zone"] = zone
    if product == "POSTGRESQL":
        # 复制槽和发布按任务命名，一个任务只占一个槽；发布只包含本任务的表，不要求超级用户。
        reader.update({"slot.name": name, "decoding.plugin.name": "pgoutput",
                       "debezium": {"publication.name": name, "publication.autocreate.mode": "filtered"}})
    else:
        # 同一来源上的每个读取端需要不同的 server-id；取值须在 MySQL 允许的 32 位范围内。
        reader["server-id"] = str(1_500_000_000 + int(task) % 1_000_000_000)
    transforms = []
    stage = "changes"
    renamed = [(origin, target) for origin, target in routes if origin != target]
    if renamed:
        # 只改写名称不同的表，逐表精确匹配；未列出的表保持原名。
        transforms.append({"plugin_name": "TableRename", "plugin_input": stage, "plugin_output": "renamed",
                           "table_transform": [
                               {"table_path": prefix + origin,
                                "replacements_with_regex": [{"replace_from": f"^{origin}$", "replace_to": target}]}
                               for origin, target in renamed]})
        stage = "renamed"
    if not plan["syncDelete"]:
        transforms.append({"plugin_name": "FilterRowKind", "plugin_input": stage, "plugin_output": "kept",
                           "exclude_kinds": ["DELETE"]})
        stage = "kept"
    target_schema = plan["targetSchema"]
    if plan["targetProduct"] == "POSTGRESQL":
        target_database = target_endpoint[3].lstrip("/")
        table = target_schema + ".${table_name}"
    else:
        target_database = target_schema
        table = "${table_name}"
    # 目标表必须已存在；按主键写入，断点恢复后的重放不会产生重复行。
    sink.update({"plugin_input": stage, "generate_sink_sql": True, "database": target_database, "table": table,
                 "primary_keys": ["${primary_key}"], "enable_upsert": True, "batch_size": plan["batchSize"],
                 "max_retries": 0, "schema_save_mode": "ERROR_WHEN_SCHEMA_NOT_EXIST",
                 "data_save_mode": "APPEND_DATA"})
    env = {"job.mode": "STREAMING", "job.name": name, "parallelism": 1, "checkpoint.interval": 10000,
           "checkpoint.retain-after-job-cancelled": True, "job.retry.times": plan["retryTimes"],
           "job.retry.interval.seconds": plan["retryIntervalSeconds"]}
    return {"env": env, "source": [reader], "transform": transforms, "sink": [sink]}


def stream_parameters(args):
    """DS 把启动参数逐个放到 -i 后面，顺序不固定；只接受平台生成的三个参数。"""
    if len(args) != 6 or any(args[index] != "-i" for index in (0, 2, 4)):
        raise InvalidPlan("调度参数不符合实时同步约定")
    values = {}
    for item in (args[1], args[3], args[5]):
        key, separator, value = item.partition("=")
        if not separator or key in values:
            raise InvalidPlan("调度参数不符合实时同步约定")
        values[key] = value
    if (values.keys() != STREAM_PARAMETERS or not STREAM_REQUEST.fullmatch(values["full_sync_request_id"])
            or not STREAM_NUMBER.fullmatch(values["full_sync_run"])
            or not STREAM_NUMBER.fullmatch(values["full_sync_base"])):
        raise InvalidPlan("调度参数不符合实时同步约定")
    run, base = int(values["full_sync_run"]), int(values["full_sync_base"])
    if base > run:
        raise InvalidPlan("调度参数不符合实时同步约定")
    return run, base


def safe_text(value):
    """引擎错误可能回显连接地址或作业配置：只取首行，脱敏并截断。"""
    line = next((part.strip() for part in str(value).splitlines() if part.strip()), "")
    line = URL_USER.sub("//***@", SECRET.sub(r"\1\2***", line))
    return line[:300]


class NoRedirect(urlrequest.HTTPRedirectHandler):
    def redirect_request(self, *_args, **_kwargs):
        return None


class Zeta:
    """常驻 Zeta 服务的 REST 接口；只使用提交、查询和停止三个操作。"""

    def __init__(self, cluster):
        if not isinstance(cluster, dict) or not cluster.keys() <= {"restUrl", "username", "password", "caFile"}:
            raise InvalidPlan("Worker 的 Zeta 服务配置无效")
        url = cluster.get("restUrl")
        if not isinstance(url, str) or any(ord(ch) < 33 for ch in url):
            raise InvalidPlan("Worker 未配置 Zeta 服务地址")
        address = urlsplit(url)
        if (address.scheme not in ("http", "https") or not address.hostname or address.username is not None
                or address.password is not None or address.query or address.fragment):
            raise InvalidPlan("Zeta 服务地址须为不含账号和参数的 http 或 https 地址")
        self.base = url.rstrip("/")
        username, password = cluster.get("username"), cluster.get("password")
        if (username is None) != (password is None) or username is not None and (
                not isinstance(username, str) or not username or not isinstance(password, str)):
            raise InvalidPlan("Zeta 服务账号须与口令同时配置")
        self.authorization = None
        if username is not None:
            token = base64.b64encode(f"{username}:{password}".encode("utf-8")).decode("ascii")
            self.authorization = "Basic " + token
        ca_file = cluster.get("caFile")
        if ca_file is not None and (not isinstance(ca_file, str) or address.scheme != "https"):
            raise InvalidPlan("caFile 只用于 https 的 Zeta 服务地址")
        # 直连 Zeta：不读取 Worker 环境里的代理设置，也不跟随跳转，账号只发给 cluster.json 写明的地址。
        handlers = [urlrequest.ProxyHandler({}), NoRedirect()]
        if address.scheme == "https":
            handlers.append(urlrequest.HTTPSHandler(context=ssl.create_default_context(cafile=ca_file)))
        self.opener = urlrequest.build_opener(*handlers)

    def call(self, method, path, body=None):
        """返回 (HTTP 状态, 解析后的 JSON 或 None)；连接不上抛出 ZetaUnreachable。"""
        headers = {"Accept": "application/json"}
        data = None
        if body is not None:
            data = json.dumps(body, ensure_ascii=True).encode("utf-8")
            headers["Content-Type"] = "application/json"
        if self.authorization:
            headers["Authorization"] = self.authorization
        request = urlrequest.Request(self.base + path, data=data, headers=headers, method=method)
        try:
            with self.opener.open(request, timeout=20) as response:
                status, raw = response.status, response.read(4 * 1024 * 1024)
        except urlerror.HTTPError as failure:
            status, raw = failure.code, failure.read(1024 * 1024)
        except (urlerror.URLError, OSError) as failure:
            raise ZetaUnreachable() from failure
        try:
            return status, json.loads(raw)
        except ValueError:
            return status, None

    def status(self, job):
        """返回 (作业状态, 脱敏后的错误首行)；Zeta 没有该作业的记录时状态为 None。"""
        code, body = self.call("GET", f"/job-info/{job}")
        if code in (401, 403):
            raise StreamFailure("Zeta 服务拒绝了 Worker 的账号，请核对 cluster.json")
        if code != 200 or not isinstance(body, dict):
            raise ZetaUnreachable()
        state = body.get("jobStatus")
        if str(body.get("jobId", "")) != str(job) or not isinstance(state, str) or not state:
            return None, ""
        return state, safe_text(body.get("errorMsg") or "")

    def submit(self, job, config, name, restore_from=None):
        """提交作业。返回 True 表示已受理；按断点恢复而来源作业没有可用断点时返回 False。"""
        query = {"jobId": str(job), "jobName": name}
        if restore_from is not None:
            query.update({"restoreMode": "CHECKPOINT", "restoreSourceJobId": str(restore_from)})
        code, body = self.call("POST", "/submit-job?" + urlencode(query, quote_via=urlquote), config)
        if code == 200 and isinstance(body, dict) and str(body.get("jobId", "")) == str(job):
            return True
        if code in (401, 403):
            raise StreamFailure("Zeta 服务拒绝了 Worker 的账号，请核对 cluster.json")
        message = body.get("message") if isinstance(body, dict) else None
        if restore_from is not None and isinstance(message, str) and "No checkpoint found" in message:
            return False
        raise StreamFailure("Zeta 未受理作业：" + (safe_text(message) or f"HTTP {code}"))

    def stop(self, job, savepoint):
        code, _ = self.call("POST", "/stop-job", {"jobId": job, "isStopWithSavePoint": savepoint})
        return code == 200


class StopFlag:
    def __init__(self):
        self.requested = False
        for signum in (signal.SIGTERM, signal.SIGINT):
            signal.signal(signum, self.request)

    def request(self, _signum, _frame):
        self.requested = True

    def wait(self, seconds):
        """分段等待，收到停止信号立即返回 True。"""
        deadline = time.monotonic() + seconds
        while not self.requested and time.monotonic() < deadline:
            time.sleep(min(0.25, max(0.0, deadline - time.monotonic())))
        return self.requested


def end_job(zeta, job, seconds, pause):
    """停止作业并等它结束，返回是否已确认结束。

    先带保存点停止；保存点是异步的，作业还在读全量或状态异常时可能迟迟停不下来，
    等到一半时间仍未结束就直接取消，取消后保留的普通断点同样可以恢复。
    """
    started = time.monotonic()
    cancelled = not zeta.stop(job, True)
    if cancelled:
        zeta.stop(job, False)
    while True:
        state, _ = zeta.status(job)
        if state is None or state in ENDED:
            return True
        elapsed = time.monotonic() - started
        if elapsed >= seconds:
            return False
        if not cancelled and elapsed >= seconds / 2:
            cancelled = True
            zeta.stop(job, False)
        pause(1)


def ensure_ended(zeta, job, flag):
    """启动新作业前确认旧作业不再读写；仍在运行就停止它，一个任务任何时刻只允许一个作业。"""
    state, _ = zeta.status(job)
    if state is None or state in ENDED:
        return

    def pause(seconds):
        if flag.wait(seconds):
            raise StreamFailure("启动过程中收到停止请求")

    print(f"SeaTunnel 上一次启动的作业 {job} 仍为 {state}，先停止它", flush=True)
    if not end_job(zeta, job, PREVIOUS_STOP_WAIT_SECONDS, pause):
        raise StreamFailure(f"上一次启动的作业 {job} 未能停止，请在 Zeta 上处理后再启动")


def start_stream(zeta, config, name, task, run, base, flag):
    """按启动序号提交作业：本次序号的作业已在运行就接管，否则从最近的断点恢复，没有断点才全新启动。"""
    job = task * JOB_ID_SPAN + run
    state, _ = zeta.status(job)
    if state is not None:
        if state in ENDED:
            raise StreamFailure(f"作业 {job} 已结束（{state}），请在平台重新启动")
        print(f"SeaTunnel 接管已在运行的实时同步作业 {job}", flush=True)
        return job
    # 之前每次启动对应一个作业，从近到远找出留有断点的那一个；base 之前的属于已放弃的断点链，只确认停止。
    oldest = max(1, run - RESTORE_LOOKBACK)
    for previous in range(run - 1, oldest - 1, -1):
        source = task * JOB_ID_SPAN + previous
        ensure_ended(zeta, source, flag)
        if previous < base:
            continue
        if zeta.submit(job, config, name, restore_from=source):
            print(f"SeaTunnel 实时同步作业 {job} 已提交，从作业 {source} 的断点继续", flush=True)
            return job
    if not zeta.submit(job, config, name):
        raise StreamFailure("Zeta 未受理作业")
    reason = "重新开始" if run == base else "没有找到可恢复的断点"
    print(f"SeaTunnel 实时同步作业 {job} 已提交（{reason}，按任务的启动方式读取）", flush=True)
    return job


def guard_stream(zeta, job, flag):
    """守护作业直到它结束或收到停止信号；返回本程序的退出状态。"""
    unreachable_since = None
    missing = 0
    last_state = None
    reported = time.monotonic()
    while True:
        if flag.wait(POLL_SECONDS):
            return stop_stream(zeta, job)
        try:
            state, problem = zeta.status(job)
        except ZetaUnreachable:
            unreachable_since = unreachable_since or time.monotonic()
            if time.monotonic() - unreachable_since >= UNREACHABLE_SECONDS:
                print("SeaTunnel 持续无法访问 Zeta 服务，作业状态未知；请核对 Zeta 后在平台重新启动", file=sys.stderr)
                return 1
            continue
        unreachable_since = None
        if state is None:
            # Zeta 重启且未持久化作业信息时会查不到；连续多次才认定，避免把瞬时空响应当成作业丢失。
            missing += 1
            if missing >= 3:
                print(f"SeaTunnel 在 Zeta 上找不到作业 {job}，请在平台重新启动以从断点继续", file=sys.stderr)
                return 1
            continue
        missing = 0
        if state in ENDED:
            detail = f"：{problem}" if problem else ""
            print(f"SeaTunnel 实时同步作业 {job} 已结束，状态={state}{detail}", file=sys.stderr)
            return 1
        if state != last_state or time.monotonic() - reported >= HEARTBEAT_SECONDS:
            print(f"SeaTunnel 实时同步作业 {job} 状态={state}", flush=True)
            last_state, reported = state, time.monotonic()


def stop_stream(zeta, job):
    """收到 DS 的停止信号：停止 Zeta 作业，并在 DS 强杀本进程前尽量确认结果。"""
    try:
        if end_job(zeta, job, STOP_WAIT_SECONDS, time.sleep):
            print(f"SeaTunnel 实时同步作业 {job} 已停止", file=sys.stderr)
            return 143
    except (ZetaUnreachable, StreamFailure):
        print(f"SeaTunnel 未能确认作业 {job} 已停止，请在 Zeta 上核对", file=sys.stderr)
        return 143
    print(f"SeaTunnel 已请求停止作业 {job}，Zeta 仍在收尾；下次启动前会再次确认", file=sys.stderr)
    return 143


def run_stream(plan, args):
    validate_stream_plan(plan)
    run, base = stream_parameters(args)
    try:
        config = make_stream_job(plan, read_json(BINDINGS_FILE, 256 * 1024))
        zeta = Zeta(read_json(CLUSTER_FILE, 64 * 1024))
    except InvalidPlan:
        raise
    except (OSError, ValueError, RecursionError):
        print("SeaTunnel 无法读取 Worker 上的数据连接配置或 Zeta 服务配置", file=sys.stderr)
        return 2
    flag = StopFlag()
    task = int(plan["taskId"])
    try:
        job = start_stream(zeta, config, STREAM_NAME.format(task=task), task, run, base, flag)
        return guard_stream(zeta, job, flag)
    except ZetaUnreachable:
        print("SeaTunnel 无法访问 Zeta 服务，请核对 cluster.json 中的地址和网络", file=sys.stderr)
        return 1
    except StreamFailure as failure:
        print(f"SeaTunnel {failure}", file=sys.stderr)
        return 1


def plan_path(args):
    if len(args) < 2 or args[0] not in ("--config", "-c"):
        raise InvalidPlan("需要 DolphinScheduler 生成的受管同步计划")
    return Path(args[1])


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
        plan = read_json(plan_path(args), 512 * 1024)
        if isinstance(plan, dict) and plan.get("mode") == CDC_MODE:
            return run_stream(plan, args[2:])
        config_path(args)
        validate_plan(plan)
        bindings = read_json(BINDINGS_FILE, 256 * 1024)
        job = make_job(plan, bindings)
        # 建表辅助程序和引擎各起一个 JVM，名额要在它们之前拿到，并一直持有到本进程结束。
        slot = wait_for_slot(plan["concurrency"]) if "concurrency" in plan else None
        if "concurrency" in plan and slot is None:
            print("SeaTunnel 已停止，尚未开始同步", file=sys.stderr)
            return 143
        try:
            if plan.get("createTable") is not None:
                prepare_target(plan, bindings[plan["targetDatabaseId"]])
            with (tempfile.TemporaryDirectory(prefix="datahub-seatunnel-", dir=SECRET_DIR) as secret,
                  tempfile.TemporaryDirectory(prefix="datahub-seatunnel-") as work):
                config = Path(secret) / "job.json"
                config.write_text(json.dumps(job, ensure_ascii=True), encoding="utf-8")
                print("SeaTunnel 开始执行受管批同步", flush=True)
                used = [bindings[plan[side]] for side in ("sourceDatabaseId", "targetDatabaseId")]
                output = EngineOutput([binding["username"] for binding in used],
                                      [binding["password"] for binding in used])
                status = run_engine(config, Path(work), output, PRODUCTS[plan["sourceProduct"]]["jvm"])
        finally:
            if slot is not None:
                os.close(slot)
    except InvalidPlan as failure:
        print(f"SeaTunnel {failure}", file=sys.stderr)
        return 2
    except (OSError, ValueError, RecursionError):
        print("SeaTunnel 无法读取配置或启动 Zeta 批任务", file=sys.stderr)
        return 2
    if status == 0:
        print("SeaTunnel 批同步成功" + output.rows(), flush=True)
        return 0
    if status == 143:
        print("SeaTunnel 已停止，请核对目标库中已提交的批次", file=sys.stderr)
        return 143
    print(f"SeaTunnel 批同步失败，进程退出状态={status}，请核对目标表已提交数据", file=sys.stderr)
    reason = output.reason()
    if reason:
        print(f"SeaTunnel 批同步失败原因（引擎输出的最后一条异常）：{reason}", file=sys.stderr)
    return 1


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
