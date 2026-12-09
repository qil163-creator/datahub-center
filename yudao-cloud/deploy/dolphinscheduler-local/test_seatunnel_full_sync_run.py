import contextlib
import copy
import http.server
import importlib.util
import io
import json
import os
from pathlib import Path
import signal
import socketserver
import tempfile
import threading
import time
import unittest
from unittest import mock
from urllib.parse import parse_qs, urlsplit


spec = importlib.util.spec_from_file_location("runner", Path(__file__).with_name("seatunnel-full-sync-run.py"))
runner = importlib.util.module_from_spec(spec)
spec.loader.exec_module(runner)


class SeaTunnelFullSyncRunnerTest(unittest.TestCase):
    def setUp(self):
        self.plan = {
            "sourceDatabaseId": "9007199254740993", "targetDatabaseId": "9007199254740994",
            "sourceProduct": "MARIADB", "targetProduct": "POSTGRESQL",
            "sourceSchema": "sync_source", "sourceTable": "source_table",
            "targetSchema": "public", "targetTable": "TargetTable",
            "columns": ["id", "label"], "sourceColumns": ["id", "label"], "batchSize": 250, "upsertKeys": [],
        }
        self.bindings = {
            "9007199254740993": {"product": "MARIADB", "schemas": ["sync_source"],
                                 "jdbcUrl": "jdbc:mariadb://source-maria:3306/sync_source",
                                 "username": "fixture", "password": 'test\\"password'},
            "9007199254740994": {"product": "POSTGRESQL", "schemas": ["public"],
                                 "jdbcUrl": "jdbc:postgresql://source-pg:5432/postgres",
                                 "username": "fixture", "password": ""},
        }

    def test_compiles_strict_bounded_append_and_preserves_worker_secret_as_value(self):
        runner.validate_plan(self.plan)
        job = runner.make_job(self.plan, self.bindings)
        self.assertEqual({"job.mode": "BATCH", "parallelism": 1, "job.retry.times": 0}, job["env"])
        self.assertEqual("org.mariadb.jdbc.Driver", job["source"][0]["driver"])
        self.assertEqual("SELECT `id`, `label` FROM `sync_source`.`source_table`", job["source"][0]["query"])
        self.assertEqual('INSERT INTO "public"."TargetTable" ("id", "label") VALUES (?, ?)',
                         job["sink"][0]["query"])
        self.assertEqual(0, job["sink"][0]["max_retries"])
        self.assertEqual(250, job["sink"][0]["batch_size"])
        self.assertEqual('test\\"password', json.loads(json.dumps(job))["source"][0]["password"])
        self.assertNotIn("password", self.plan)

    def test_periodic_plan_upserts_by_primary_key_without_extra_placeholders(self):
        self.plan["upsertKeys"] = ["id"]
        runner.validate_plan(self.plan)
        statement = runner.make_job(self.plan, self.bindings)["sink"][0]["query"]
        self.assertEqual('INSERT INTO "public"."TargetTable" ("id", "label") VALUES (?, ?) '
                         'ON CONFLICT ("id") DO UPDATE SET "label" = EXCLUDED."label"', statement)
        self.assertEqual(len(self.plan["columns"]), statement.count("?"))

        self.plan.update(columns=["tenant", "id", "label", "amount"],
                         sourceColumns=["tenant", "id", "label", "amount"], upsertKeys=["tenant", "id"])
        runner.validate_plan(self.plan)
        self.assertEqual('INSERT INTO "public"."TargetTable" ("tenant", "id", "label", "amount") VALUES (?, ?, ?, ?) '
                         'ON CONFLICT ("tenant", "id") DO UPDATE SET "label" = EXCLUDED."label", '
                         '"amount" = EXCLUDED."amount"', runner.sink_statement(self.plan))

    def create_plan(self, target):
        self.use_product("target", target)
        self.plan.update(columns=["id", "event_date"], sourceColumns=["id", "event_date"])
        template = {"columns": [{"name": "id", "type": "Int32" if target == "CLICKHOUSE" else "INT", "nullable": False},
                                {"name": "event_date", "type": "Date" if target == "CLICKHOUSE" else "DATE", "nullable": False}],
                    "partitionColumn": "event_date",
                    "appendColumns": [{"name": "label", "type": "STRING", "value": "中文 O'Brien"}]}
        if target != "CLICKHOUSE":
            template.update(bucketColumn="id", bucketCount=3, replicaCount=2)
        self.plan["createTable"] = template
        return template

    def test_create_uses_target_dialect_and_appends_fixed_columns_after_the_write_projection(self):
        for target, partition in [("DORIS", "AUTO PARTITION BY RANGE (date_trunc(`event_date`, 'month')) ()"),
                                  ("STARROCKS", "PARTITION BY date_trunc('month', `event_date`)"),
                                  ("CLICKHOUSE", "PARTITION BY toYYYYMM(`event_date`) ORDER BY tuple()")]:
            with self.subTest(target=target):
                self.create_plan(target)
                runner.validate_plan(self.plan)
                ddl = runner.create_statement(self.plan)
                self.assertTrue(ddl.startswith("CREATE TABLE IF NOT EXISTS `ods`.`TargetTable`"))
                self.assertIn(partition, ddl)
                self.assertIn('DEFAULT "中文 O\'Brien"' if target == "DORIS" else "DEFAULT '中文 O''Brien'", ddl)
                if target != "CLICKHOUSE":
                    self.assertIn('DISTRIBUTED BY HASH(`id`) BUCKETS 3 PROPERTIES ("replication_num" = "2")', ddl)
                if target == "DORIS":
                    self.bindings[self.plan["targetDatabaseId"]]["dorisFeNodes"] = ["doris-fe:8030"]
                sink = runner.make_job(self.plan, self.bindings)["sink"][0]
                if target == "DORIS":
                    self.assertEqual("`id`,`event_date`", sink["doris.config"]["columns"])
                else:
                    self.assertNotIn("label", sink["query"])

    def test_invalid_create_options_fail_before_any_database_call(self):
        base = self.create_plan("DORIS")
        invalid = [{"columns": base["columns"][::-1]}, {"partitionColumn": "id"}, {"bucketCount": -1},
                   {"replicaCount": False}, {"appendColumns": {}}, {"sql": "custom statement"},
                   {"appendColumns": [{"name": "ID", "type": "INTEGER", "value": "1"}]},
                   {"appendColumns": [{"name": "f", "type": "STRING", "value": "a\\b"}]},
                   {"columns": [{**base["columns"][0], "type": "INT; SELECT 1"}, base["columns"][1]]}]
        for patch in invalid:
            with self.subTest(patch=patch), self.assertRaises(runner.InvalidPlan):
                runner.validate_plan({**self.plan, "createTable": {**base, **patch}})
        with self.assertRaises(runner.InvalidPlan):
            runner.validate_plan({**self.plan, "upsertKeys": ["id"]})
        with self.assertRaises(runner.InvalidPlan):
            runner.validate_plan({**self.plan, "targetProduct": "MYSQL"})
        self.create_plan("CLICKHOUSE")["replicaCount"] = 1
        with self.assertRaises(runner.InvalidPlan):
            runner.validate_plan(self.plan)

    def test_range_hash_and_decimal_metadata_match_actual_doris_layout(self):
        template = self.create_plan("DORIS")
        del template["bucketColumn"]
        template.update(bucketColumns=["id", "event_date"], comment="订单",
                        partitionRanges=[{"name": "p1", "lessThan": "2026-01-01"},
                                         {"name": "pmax", "lessThan": "MAXVALUE"}])
        template["appendColumns"] = [{"name": "fee", "type": "DECIMAL", "length": 16, "scale": 4,
                                      "description": "固定金额", "value": "0.01"}]
        runner.validate_plan(self.plan)
        sql = runner.create_statement(self.plan)
        self.assertIn("DUPLICATE KEY(`id`) COMMENT '订单'", sql)
        self.assertIn("DECIMAL(16,4) NOT NULL DEFAULT '0.01' COMMENT '固定金额'", sql)
        self.assertIn("DISTRIBUTED BY HASH(`id`, `event_date`) BUCKETS 3", sql)
        catalog = (") ENGINE=OLAP\nDUPLICATE KEY(`id`)\nCOMMENT '订单'\nPARTITION BY RANGE(`event_date`)\n"
                   "(PARTITION p1 VALUES [('0000-01-01'), ('2026-01-01')),\n"
                   "PARTITION pmax VALUES [('2026-01-01'), (MAXVALUE)))\n"
                   'DISTRIBUTED BY HASH(`id`, `event_date`) BUCKETS 3\nPROPERTIES (\n"replication_allocation" = "tag.location.default: 2"\n)')
        actual = [["id", "INT", "NO", "", None], ["event_date", "DATE", "NO", "", None],
                  ["fee", "DECIMAL(16, 4)", "NO", "", "0.0100"]]
        runner.verify_created_table(self.plan, [catalog], actual)
        for wrong in [catalog.replace("2026-01-01", "2026-02-01", 1),
                      catalog.replace("pmax", "new_range"), catalog.replace("(`id`, `event_date`)", "(`event_date`, `id`)")]:
            with self.assertRaises(runner.InvalidPlan):
                runner.verify_layout(self.plan, [wrong])
        for update in [{"bucketColumns": ["id", "id"]}, {"partitionUnit": "day"},
                       {"partitionRanges": [{"name": "p", "lessThan": "2026-02-29"}]},
                       {"comment": "换行\n"}, {"appendColumns": [{"name": "amount", "type": "DECIMAL", "length": 2,
                                                           "scale": 2, "value": "1.00"}]}]:
            with self.subTest(update=update), self.assertRaises(runner.InvalidPlan):
                runner.validate_plan({**self.plan, "createTable": {**template, **update}})

    def test_clickhouse_day_and_year_partitions_and_starrocks_string_length(self):
        for unit, function in [("day", "toYYYYMMDD"), ("year", "toYear")]:
            self.create_plan("CLICKHOUSE")["partitionUnit"] = unit
            runner.validate_plan(self.plan)
            self.assertIn(f"PARTITION BY {function}(`event_date`)", runner.create_statement(self.plan))
            runner.verify_layout(self.plan, ["MergeTree", f"{function}(event_date)", "tuple()"])
        template = self.create_plan("STARROCKS")
        extra = template["appendColumns"][0]
        extra.update(length=96, description="来源", value="同步")
        runner.validate_plan(self.plan)
        self.assertIn("VARCHAR(96) NOT NULL DEFAULT '同步' COMMENT '来源'", runner.create_statement(self.plan))
        extra["length"] = 4
        with self.assertRaises(runner.InvalidPlan):
            runner.validate_plan(self.plan)

    def test_reused_table_must_match_object_model_columns_and_frozen_defaults(self):
        self.create_plan("CLICKHOUSE")
        actual = [["id", "Int32", "", "", ""], ["event_date", "Date", "", "", ""],
                  ["label", "String", "", "DEFAULT", "'中文 O\\'Brien'"]]
        runner.verify_created_table(self.plan, ["MergeTree", "toYYYYMM(event_date)", "tuple()"], actual)
        for index, field, replacement in [(0, 0, "other"), (0, 1, "UInt32"), (0, 3, "MATERIALIZED"),
                                          (2, 3, ""), (2, 4, "'different'")]:
            changed = copy.deepcopy(actual)
            changed[index][field] = replacement
            with self.subTest(index=index, field=field), self.assertRaises(runner.InvalidPlan):
                runner.verify_created_table(self.plan, ["MergeTree", "toYYYYMM(event_date)", "tuple()"], changed)
        with self.assertRaises(runner.InvalidPlan):
            runner.verify_created_table(self.plan, ["ReplacingMergeTree", "toYYYYMM(event_date)", "tuple()"], actual)
        with self.assertRaises(runner.InvalidPlan):
            runner.verify_created_table(self.plan, ["MergeTree", "toYYYYMM(event_date)", "tuple()"], actual[:-1])

    def test_preexisting_table_layout_must_match_before_any_write(self):
        for target, partition, prop in [
            ("DORIS", "AUTO PARTITION BY RANGE (date_trunc(`event_date`, 'month'))", '"replication_allocation" = "tag.location.default: 2"'),
            ("STARROCKS", "PARTITION BY date_trunc('month', `event_date`)", '"replication_num" = "2"')
        ]:
            self.create_plan(target)
            ddl = f") ENGINE=OLAP\nDUPLICATE KEY(`id`)\n{partition}\nDISTRIBUTED BY HASH(`id`) BUCKETS 3\nPROPERTIES (\n{prop}\n)"
            runner.verify_layout(self.plan, [ddl])
            for incompatible in [ddl.replace("DUPLICATE", "UNIQUE"), ddl.replace("`event_date`", "`other`"),
                                 ddl.replace("BUCKETS 3", "BUCKETS 2"), ddl.replace(prop, ""), ddl.replace("month", "day")]:
                with self.subTest(target=target, ddl=incompatible), self.assertRaises(runner.InvalidPlan):
                    runner.verify_layout(self.plan, [incompatible])
        self.create_plan("CLICKHOUSE")
        for partition, order in [("", "tuple()"), ("toYYYYMM(event_date)", "id")]:
            with self.assertRaises(runner.InvalidPlan):
                runner.verify_layout(self.plan, ["MergeTree", partition, order])

    def test_mysql_family_targets_upsert_with_on_duplicate_key(self):
        self.plan.update(sourceProduct="POSTGRESQL", sourceSchema="public", sourceTable="source_table",
                         targetProduct="MARIADB", targetSchema="sync_source", targetTable="target_table",
                         upsertKeys=["id"])
        self.plan["sourceDatabaseId"], self.plan["targetDatabaseId"] = (
            self.plan["targetDatabaseId"], self.plan["sourceDatabaseId"])
        runner.validate_plan(self.plan)
        job = runner.make_job(self.plan, self.bindings)
        self.assertEqual('SELECT "id", "label" FROM "public"."source_table"', job["source"][0]["query"])
        self.assertEqual('INSERT INTO `sync_source`.`target_table` (`id`, `label`) VALUES (?, ?) '
                         'ON DUPLICATE KEY UPDATE `label` = VALUES(`label`)', job["sink"][0]["query"])
        self.assertEqual("APPEND_DATA", job["sink"][0]["data_save_mode"])

    def test_tables_made_only_of_key_columns_keep_existing_rows(self):
        self.plan["upsertKeys"] = ["id", "label"]
        runner.validate_plan(self.plan)
        self.assertEqual('INSERT INTO "public"."TargetTable" ("id", "label") VALUES (?, ?) '
                         'ON CONFLICT ("id", "label") DO NOTHING', runner.sink_statement(self.plan))
        self.plan["targetProduct"] = "MYSQL"
        self.assertEqual('INSERT INTO `public`.`TargetTable` (`id`, `label`) VALUES (?, ?) '
                         'ON DUPLICATE KEY UPDATE `id` = `id`', runner.sink_statement(self.plan))

    def doris_plan(self):
        """PostgreSQL → Doris：来源沿用夹具里的 PostgreSQL 连接，目标换成 Doris 绑定。"""
        self.plan.update(sourceDatabaseId="9007199254740994", sourceProduct="POSTGRESQL", sourceSchema="public",
                         targetDatabaseId="9007199254740995", targetProduct="DORIS", targetSchema="ods",
                         targetTable="ods_orders")
        self.bindings["9007199254740995"] = {
            "product": "DORIS", "schemas": ["ods"], "jdbcUrl": "jdbc:mysql://doris-fe:9031/ods",
            "username": "loader", "password": "fixture", "dorisFeNodes": ["doris-fe:8030", "[fd00::2]:8030"],
        }
        return self.bindings["9007199254740995"]

    def test_doris_target_loads_through_strict_two_phase_stream_load(self):
        self.doris_plan()
        runner.validate_plan(self.plan)
        job = runner.make_job(self.plan, self.bindings)
        self.assertEqual('SELECT "id", "label" FROM "public"."source_table"', job["source"][0]["query"])
        sink = job["sink"][0]
        label = sink.pop("sink.label-prefix")
        self.assertRegex(label, r"^dh_fs_[0-9a-f]{32}$")
        self.assertEqual({
            "plugin_name": "Doris", "fenodes": "doris-fe:8030,[fd00::2]:8030", "query-port": 9031,
            "username": "loader", "password": "fixture", "database": "ods", "table": "ods_orders",
            "sink.enable-2pc": True, "sink.max-retries": 0, "doris.batch.size": 250,
            "schema_save_mode": "ERROR_WHEN_SCHEMA_NOT_EXIST", "data_save_mode": "APPEND_DATA",
            "doris.config": {"format": "json", "read_json_by_line": "true",
                             "strict_mode": "true", "max_filter_ratio": "0"},
        }, sink)
        self.assertNotEqual(label, runner.make_job(self.plan, self.bindings)["sink"][0]["sink.label-prefix"])

        # 周期任务的写入键只用于平台核对，Doris 由 UNIQUE KEY 表模型按键覆盖，作业配置不变。
        self.plan["upsertKeys"] = ["id"]
        runner.validate_plan(self.plan)
        periodic = runner.make_job(self.plan, self.bindings)["sink"][0]
        periodic.pop("sink.label-prefix")
        self.assertEqual(sink, periodic)
        self.assertNotIn("query", periodic)

    def test_only_doris_batch_plans_can_allow_filtered_rows(self):
        with self.assertRaises(runner.InvalidPlan):
            runner.validate_plan({**self.plan, "dirtyDataStrategy": "IGNORE"})
        self.doris_plan()
        for value in ("STOP", "CONTINUE", "", None):
            with self.subTest(value=value), self.assertRaises(runner.InvalidPlan):
                runner.validate_plan({**self.plan, "dirtyDataStrategy": value})
        with self.assertRaises(runner.InvalidPlan):
            runner.validate_plan({**self.plan, "max_filter_ratio": 1})
        for keys in ([], ["id"]):
            plan = {**self.plan, "upsertKeys": keys, "dirtyDataStrategy": "IGNORE"}
            runner.validate_plan(plan)
            sink = runner.make_job(plan, self.bindings)["sink"][0]
            self.assertTrue(sink["sink.enable-2pc"])
            self.assertEqual("true", sink["doris.config"]["strict_mode"])
            self.assertEqual("1", sink["doris.config"]["max_filter_ratio"])

    def test_doris_binding_requires_fe_http_nodes_and_the_published_database(self):
        binding = self.doris_plan()
        for nodes in (None, [], ["doris-fe"], ["doris-fe:0"], ["doris-fe:70000"], ["http://doris-fe:8030"],
                      [8030], ["doris-fe:8030"] * 17):
            binding["dorisFeNodes"] = nodes
            with self.assertRaises(runner.InvalidPlan):
                runner.make_job(self.plan, self.bindings)
        binding["dorisFeNodes"] = ["doris-fe:8030"]
        runner.make_job(self.plan, self.bindings)
        for url in ("jdbc:mysql://doris-fe:9030/other", "jdbc:postgresql://doris-fe:9030/ods",
                    "jdbc:mysql://doris-fe:9030/ods?password=fixture"):
            with self.assertRaises(runner.InvalidPlan):
                runner.make_job(self.plan, {**self.bindings, self.plan["targetDatabaseId"]: {**binding, "jdbcUrl": url}})
        with self.assertRaises(runner.InvalidPlan):
            runner.make_job({**self.plan, "targetSchema": "dw"}, self.bindings)

    # 每种结构化产品在平台登记的 JDBC 地址形态；库名或模式名与 use_product 里的 schema 对应。
    ADDRESSES = {
        "MYSQL": ("jdbc:mysql://db.internal:3306/ods?useSSL=false", "ods"),
        "MARIADB": ("jdbc:mariadb://db.internal/ods", "ods"),
        "TIDB": ("jdbc:mysql://tidb.internal:4000/ods", "ods"),
        "OCEANBASE": ("jdbc:oceanbase://ob.internal:2881/ods?pool=false", "ods"),
        "GBASE8A": ("jdbc:gbase://gbase.internal:5258/ods", "ods"),
        "DORIS": ("jdbc:mysql://doris-fe:9030/ods", "ods"),
        "STARROCKS": ("jdbc:mysql://sr-fe:9030/ods", "ods"),
        "CLICKHOUSE": ("jdbc:clickhouse://ch.internal:8123/ods", "ods"),
        "TDENGINE": ("jdbc:TAOS-WS://td.internal:6041/ods", "ods"),
        "INFLUXDB3": ("jdbc:arrow-flight-sql://influx.internal:8181/?useEncryption=0&database=ods", "iox"),
        "HIVE": ("jdbc:hive2://hive.internal:10000/ods", "ods"),
        "POSTGRESQL": ("jdbc:postgresql://pg.internal:5432/warehouse", "public"),
        "GREENPLUM": ("jdbc:postgresql://gp.internal:5432/warehouse", "public"),
        "KINGBASE": ("jdbc:kingbase8://kb.internal:54321/warehouse", "public"),
        "HIGHGO": ("jdbc:highgo://hg.internal:5866/warehouse", "public"),
        "UXDB": ("jdbc:uxdb://ux.internal:5432/warehouse", "public"),
        "OPENGAUSS": ("jdbc:opengauss://og.internal:5432/warehouse", "public"),
        "OSCAR": ("jdbc:oscar://oscar.internal:2003/OSRDB", "SYSDBA"),
        "DB2": ("jdbc:db2://db2.internal:50000/SAMPLE", "DB2INST1"),
        "DM": ("jdbc:dm://dm.internal:5236/SYNC?schema=SYNC", "SYNC"),
        "ORACLE": ("jdbc:oracle:thin:@ora.internal:1521:ORCL", "SYNC"),
        "SQLSERVER": ("jdbc:sqlserver://mssql.internal:1433;DatabaseName=sales;encrypt=false", "dbo"),
        "SQLSERVER2000": ("jdbc:sqlserver://mssql2000.internal;databaseName=sales", "dbo"),
        "SYBASE": ("jdbc:sybase:Tds:ase.internal:5000/sales?charset=utf8", "dbo"),
        "SQLITE3": ("jdbc:sqlite:/data/sqlite/sales.db", "main"),
    }

    def use_product(self, side, product, url=None):
        address, schema = self.ADDRESSES[product]
        database_id = "9007199254740981" if side == "source" else "9007199254740982"
        self.plan.update({side + "DatabaseId": database_id, side + "Product": product, side + "Schema": schema})
        self.bindings[database_id] = {"product": product, "schemas": [schema], "jdbcUrl": url or address,
                                      "username": "fixture", "password": "fixture"}

    def test_every_readable_product_reads_with_its_own_driver_and_quoting(self):
        self.assertEqual(set(self.ADDRESSES), set(runner.PRODUCTS))
        self.assertEqual(set(), {name for name, spec in runner.PRODUCTS.items() if not spec["read"]})
        for product, (address, schema) in self.ADDRESSES.items():
            with self.subTest(product=product):
                self.use_product("source", product)
                runner.validate_plan(self.plan)
                source = runner.make_job(self.plan, self.bindings)["source"][0]
                opening, closing = runner.PRODUCTS[product]["quotes"]
                self.assertEqual(f"SELECT {opening}id{closing}, {opening}label{closing} FROM "
                                 f"{opening}{schema}{closing}.{opening}source_table{closing}", source["query"])
                self.assertEqual((address, runner.PRODUCTS[product]["driver"], "Jdbc"),
                                 (source["url"], source["driver"], source["plugin_name"]))
        oceanbase = runner.make_job(self.plan, {**self.bindings, **self.bound("OCEANBASE")})["source"][0]
        self.assertEqual("mysql", oceanbase["compatible_mode"])
        # OceanBase 驱动认定的服务端时区必须与引擎进程的时区一致，否则写入的时间被换算。
        self.assertEqual({"serverTimezone": runner.ENGINE_TIME_ZONE}, oceanbase["properties"])
        self.assertEqual("UTC", runner.ENGINE_TIME_ZONE)

    def test_tdengine_and_influxdb_read_through_their_verified_drivers(self):
        # TDengine 的官方驱动在执行前给不出结果集结构，来源用同目录源码编译出的适配驱动。
        self.use_product("source", "TDENGINE")
        runner.validate_plan(self.plan)
        source = runner.make_job(self.plan, self.bindings)["source"][0]
        self.assertEqual(("cn.iocoder.yudao.datahub.seatunnel.TdengineSourceDriver",
                          "SELECT `id`, `label` FROM `ods`.`source_table`"), (source["driver"], source["query"]))
        adapter = Path(__file__).with_name("TdengineSourceDriver.java").read_text(encoding="utf-8")
        self.assertIn("package cn.iocoder.yudao.datahub.seatunnel;", adapter)
        self.assertIn("public final class TdengineSourceDriver implements Driver", adapter)

        # InfluxDB 3 的库名在地址参数里，表都在 iox 模式下；令牌作为密码，不能写进地址。
        self.use_product("source", "INFLUXDB3")
        runner.validate_plan(self.plan)
        source = runner.make_job(self.plan, self.bindings)["source"][0]
        self.assertEqual(("org.apache.arrow.driver.jdbc.ArrowFlightJdbcDriver",
                          'SELECT "id", "label" FROM "iox"."source_table"'), (source["driver"], source["query"]))
        self.assertEqual("--add-opens=java.base/java.nio=ALL-UNNAMED", runner.PRODUCTS["INFLUXDB3"]["jvm"])
        self.assertEqual([""], sorted({spec["jvm"] for name, spec in runner.PRODUCTS.items() if name != "INFLUXDB3"}))

    def test_clickhouse_reads_with_the_default_driver_and_writes_with_the_legacy_one(self):
        # 实测 clickhouse-jdbc 0.11.3：新版实现写入时改写浮点极值和带时区的时间，旧版实现按字段列表原样写入。
        self.use_product("source", "CLICKHOUSE")
        self.assertEqual("jdbc:clickhouse://ch.internal:8123/ods",
                         runner.make_job(self.plan, self.bindings)["source"][0]["url"])
        self.use_product("source", "POSTGRESQL")
        self.use_product("target", "CLICKHOUSE")
        self.assertEqual("jdbc:clickhouse://ch.internal:8123/ods?clickhouse.jdbc.v1=true",
                         runner.make_job(self.plan, self.bindings)["sink"][0]["url"])
        self.use_product("target", "CLICKHOUSE", "jdbc:clickhouse://ch.internal:8123/ods?socket_timeout=60000")
        self.assertEqual("jdbc:clickhouse://ch.internal:8123/ods?socket_timeout=60000&clickhouse.jdbc.v1=true",
                         runner.make_job(self.plan, self.bindings)["sink"][0]["url"])
        self.assertEqual(["CLICKHOUSE"], [name for name, spec in runner.PRODUCTS.items() if spec["target_parameter"]])

    def test_time_zone_and_driver_version_parameters_are_rejected_for_clickhouse_and_tdengine(self):
        # 实测地址里指定东八区后，ClickHouse 读出的时间整体多 8 小时；驱动用哪一版实现也不由地址决定。
        rejected = {
            "CLICKHOUSE": ["use_time_zone=Asia/Shanghai", "use_server_time_zone=false", "USE_TIME_ZONE=UTC",
                           "clickhouse_setting_session_timezone=Asia/Shanghai", "clickhouse.jdbc.v1=true",
                           "clickhouse.jdbc.v2=false", "custom_http_params=session_timezone%3DAsia/Shanghai"],
            "TDENGINE": ["timezone=Asia/Shanghai", "batchfetch=true&timeZone=UTC"],
        }
        for product, parameters in rejected.items():
            for parameter in parameters:
                for side in ("source", "target") if product == "CLICKHOUSE" else ("source",):
                    with self.subTest(product=product, parameter=parameter, side=side):
                        self.use_product("source", "POSTGRESQL")
                        self.use_product(side, product, self.ADDRESSES[product][0] + "?" + parameter)
                        with self.assertRaises(runner.InvalidPlan):
                            runner.make_job(self.plan, self.bindings)
        self.use_product("target", "POSTGRESQL")
        self.use_product("source", "TDENGINE", "jdbc:TAOS-WS://td.internal:6041/ods?batchfetch=true")
        runner.make_job(self.plan, self.bindings)

    def bound(self, product):
        self.use_product("source", product)
        return {self.plan["sourceDatabaseId"]: self.bindings[self.plan["sourceDatabaseId"]]}

    def test_append_targets_use_plain_insert_and_read_only_products_are_rejected(self):
        # Hive、TDengine、InfluxDB 3 没有适合逐行写入的方式，Sybase 的驱动写不了空值，都只作为来源。
        read_only = {"HIVE", "TDENGINE", "INFLUXDB3", "SYBASE"}
        # Doris 作为目标走 Stream Load，不用 INSERT 语句。
        self.assertEqual(read_only | {"DORIS"}, {name for name, spec in runner.PRODUCTS.items() if not spec["write"]})
        for product in runner.PRODUCTS:
            with self.subTest(product=product):
                self.use_product("target", product)
                if product in read_only:
                    with self.assertRaises(runner.InvalidPlan):
                        runner.validate_plan(self.plan)
                    continue
                runner.validate_plan(self.plan)
                if product == "DORIS":
                    continue
                opening, closing = runner.PRODUCTS[product]["quotes"]
                schema = self.ADDRESSES[product][1]
                sink = runner.make_job(self.plan, self.bindings)["sink"][0]
                self.assertEqual(f"INSERT INTO {opening}{schema}{closing}.{opening}TargetTable{closing} "
                                 f"({opening}id{closing}, {opening}label{closing}) VALUES (?, ?)", sink["query"])
                self.assertNotIn("generate_sink_sql", sink)
        for unknown in ("MONGODB", "ELASTICSEARCH", "INFLUXDB", "mysql"):
            for side in ("source", "target"):
                with self.assertRaises(runner.InvalidPlan):
                    runner.validate_plan({**self.plan, "targetProduct": "POSTGRESQL", side + "Product": unknown})

    def test_periodic_writes_follow_each_products_upsert_family(self):
        self.plan["upsertKeys"] = ["id"]
        families = {product: spec["upsert"] for product, spec in runner.PRODUCTS.items() if spec["write"]}
        self.assertEqual({"MYSQL", "MARIADB", "TIDB", "OCEANBASE"},
                         {name for name, family in families.items() if family == "duplicate"})
        self.assertEqual({"POSTGRESQL", "KINGBASE", "HIGHGO", "UXDB", "SQLITE3"},
                         {name for name, family in families.items() if family == "conflict"})
        self.assertEqual({"ORACLE", "DM", "SQLSERVER", "DB2", "OPENGAUSS"},
                         {name for name, family in families.items() if family == "dialect"})
        for product, family in families.items():
            with self.subTest(product=product):
                self.use_product("target", product)
                if family is None:
                    # 只能追加的目标不接受周期任务的写入键。
                    with self.assertRaises(runner.InvalidPlan):
                        runner.validate_plan(self.plan)
                    continue
                runner.validate_plan(self.plan)
                sink = runner.make_job(self.plan, self.bindings)["sink"][0]
                if family == "duplicate":
                    self.assertTrue(sink["query"].endswith("ON DUPLICATE KEY UPDATE `label` = VALUES(`label`)"))
                elif family == "conflict":
                    self.assertTrue(sink["query"].endswith(
                        'ON CONFLICT ("id") DO UPDATE SET "label" = EXCLUDED."label"'))
                else:
                    self.assertNotIn("query", sink)
                    self.assertEqual((True, True, ["id"], "ERROR_WHEN_SCHEMA_NOT_EXIST", "APPEND_DATA", 0),
                                     (sink["generate_sink_sql"], sink["enable_upsert"], sink["primary_keys"],
                                      sink["schema_save_mode"], sink["data_save_mode"], sink["max_retries"]))
                    self.assertEqual(self.ADDRESSES[product][1] + ".TargetTable", sink["table"])
        self.use_product("target", "ORACLE")
        self.assertEqual("ORCL", runner.make_job(self.plan, self.bindings)["sink"][0]["database"])
        self.use_product("target", "SQLSERVER")
        self.assertEqual("sales", runner.make_job(self.plan, self.bindings)["sink"][0]["database"])

    def test_source_columns_are_aliased_to_target_names_when_only_case_differs(self):
        self.use_product("source", "ORACLE")
        self.plan.update(sourceColumns=["ID", "LABEL"], upsertKeys=["id"])
        runner.validate_plan(self.plan)
        job = runner.make_job(self.plan, self.bindings)
        self.assertEqual('SELECT "ID" AS "id", "LABEL" AS "label" FROM "SYNC"."source_table"',
                         job["source"][0]["query"])
        self.assertIn('("id", "label") VALUES (?, ?) ON CONFLICT ("id")', job["sink"][0]["query"])
        for columns in (["ID"], ["ID", "ID"], ["ID", "bad name"], None):
            with self.assertRaises(runner.InvalidPlan):
                runner.validate_plan({**self.plan, "sourceColumns": columns})

    def test_jdbc_address_must_match_the_products_registered_form(self):
        accepted = {
            "ORACLE": ["jdbc:oracle:thin:@//ora.internal:1521/orclpdb.internal", "jdbc:oracle:thin:@ora.internal:ORCL"],
            "SQLSERVER": ["jdbc:sqlserver://mssql.internal;database=sales;"],
            "DM": ["jdbc:dm://dm.internal:5236", "jdbc:dm://dm.internal"],
            "SQLITE3": ["jdbc:sqlite:/data/a-b/sales_1.db"],
            "TDENGINE": ["jdbc:taos-ws://td.internal/ods", "jdbc:TAOS-WS://td.internal:6041/ods?batchfetch=true"],
            "INFLUXDB3": ["jdbc:arrow-flight-sql://influx.internal:8181?database=ods&useEncryption=false",
                          "jdbc:arrow-flight-sql://influx.internal/?useEncryption=1&database=ods"],
        }
        rejected = {
            "ORACLE": ["jdbc:oracle:thin:scott/tiger@ora.internal:1521:ORCL", "jdbc:oracle:oci:@ORCL",
                       "jdbc:oracle:thin:@(DESCRIPTION=(ADDRESS=(HOST=ora)))"],
            "SQLSERVER": ["jdbc:sqlserver://mssql.internal:1433", "jdbc:sqlserver://mssql.internal;user=sa;databaseName=x",
                          "jdbc:sqlserver://mssql.internal;databaseName=a;DatabaseName=b",
                          "jdbc:sqlserver://mssql.internal;databaseName=sales;password=x"],
            "SYBASE": ["jdbc:sybase:Tds:ase.internal/sales", "jdbc:sybase:Tds:ase.internal:5000/sales?PASSWORD=x"],
            "SQLITE3": ["jdbc:sqlite:sales.db", "jdbc:sqlite:/data/../etc/passwd", "jdbc:sqlite::memory:"],
            "CLICKHOUSE": ["jdbc:clickhouse://ch.internal:8123/other", "jdbc:ch://ch.internal:8123/ods",
                           "jdbc:clickhouse://reader@ch.internal:8123/ods"],
            "TDENGINE": ["jdbc:TAOS-WS://td.internal:6041/other", "jdbc:TAOS://td.internal:6030/ods",
                         "jdbc:TAOS-RS://td.internal:6041/ods", "jdbc:TAOS-WS://td.internal:6041/",
                         "jdbc:TAOS-WS://td.internal:6041/ods?user=root", "jdbc:TAOS-WS://td.internal:6041/ods?token=x"],
            "INFLUXDB3": ["jdbc:arrow-flight-sql://influx.internal:8181/?useEncryption=0",
                          "jdbc:arrow-flight-sql://influx.internal:8181/?database=",
                          "jdbc:arrow-flight-sql://influx.internal:8181/?database=a&database=b",
                          "jdbc:arrow-flight-sql://influx.internal:8181/ods?database=ods",
                          "jdbc:arrow-flight-sql://influx.internal:8181/?database=ods&token=x",
                          "jdbc:arrow-flight-sql://influx.internal:8181/?database=ods&password=x",
                          "jdbc:arrow-flight-sql://reader@influx.internal:8181/?database=ods",
                          "jdbc:flight-sql://influx.internal:8181/?database=ods"],
            "DM": ["jdbc:dm://dm.internal:5236?user=SYSDBA", "jdbc:dameng://dm.internal:5236"],
            "POSTGRESQL": ["jdbc:postgresql://pg.internal:5432/", "jdbc:postgresql://pg.internal:port/warehouse"],
        }
        for product, urls in accepted.items():
            for url in urls:
                with self.subTest(product=product, url=url):
                    self.use_product("source", product, url)
                    runner.make_job(self.plan, self.bindings)
        for product, urls in rejected.items():
            side = "source" if runner.PRODUCTS[product]["read"] else "target"
            for url in urls:
                with self.subTest(product=product, url=url):
                    self.use_product("source", "POSTGRESQL")
                    self.use_product(side, product, url)
                    with self.assertRaises(runner.InvalidPlan):
                        runner.make_job(self.plan, self.bindings)

    def test_mysql_protocol_addresses_cannot_shift_time_or_disable_strict_mode(self):
        # 实测 serverTimezone=GMT%2B8 会让写入 MySQL 的 DATETIME 偏移 8 小时，
        # jdbcCompliantTruncation=false 会去掉驱动给会话加的严格模式。
        for product in ("MYSQL", "MARIADB", "TIDB", "OCEANBASE", "GBASE8A", "DORIS", "STARROCKS"):
            for parameter in ("serverTimezone=GMT%2B8", "connectionTimeZone=SERVER", "jdbcCompliantTruncation=false",
                              "sessionVariables=sql_mode=''", "useSSL=false&ServerTimezone=UTC", "timezone=auto"):
                with self.subTest(product=product, parameter=parameter):
                    self.use_product("source", product, self.ADDRESSES[product][0].split("?")[0] + "?" + parameter)
                    with self.assertRaises(runner.InvalidPlan):
                        runner.make_job(self.plan, self.bindings)
        self.use_product("source", "MYSQL", "jdbc:mysql://db.internal:3306/ods?useSSL=false&characterEncoding=utf8")
        runner.make_job(self.plan, self.bindings)
        # 其他协议的驱动不使用这些参数名，不受限制。
        self.use_product("source", "POSTGRESQL", "jdbc:postgresql://pg.internal:5432/warehouse?timezone=UTC")
        runner.make_job(self.plan, self.bindings)

    def test_same_physical_table_is_detected_for_the_new_address_forms(self):
        self.plan.update(sourceTable="orders", targetTable="orders")
        for product in ("ORACLE", "SQLSERVER", "SQLITE3", "DM"):
            with self.subTest(product=product):
                self.use_product("source", product)
                self.use_product("target", product)
                with self.assertRaises(runner.InvalidPlan):
                    runner.make_job(self.plan, self.bindings)

    def test_rejects_upsert_keys_outside_the_synced_columns(self):
        for keys in (["unknown"], ["id", "id"], "id", None, ["id; DROP TABLE x"], ["id", "label", "extra"]):
            with self.assertRaises(runner.InvalidPlan):
                runner.validate_plan({**self.plan, "upsertKeys": keys})

    def test_rejects_inline_sql_unbound_schema_and_inline_jdbc_password(self):
        for rejected in ({**self.plan, "query": "SELECT 1"}, {**self.plan, "sourceTable": "orders; SELECT 1"},
                         {**self.plan, "upsertKeys": ["unknown"]}, {**self.plan, "batchSize": True}):
            with self.assertRaises(runner.InvalidPlan):
                runner.validate_plan(rejected)
        with self.assertRaises(runner.InvalidPlan):
            runner.make_job({**self.plan, "targetSchema": "other"}, self.bindings)
        self.bindings[self.plan["sourceDatabaseId"]]["jdbcUrl"] += "?pa%73sword=fixture"
        with self.assertRaises(runner.InvalidPlan):
            runner.make_job(self.plan, self.bindings)

    def test_rejects_duplicate_job_fields(self):
        with tempfile.TemporaryDirectory() as directory:
            config = Path(directory) / "test.json"
            config.write_text('{"columns":[],"columns":["id"]}', encoding="utf-8")
            with self.assertRaises(runner.InvalidPlan):
                runner.read_json(config, 1024)

    def test_rejects_self_copy_across_different_jdbc_connection_properties(self):
        self.plan.update(sourceProduct="POSTGRESQL", sourceSchema="public", sourceTable="TargetTable")
        self.bindings[self.plan["sourceDatabaseId"]] = {
            **self.bindings[self.plan["targetDatabaseId"]],
            "jdbcUrl": "jdbc:postgresql://SOURCE-PG.:5432/%70ostgres?sslmode=disable",
        }
        with self.assertRaises(runner.InvalidPlan):
            runner.make_job(self.plan, self.bindings)

    def test_accepts_only_dolphinscheduler_run_correlation_variable(self):
        args = ["--config", "/tmp/seatunnel_55.json"]
        self.assertEqual(Path(args[1]), runner.config_path(args))
        accepted = ["-i", "full_sync_request_id=RUN:c03875f2-decf-46fa-ae53-9168df635f8c"]
        self.assertEqual(Path(args[1]), runner.config_path(args + accepted))
        for extra in (["-i", "job.mode=STREAMING"], ["-i", "full_sync_request_id=RUN:invalid"],
                      ["--master", "cluster"], accepted + ["-i", "other=value"]):
            with self.assertRaises(runner.InvalidPlan):
                runner.config_path(args + extra)


    def test_engine_gets_the_extra_jvm_option_only_for_sources_that_need_it(self):
        # 假引擎把收到的启动参数写到文件里：InfluxDB 3 的驱动要求开放 java.nio，其他来源不带这项。
        with tempfile.TemporaryDirectory() as directory:
            seen = Path(directory) / "arguments"
            script = f'printf "%s\\n" "$@" > {seen}\nexit 0\n'
            self.assertEqual(0, self.run_batch(script)[0])
            plain = seen.read_text(encoding="utf-8")
            self.assertIn("-DJvmOption=", plain)
            self.assertNotIn("--add-opens", plain)
            self.assertTrue(plain.rstrip().endswith("-XX:-HeapDumpOnOutOfMemoryError"))
            self.use_product("source", "INFLUXDB3")
            self.assertEqual(0, self.run_batch(script)[0])
            self.assertTrue(seen.read_text(encoding="utf-8").rstrip().endswith(
                "-XX:-HeapDumpOnOutOfMemoryError --add-opens=java.base/java.nio=ALL-UNNAMED"))

    def run_batch(self, engine_script):
        """用一个假的引擎脚本跑一次批任务，返回（退出状态，写进 DS 任务日志的全部文字）。"""
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / "bin").mkdir()
            engine = root / "bin/seatunnel.sh"
            engine.write_text("#!/bin/sh\n" + engine_script, encoding="utf-8")
            engine.chmod(0o700)
            plan, bindings = root / "plan.json", root / "bind.json"
            plan.write_text(json.dumps(self.plan), encoding="utf-8")
            bindings.write_text(json.dumps(self.bindings), encoding="utf-8")
            handlers = {number: signal.getsignal(number) for number in (signal.SIGTERM, signal.SIGINT)}
            self.addCleanup(lambda: [signal.signal(number, handler) for number, handler in handlers.items()])
            output = io.StringIO()
            with mock.patch.object(runner, "BINDINGS_FILE", bindings), \
                    mock.patch.object(runner, "SEATUNNEL_HOME", root), \
                    mock.patch.object(runner, "SECRET_DIR", directory), \
                    contextlib.redirect_stdout(output), contextlib.redirect_stderr(output):
                status = runner.main(["--config", str(plan)])
            return status, output.getvalue()

    def test_failed_batch_reports_the_masked_root_cause_and_nothing_else_the_engine_printed(self):
        status, text = self.run_batch("""cat <<'ENGINE'
INFO  org.apache.seatunnel.core.starter.utils.ConfigBuilder - Parsed config file: {"password" : "test\\\\"password", "url" : "jdbc:mariadb://source-maria:3306/sync_source", "user" : "fixture"}
ERROR org.apache.seatunnel.core.starter.SeaTunnel - Exception StackTrace:org.apache.seatunnel.core.starter.exception.CommandExecuteException: SeaTunnel job executed failed
\tat org.apache.seatunnel.core.starter.seatunnel.command.ClientExecuteCommand.execute(ClientExecuteCommand.java:213)
Caused by: org.apache.seatunnel.engine.common.exception.SeaTunnelEngineException: java.lang.RuntimeException: read failed
\tat org.apache.seatunnel.engine.server.task.flow.SourceFlowLifeCycle.collect(SourceFlowLifeCycle.java:150)
Caused by: java.sql.SQLException: Access denied for user 'fixture'@'10.0.0.5' (using password: YES)
\tat org.mariadb.jdbc.Connection.connect(Connection.java:10)
Caused by: java.lang.InterruptedException: sleep interrupted
ENGINE
exit 1
""")
        self.assertEqual(1, status)
        self.assertIn("进程退出状态=1", text)
        # 根因是最深的那一层；引擎收尾时被打断产生的异常不算原因。
        self.assertIn("java.sql.SQLException: Access denied for user '***'@'10.0.0.5'", text)
        self.assertNotIn("InterruptedException", text)
        self.assertNotIn("fixture", text)
        self.assertNotIn(self.bindings["9007199254740993"]["password"], text)
        self.assertNotIn("Parsed config", text)
        self.assertNotIn("ClientExecuteCommand", text)

    def test_successful_batch_reports_how_many_rows_were_read_and_written(self):
        # 统计信息之前先有远超管道容量的日志，其中一行特别长：都必须被读走，引擎才能跑到结束。
        status, text = self.run_batch("""i=0
while [ $i -lt 3000 ]; do
  echo "INFO  org.apache.seatunnel.engine.server.checkpoint.CheckpointCoordinator - pending checkpoint $i completed"
  i=$((i+1))
done
head -c 300000 /dev/zero | tr '\\0' 'x'
echo
cat <<'ENGINE'
INFO  org.apache.seatunnel.core.starter.seatunnel.command.ClientExecuteCommand -
***********************************************
           Job Statistic Information
***********************************************
Start Time                : 2026-12-08 10:00:00
End Time                  : 2026-12-08 10:00:09
Total Time(s)             :                   9
Total Read Count          :                 120
Total Write Count         :                 118
Total Failed Count        :                   2
***********************************************
ENGINE
exit 0
""")
        self.assertEqual(0, status)
        self.assertIn("批同步成功", text)
        self.assertIn("读取 120 行，写入 118 行", text)
        self.assertIn("未写入 2 行", text)

    def test_engine_output_without_a_recognisable_cause_adds_nothing_to_the_task_log(self):
        status, text = self.run_batch("echo 'WARN something odd password=hunter2'\nexit 3\n")
        self.assertEqual(1, status)
        self.assertIn("进程退出状态=3", text)
        self.assertNotIn("hunter2", text)
        self.assertNotIn("原因", text)

        # 没有统计信息的成功仍然只报告成功。
        status, text = self.run_batch("exit 0\n")
        self.assertEqual(0, status)
        self.assertIn("批同步成功", text)
        self.assertNotIn("读取", text)

    def test_account_names_are_masked_only_as_whole_words_so_the_error_stays_readable(self):
        # 账号常与产品同名：只抹独立出现的账号，类名里的 postgresql 不受影响；密码出现在哪里都抹掉。
        output = runner.EngineOutput(["postgres"], ["s3cret"])
        output.feed(b'Caused by: org.postgresql.util.PSQLException: FATAL: no pg_hba.conf entry '
                    b'for user "postgres" (tried xs3crety)\n')
        output.end()
        self.assertEqual('org.postgresql.util.PSQLException: FATAL: no pg_hba.conf entry for user "***" (tried x***y)',
                         output.reason())

    def test_stopping_a_batch_ends_the_engine_even_while_it_keeps_printing(self):
        # 引擎一启动就让 DS 发来停止信号，自己忽略不了终止信号但一直在输出。
        started = time.monotonic()
        status, text = self.run_batch("kill -TERM $PPID\nwhile :; do echo 'INFO still copying rows'; done\n")
        self.assertEqual(143, status)
        self.assertIn("已停止", text)
        self.assertNotIn("still copying", text)
        self.assertLess(time.monotonic() - started, 8)

    def limited(self, limit=1, task="7"):
        """让本用例的批任务带上并发上限，名额目录放在用例自己的临时目录里，返回这份并发设置。"""
        slots = tempfile.TemporaryDirectory()
        self.addCleanup(slots.cleanup)
        for name, value in (("SLOT_DIR", slots.name), ("SLOT_POLL_SECONDS", 0.05)):
            patch = mock.patch.object(runner, name, value)
            patch.start()
            self.addCleanup(patch.stop)
        self.plan["concurrency"] = {"taskId": task, "limit": limit}
        return self.plan["concurrency"]

    def test_plan_may_carry_a_concurrency_limit_and_malformed_ones_are_refused(self):
        runner.validate_plan({**self.plan, "concurrency": {"taskId": "7", "limit": 1}})
        runner.validate_plan({**self.plan, "concurrency": {"taskId": "9007199254740993", "limit": 100}})
        for broken in (None, 3, {}, {"taskId": "7"}, {"limit": 3}, {"taskId": 7, "limit": 3},
                       {"taskId": "07", "limit": 3}, {"taskId": "../7", "limit": 3}, {"taskId": "7", "limit": 0},
                       {"taskId": "7", "limit": 101}, {"taskId": "7", "limit": "3"}, {"taskId": "7", "limit": True},
                       {"taskId": "7", "limit": 3, "extra": 1}):
            with self.subTest(concurrency=broken), self.assertRaisesRegex(runner.InvalidPlan, "并发设置无效"):
                runner.validate_plan({**self.plan, "concurrency": broken})

    def test_batch_waits_for_a_free_slot_of_its_task_before_starting_the_engine(self):
        concurrency = self.limited()
        held = runner.take_slot(concurrency, lambda: False)
        release = threading.Timer(0.6, lambda: os.close(held))
        release.start()
        self.addCleanup(release.cancel)
        started = time.monotonic()

        status, text = self.run_batch("exit 0\n")

        self.assertEqual(0, status)
        # 名额被别的表占着的这段时间里引擎不会启动。
        self.assertGreaterEqual(time.monotonic() - started, 0.6)
        self.assertIn("等待并发名额", text)
        self.assertIn("最多同时同步 1 张表", text)
        self.assertLess(text.index("等待并发名额"), text.index("开始执行"))

    def test_batch_with_a_free_slot_starts_at_once_and_says_nothing_about_waiting(self):
        self.limited(limit=2)
        held = runner.take_slot(self.plan["concurrency"], lambda: False)
        self.addCleanup(os.close, held)

        status, text = self.run_batch("exit 0\n")

        self.assertEqual(0, status)
        self.assertNotIn("并发名额", text)

    def test_stopping_a_batch_that_waits_for_a_slot_never_starts_the_engine(self):
        concurrency = self.limited()
        held = runner.take_slot(concurrency, lambda: False)
        self.addCleanup(os.close, held)
        marker = Path(runner.SLOT_DIR) / "engine-started"
        # 实现缺失时用例进程不应被自己发出的停止信号杀掉。
        previous = signal.signal(signal.SIGTERM, lambda *_: None)
        self.addCleanup(signal.signal, signal.SIGTERM, previous)
        stop = threading.Timer(0.3, lambda: os.kill(os.getpid(), signal.SIGTERM))
        stop.start()
        self.addCleanup(stop.cancel)
        started = time.monotonic()

        status, text = self.run_batch(f"touch {marker}\n")

        self.assertEqual(143, status)
        self.assertIn("已停止", text)
        self.assertFalse(marker.exists())
        self.assertLess(time.monotonic() - started, 5)

    def test_finished_and_failed_batches_give_their_slot_back(self):
        concurrency = self.limited()
        for script, expected in (("exit 0\n", 0), ("exit 1\n", 1)):
            with self.subTest(script=script):
                status, _ = self.run_batch(script)
                self.assertEqual(expected, status)
                # 只试一轮：名额没有归还就拿不到。
                slot = runner.take_slot(concurrency, iter([False, True]).__next__)
                self.assertIsNotNone(slot)
                os.close(slot)

    def test_slots_are_counted_separately_for_each_task(self):
        concurrency = self.limited(task="7")
        held = runner.take_slot(concurrency, lambda: False)
        self.addCleanup(os.close, held)
        self.plan["concurrency"] = {"taskId": "8", "limit": 1}

        status, text = self.run_batch("exit 0\n")

        self.assertEqual(0, status)
        self.assertNotIn("并发名额", text)

    def test_slot_directory_that_others_could_tamper_with_is_refused(self):
        self.limited()
        directory = Path(runner.SLOT_DIR) / f"datahub-full-sync-{os.getuid()}-7"
        elsewhere = Path(runner.SLOT_DIR) / "elsewhere"
        elsewhere.mkdir()
        for prepare in (lambda: directory.symlink_to(elsewhere, target_is_directory=True),
                        lambda: (directory.mkdir(), directory.chmod(0o777))):
            with self.subTest():
                prepare()
                try:
                    status, text = self.run_batch("exit 0\n")
                finally:
                    directory.unlink() if directory.is_symlink() else directory.rmdir()
                self.assertEqual(2, status)
                self.assertIn("并发名额目录", text)
                self.assertEqual([], list(elsewhere.iterdir()))


class LocalServer(http.server.ThreadingHTTPServer):
    def server_bind(self):
        # 标准实现会反查本机域名，在没有解析记录的机器上每次要等几百毫秒。
        socketserver.TCPServer.server_bind(self)
        self.server_name, self.server_port = self.server_address[:2]


class FakeZeta:
    """只实现启动器用到的提交、查询、停止三个接口。

    jobs 的值是状态序列，每查询一次前进一格，最后一个状态保持不变；checkpoints 是留有可恢复断点的作业。
    """

    def __init__(self, credentials=None):
        self.jobs = {}
        self.errors = {}
        self.checkpoints = set()
        self.submits = []
        self.stops = []
        self.savepoint_stops = True
        self.down = False
        self.rejection = None
        fake = self

        class Handler(http.server.BaseHTTPRequestHandler):
            def log_message(self, *_):
                pass

            def reply(self, status, body):
                data = json.dumps(body).encode("utf-8")
                self.send_response(status)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(data)))
                self.end_headers()
                self.wfile.write(data)

            def refused(self):
                if fake.down:
                    self.reply(503, {"status": "fail", "message": "starting"})
                    return True
                if credentials is not None and self.headers.get("Authorization") != credentials:
                    self.reply(401, {"status": "fail", "message": "unauthorized"})
                    return True
                return False

            def do_GET(self):
                if self.refused():
                    return
                job = int(self.path.rsplit("/", 1)[1])
                states = fake.jobs.get(job)
                if not states:
                    self.reply(200, {"jobId": ""})
                    return
                state = states[0] if len(states) == 1 else states.pop(0)
                self.reply(200, {"jobId": str(job), "jobName": "any", "jobStatus": state,
                                 "errorMsg": fake.errors.get(job)})

            def do_POST(self):
                if self.refused():
                    return
                address = urlsplit(self.path)
                body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
                if address.path == "/stop-job":
                    job, savepoint = body["jobId"], body["isStopWithSavePoint"]
                    fake.stops.append((job, savepoint))
                    if job in fake.jobs and (not savepoint or fake.savepoint_stops):
                        fake.jobs[job] = ["SAVEPOINT_DONE" if savepoint else "CANCELED"]
                    self.reply(200, {"jobId": job})
                    return
                query = {key: values[0] for key, values in parse_qs(address.query).items()}
                fake.submits.append((query, body))
                if fake.rejection is not None:
                    self.reply(400, {"status": "fail", "message": fake.rejection})
                    return
                source = query.get("restoreSourceJobId")
                if source is not None and int(source) not in fake.checkpoints:
                    self.reply(400, {"status": "fail", "message":
                                     f"No checkpoint found for jobId={query['jobId']}, restoreMode=CHECKPOINT"})
                    return
                fake.jobs[int(query["jobId"])] = ["RUNNING"]
                self.reply(200, {"jobId": int(query["jobId"]), "jobName": query["jobName"]})

        self.server = LocalServer(("127.0.0.1", 0), Handler)
        threading.Thread(target=self.server.serve_forever, args=(0.01,), daemon=True).start()
        self.url = f"http://127.0.0.1:{self.server.server_address[1]}"

    def close(self):
        self.server.shutdown()
        self.server.server_close()


class Flag:
    """代替信号处理：第 stop_at 次等待时模拟 DS 发来的停止信号，等待本身不耗时。"""

    def __init__(self, stop_at=None):
        self.waits = 0
        self.stop_at = stop_at

    def wait(self, _seconds):
        self.waits += 1
        return self.stop_at is not None and self.waits >= self.stop_at


class SeaTunnelStreamRunnerTest(unittest.TestCase):
    TASK = 42
    REQUEST = "full_sync_request_id=STREAM_ON:c03875f2-decf-46fa-ae53-9168df635f8c"

    def setUp(self):
        self.plan = {
            "mode": "CDC", "taskId": "42",
            "sourceDatabaseId": "9007199254740993", "targetDatabaseId": "9007199254740994",
            "sourceProduct": "MYSQL", "targetProduct": "POSTGRESQL",
            "sourceSchema": "shop", "targetSchema": "ods",
            "tables": [{"source": "orders", "target": "orders"}, {"source": "users", "target": "ods_users"}],
            "batchSize": 500, "startupMode": "INITIAL", "syncDelete": True,
            "retryTimes": 3, "retryIntervalSeconds": 120,
        }
        self.bindings = {
            "9007199254740993": {"product": "MYSQL", "schemas": ["shop"],
                                 "jdbcUrl": "jdbc:mysql://source-mysql:3306/shop",
                                 "username": "cdc_reader", "password": "fixture-source"},
            "9007199254740994": {"product": "POSTGRESQL", "schemas": ["ods"],
                                 "jdbcUrl": "jdbc:postgresql://target-pg:5432/warehouse",
                                 "username": "loader", "password": "fixture-target"},
        }
        self.zeta = FakeZeta()
        self.addCleanup(self.zeta.close)
        self.client = runner.Zeta({"restUrl": self.zeta.url})
        self.output = io.StringIO()

    def job(self, run):
        return self.TASK * runner.JOB_ID_SPAN + run

    def start(self, run, base, flag=None):
        with contextlib.redirect_stdout(self.output):
            return runner.start_stream(self.client, {"env": {}}, "dh_full_sync_42", self.TASK, run, base,
                                       flag or Flag())

    def guard(self, job, flag=None):
        with contextlib.redirect_stdout(self.output), contextlib.redirect_stderr(self.output):
            return runner.guard_stream(self.client, job, flag or Flag())

    def test_cdc_rejects_batch_row_filtering(self):
        with self.assertRaises(runner.InvalidPlan):
            runner.validate_stream_plan({**self.plan, "dirtyDataStrategy": "IGNORE"})

    def test_mysql_changes_are_routed_by_table_and_written_by_primary_key(self):
        runner.validate_stream_plan(self.plan)
        job = runner.make_stream_job(self.plan, self.bindings)
        self.assertEqual({"job.mode": "STREAMING", "job.name": "dh_full_sync_42", "parallelism": 1,
                          "checkpoint.interval": 10000, "checkpoint.retain-after-job-cancelled": True,
                          "job.retry.times": 3, "job.retry.interval.seconds": 120}, job["env"])
        self.assertEqual([{
            "plugin_name": "MySQL-CDC", "plugin_output": "changes", "url": "jdbc:mysql://source-mysql:3306/shop",
            "username": "cdc_reader", "password": "fixture-source", "database-names": ["shop"],
            "table-names": ["shop.orders", "shop.users"], "startup.mode": "initial",
            "schema-changes.enabled": False, "server-id": "1500000042",
        }], job["source"])
        # 只有名称不同的表需要改名，未列出的表保持原名。
        self.assertEqual([{
            "plugin_name": "TableRename", "plugin_input": "changes", "plugin_output": "renamed",
            "table_transform": [{"table_path": "shop.users", "replacements_with_regex": [
                {"replace_from": "^users$", "replace_to": "ods_users"}]}],
        }], job["transform"])
        self.assertEqual([{
            "plugin_name": "Jdbc", "url": "jdbc:postgresql://target-pg:5432/warehouse",
            "driver": "org.postgresql.Driver", "username": "loader", "password": "fixture-target",
            "plugin_input": "renamed", "generate_sink_sql": True, "database": "warehouse",
            "table": "ods.${table_name}", "primary_keys": ["${primary_key}"], "enable_upsert": True,
            "batch_size": 500, "max_retries": 0, "schema_save_mode": "ERROR_WHEN_SCHEMA_NOT_EXIST",
            "data_save_mode": "APPEND_DATA",
        }], job["sink"])
        self.assertNotIn("password", json.dumps(self.plan))

    def test_postgres_source_owns_one_slot_and_can_keep_deleted_rows(self):
        self.plan.update(sourceProduct="POSTGRESQL", targetProduct="MYSQL", sourceSchema="ods", targetSchema="shop",
                         tables=[{"source": "orders", "target": "orders"}], startupMode="LATEST", syncDelete=False)
        self.plan["sourceDatabaseId"], self.plan["targetDatabaseId"] = (
            self.plan["targetDatabaseId"], self.plan["sourceDatabaseId"])
        self.bindings["9007199254740994"]["serverTimeZone"] = "Asia/Shanghai"
        runner.validate_stream_plan(self.plan)
        job = runner.make_stream_job(self.plan, self.bindings)
        reader = job["source"][0]
        self.assertEqual("Postgres-CDC", reader["plugin_name"])
        self.assertEqual(["warehouse"], reader["database-names"])
        self.assertEqual(["warehouse.ods.orders"], reader["table-names"])
        self.assertEqual("latest", reader["startup.mode"])
        self.assertEqual("dh_full_sync_42", reader["slot.name"])
        self.assertEqual("pgoutput", reader["decoding.plugin.name"])
        self.assertEqual({"publication.name": "dh_full_sync_42", "publication.autocreate.mode": "filtered"},
                         reader["debezium"])
        self.assertEqual("Asia/Shanghai", reader["server-time-zone"])
        self.assertNotIn("server-id", reader)
        self.assertEqual([{"plugin_name": "FilterRowKind", "plugin_input": "changes", "plugin_output": "kept",
                           "exclude_kinds": ["DELETE"]}], job["transform"])
        sink = job["sink"][0]
        self.assertEqual(("kept", "shop", "${table_name}"), (sink["plugin_input"], sink["database"], sink["table"]))

        self.bindings["9007199254740994"]["serverTimeZone"] = "Asia/Shanghai; DROP"
        with self.assertRaises(runner.InvalidPlan):
            runner.make_stream_job(self.plan, self.bindings)

    def test_rejects_stream_plans_outside_the_verified_shape(self):
        for change in ({"extra": 1}, {"taskId": 42}, {"taskId": "0"}, {"taskId": str(runner.MAX_TASK_ID + 1)},
                       {"sourceProduct": "MARIADB"}, {"targetProduct": "DORIS"}, {"tables": []},
                       {"tables": [{"source": "orders", "target": "orders", "where": "1=1"}]},
                       {"tables": [{"source": "orders", "target": "a"}, {"source": "orders", "target": "b"}]},
                       {"tables": [{"source": "a", "target": "orders"}, {"source": "b", "target": "orders"}]},
                       {"tables": [{"source": "orders; DROP TABLE x", "target": "orders"}]},
                       {"batchSize": 0}, {"batchSize": True}, {"startupMode": "SPECIFIC"}, {"syncDelete": "false"},
                       {"retryTimes": -1}, {"retryIntervalSeconds": 1.5}, {"sourceSchema": "shop.other"}):
            with self.assertRaises(runner.InvalidPlan, msg=str(change)):
                runner.validate_stream_plan({**self.plan, **change})
        without_mode = dict(self.plan)
        del without_mode["mode"]
        with self.assertRaises(runner.InvalidPlan):
            runner.validate_stream_plan(without_mode)
        # 来源和目标落在同一个物理表时拒绝，避免自己读到自己写入的变更。
        same = {**self.plan, "targetProduct": "MYSQL", "targetSchema": "shop",
                "targetDatabaseId": self.plan["sourceDatabaseId"]}
        runner.validate_stream_plan(same)
        with self.assertRaises(runner.InvalidPlan):
            runner.make_stream_job(same, self.bindings)

    def test_start_parameters_are_accepted_in_any_order_and_nothing_else(self):
        run, base = "full_sync_run=7", "full_sync_base=3"
        for order in ([self.REQUEST, run, base], [base, self.REQUEST, run], [run, base, self.REQUEST]):
            self.assertEqual((7, 3), runner.stream_parameters([part for item in order for part in ("-i", item)]))
        for rejected in ([], ["-i", self.REQUEST, "-i", run],
                         ["-i", self.REQUEST, "-i", run, "-i", base, "-i", "job.mode=BATCH"],
                         ["-i", self.REQUEST, "-i", run, "-i", run],
                         ["-i", self.REQUEST, "-i", run, "--set", base],
                         ["-i", self.REQUEST, "-i", "full_sync_run=0", "-i", base],
                         ["-i", self.REQUEST, "-i", "full_sync_run=1000000", "-i", base],
                         ["-i", self.REQUEST, "-i", "full_sync_run=2", "-i", base],
                         ["-i", self.REQUEST.replace("STREAM_ON", "RUN"), "-i", run, "-i", base]):
            with self.assertRaises(runner.InvalidPlan, msg=str(rejected)):
                runner.stream_parameters(rejected)

    def test_first_start_submits_a_new_job_under_the_derived_job_id(self):
        self.assertEqual(42000001, self.start(1, 1))
        query, body = self.zeta.submits[0]
        self.assertEqual({"jobId": "42000001", "jobName": "dh_full_sync_42"}, query)
        self.assertEqual({"env": {}}, body)
        self.assertEqual(1, len(self.zeta.submits))

    def test_restart_continues_from_the_nearest_job_that_left_a_checkpoint(self):
        # 第 3 次启动没跑起来（没有断点），第 2 次留有断点。
        self.zeta.checkpoints.add(self.job(2))
        self.zeta.jobs[self.job(2)] = ["CANCELED"]
        self.assertEqual(self.job(4), self.start(4, 1))
        self.assertEqual([str(self.job(3)), str(self.job(2))],
                         [query.get("restoreSourceJobId") for query, _ in self.zeta.submits])
        self.assertTrue(all(query["restoreMode"] == "CHECKPOINT" and query["jobId"] == str(self.job(4))
                            for query, _ in self.zeta.submits))
        self.assertIn(f"从作业 {self.job(2)} 的断点继续", self.output.getvalue())

    def test_start_without_any_checkpoint_falls_back_to_a_new_read(self):
        self.assertEqual(self.job(3), self.start(3, 1))
        self.assertEqual([str(self.job(2)), str(self.job(1)), None],
                         [query.get("restoreSourceJobId") for query, _ in self.zeta.submits])
        self.assertIn("没有找到可恢复的断点", self.output.getvalue())

    def test_resync_ignores_older_checkpoints_but_still_stops_the_previous_job(self):
        self.zeta.checkpoints.update({self.job(1), self.job(2)})
        self.zeta.jobs[self.job(2)] = ["RUNNING"]
        self.assertEqual(self.job(3), self.start(3, 3))
        self.assertEqual([(self.job(2), True)], self.zeta.stops)
        self.assertEqual([None], [query.get("restoreSourceJobId") for query, _ in self.zeta.submits])
        self.assertIn("重新开始", self.output.getvalue())

    def test_only_recent_starts_are_searched_for_a_checkpoint(self):
        self.zeta.checkpoints.add(self.job(1))
        self.start(runner.RESTORE_LOOKBACK + 2, 1)
        sources = [query.get("restoreSourceJobId") for query, _ in self.zeta.submits]
        self.assertEqual(runner.RESTORE_LOOKBACK + 1, len(sources))
        self.assertEqual(str(self.job(2)), sources[-2])
        self.assertIsNone(sources[-1])

    def test_rerun_of_the_same_start_attaches_to_the_running_job(self):
        self.zeta.jobs[self.job(5)] = ["RUNNING"]
        self.assertEqual(self.job(5), self.start(5, 1))
        self.assertEqual([], self.zeta.submits)
        self.assertIn("接管", self.output.getvalue())

    def test_rerun_of_a_start_whose_job_already_ended_fails(self):
        self.zeta.jobs[self.job(5)] = ["FAILED"]
        with self.assertRaisesRegex(runner.StreamFailure, "已结束（FAILED）"):
            self.start(5, 1)
        self.assertEqual([], self.zeta.submits)

    def test_a_previous_job_that_cannot_be_stopped_blocks_the_start(self):
        self.zeta.jobs[self.job(1)] = ["RUNNING"]
        self.zeta.savepoint_stops = False
        original = self.zeta.stops
        with mock.patch.object(runner, "PREVIOUS_STOP_WAIT_SECONDS", 0.2):
            # 保存点停不下来时改为取消，取消成功即可继续。
            self.assertEqual(self.job(2), self.start(2, 1))
        self.assertEqual([(self.job(1), True), (self.job(1), False)], original)

        self.zeta.jobs[self.job(2)] = ["RUNNING"]
        with mock.patch.object(self.client, "stop", return_value=True), \
                mock.patch.object(runner, "PREVIOUS_STOP_WAIT_SECONDS", 0.05):
            with self.assertRaisesRegex(runner.StreamFailure, "未能停止"):
                self.start(3, 1)
        with self.assertRaisesRegex(runner.StreamFailure, "收到停止请求"):
            with mock.patch.object(self.client, "stop", return_value=True):
                self.start(3, 1, Flag(stop_at=1))

    def test_submit_rejection_is_reported_without_credentials(self):
        self.zeta.rejection = ("connect jdbc:mysql://cdc_reader:fixture-source@source-mysql/shop "
                               "password=fixture-source\n  at org.apache.seatunnel")
        with self.assertRaises(runner.StreamFailure) as failure:
            self.start(1, 1)
        self.assertNotIn("fixture-source", str(failure.exception))
        self.assertNotIn("org.apache", str(failure.exception))
        self.assertIn("Zeta 未受理作业", str(failure.exception))
        # 全新提交时即使回了“没有断点”也不当作可回退的情况。
        self.zeta.rejection = "No checkpoint found"
        with self.assertRaises(runner.StreamFailure):
            self.start(1, 1)

    def test_guard_fails_the_instance_when_the_job_ends_by_itself(self):
        job = self.job(1)
        self.zeta.jobs[job] = ["RUNNING", "RUNNING", "FAILED"]
        self.zeta.errors[job] = "Access denied for user password=fixture-source\n  at com.mysql"
        self.assertEqual(1, self.guard(job))
        text = self.output.getvalue()
        self.assertIn(f"作业 {job} 状态=RUNNING", text)
        self.assertIn("状态=FAILED：Access denied for user password=***", text)
        self.assertNotIn("fixture-source", text)
        self.assertEqual(1, text.count("状态=RUNNING"))
        for ended in ("CANCELED", "FINISHED", "SAVEPOINT_DONE"):
            self.zeta.jobs[job] = [ended]
            self.assertEqual(1, self.guard(job), ended)

    def test_guard_fails_when_zeta_forgets_the_job_or_stays_unreachable(self):
        job = self.job(1)
        self.zeta.jobs[job] = ["RUNNING"]
        flag = Flag()
        missing = iter([("RUNNING", ""), (None, ""), ("RUNNING", ""), (None, ""), (None, ""), (None, "")])
        with mock.patch.object(self.client, "status", side_effect=lambda _job: next(missing)):
            self.assertEqual(1, self.guard(job, flag))
        self.assertEqual(6, flag.waits)
        self.assertIn("找不到作业", self.output.getvalue())

        self.zeta.down = True
        with mock.patch.object(runner, "UNREACHABLE_SECONDS", 0.05):
            self.assertEqual(1, self.guard(job))
        self.assertIn("持续无法访问 Zeta 服务", self.output.getvalue())
        self.assertEqual([], self.zeta.stops)

    def test_stop_signal_stops_the_job_with_a_savepoint(self):
        job = self.job(1)
        self.zeta.jobs[job] = ["RUNNING"]
        self.assertEqual(143, self.guard(job, Flag(stop_at=3)))
        self.assertEqual([(job, True)], self.zeta.stops)
        self.assertEqual(["SAVEPOINT_DONE"], self.zeta.jobs[job])
        self.assertIn("已停止", self.output.getvalue())

    def test_stop_signal_cancels_when_the_savepoint_does_not_finish_in_time(self):
        job = self.job(1)
        self.zeta.jobs[job] = ["RUNNING"]
        self.zeta.savepoint_stops = False
        pauses = []
        self.assertTrue(runner.end_job(self.client, job, 0.2, lambda seconds: (pauses.append(seconds),
                                                                              time.sleep(0.03))))
        self.assertEqual([(job, True), (job, False)], self.zeta.stops)
        self.assertTrue(pauses)

        # Zeta 始终不结束时，按未确认返回，由下次启动前再确认。
        self.zeta.jobs[job] = ["RUNNING"]
        with mock.patch.object(self.client, "stop", return_value=True):
            self.assertFalse(runner.end_job(self.client, job, 0.1, lambda _seconds: time.sleep(0.03)))
        with mock.patch.object(self.client, "stop", return_value=True), \
                mock.patch.object(runner, "STOP_WAIT_SECONDS", 0), contextlib.redirect_stderr(self.output):
            self.assertEqual(143, runner.stop_stream(self.client, job))
        self.assertIn("仍在收尾", self.output.getvalue())
        self.zeta.down = True
        with contextlib.redirect_stderr(self.output):
            self.assertEqual(143, runner.stop_stream(self.client, job))
        self.assertIn("未能确认作业", self.output.getvalue())

    def test_cluster_file_requires_a_plain_rest_address_and_paired_credentials(self):
        for cluster in (None, {}, {"restUrl": "ftp://zeta:8080"}, {"restUrl": "http://user:secret@zeta:8080"},
                        {"restUrl": "http://zeta:8080?token=1"}, {"restUrl": "http://zeta:8080", "username": "ops"},
                        {"restUrl": "http://zeta:8080", "password": "fixture"},
                        {"restUrl": "http://zeta:8080", "username": "", "password": "fixture"},
                        {"restUrl": "http://zeta:8080", "caFile": "/opt/ca.pem"},
                        {"restUrl": "http://zeta:8080", "token": "fixture"}, {"restUrl": "http://zeta :8080"}):
            with self.assertRaises(runner.InvalidPlan, msg=str(cluster)):
                runner.Zeta(cluster)
        self.assertEqual("http://zeta:8080/seatunnel", runner.Zeta({"restUrl": "http://zeta:8080/seatunnel/"}).base)

    def test_basic_credentials_are_sent_and_a_refused_account_is_reported(self):
        secured = FakeZeta(credentials="Basic b3BzOmZpeHR1cmU=")
        self.addCleanup(secured.close)
        secured.jobs[self.job(1)] = ["RUNNING"]
        accepted = runner.Zeta({"restUrl": secured.url, "username": "ops", "password": "fixture"})
        self.assertEqual(("RUNNING", ""), accepted.status(self.job(1)))
        refused = runner.Zeta({"restUrl": secured.url})
        with self.assertRaisesRegex(runner.StreamFailure, "拒绝了 Worker 的账号"):
            refused.status(self.job(1))
        with self.assertRaisesRegex(runner.StreamFailure, "拒绝了 Worker 的账号"):
            refused.submit(self.job(2), {}, "dh_full_sync_42")

    def test_main_runs_a_cdc_plan_end_to_end_and_keeps_secrets_out_of_the_log(self):
        with tempfile.TemporaryDirectory() as directory:
            plan, bindings, cluster = (Path(directory) / name for name in ("plan.json", "bind.json", "cluster.json"))
            plan.write_text(json.dumps(self.plan), encoding="utf-8")
            bindings.write_text(json.dumps(self.bindings), encoding="utf-8")
            cluster.write_text(json.dumps({"restUrl": self.zeta.url}), encoding="utf-8")
            args = ["--config", str(plan), "-i", "full_sync_base=1", "-i", self.REQUEST, "-i", "full_sync_run=1"]
            handlers = {number: signal.getsignal(number) for number in (signal.SIGTERM, signal.SIGINT)}
            self.addCleanup(lambda: [signal.signal(number, handler) for number, handler in handlers.items()])

            def fail_soon():
                # 等作业提交后把它置为失败，模拟来源账号没有复制权限。
                deadline = time.monotonic() + 5
                while not self.zeta.submits and time.monotonic() < deadline:
                    time.sleep(0.01)
                self.zeta.jobs[self.job(1)] = ["FAILED"]

            with mock.patch.object(runner, "BINDINGS_FILE", bindings), \
                    mock.patch.object(runner, "CLUSTER_FILE", cluster), \
                    mock.patch.object(runner, "POLL_SECONDS", 0.05), \
                    contextlib.redirect_stdout(self.output), contextlib.redirect_stderr(self.output):
                threading.Thread(target=fail_soon, daemon=True).start()
                self.assertEqual(1, runner.main(args))
                # 批任务的参数形式、缺少 Zeta 配置都不能启动实时同步。
                self.assertEqual(2, runner.main(args[:2]))
                self.assertEqual(2, runner.main(args[:2] + ["-i", self.REQUEST.replace("STREAM_ON", "RUN")]))
                with mock.patch.object(runner, "CLUSTER_FILE", Path(directory) / "absent.json"):
                    self.assertEqual(2, runner.main(args))
        query, body = self.zeta.submits[0]
        self.assertEqual("42000001", query["jobId"])
        self.assertEqual("fixture-source", body["source"][0]["password"])
        text = self.output.getvalue()
        self.assertIn("已提交（重新开始", text)
        self.assertIn("状态=FAILED", text)
        self.assertIn("无法读取 Worker 上的数据连接配置或 Zeta 服务配置", text)
        self.assertNotIn("fixture", text)
        self.assertEqual(1, len(self.zeta.submits))

    def test_engine_errors_are_reduced_to_one_masked_line(self):
        self.assertEqual("jdbc:mysql://***@h:3306/db password=*** pwd : ***",
                         runner.safe_text("\n jdbc:mysql://u:p@h:3306/db password=secret pwd : x \nsecond line"))
        self.assertEqual(300, len(runner.safe_text("x" * 1000)))
        self.assertEqual("", runner.safe_text(" \n"))


if __name__ == "__main__":
    unittest.main()
