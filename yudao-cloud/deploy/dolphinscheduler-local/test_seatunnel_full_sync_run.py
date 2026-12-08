import importlib.util
import json
from pathlib import Path
import tempfile
import unittest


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
            "columns": ["id", "label"], "batchSize": 250, "upsertKeys": [],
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

        self.plan.update(columns=["tenant", "id", "label", "amount"], upsertKeys=["tenant", "id"])
        runner.validate_plan(self.plan)
        self.assertEqual('INSERT INTO "public"."TargetTable" ("tenant", "id", "label", "amount") VALUES (?, ?, ?, ?) '
                         'ON CONFLICT ("tenant", "id") DO UPDATE SET "label" = EXCLUDED."label", '
                         '"amount" = EXCLUDED."amount"', runner.sink_statement(self.plan))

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

    def test_doris_is_not_accepted_as_a_source(self):
        with self.assertRaises(runner.InvalidPlan):
            runner.validate_plan({**self.plan, "sourceProduct": "DORIS"})
        with self.assertRaises(runner.InvalidPlan):
            runner.validate_plan({**self.plan, "targetProduct": "ORACLE"})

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


if __name__ == "__main__":
    unittest.main()
