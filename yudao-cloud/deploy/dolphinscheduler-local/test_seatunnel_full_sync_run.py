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

    def test_rejects_upsert_keys_for_append_only_runtime(self):
        self.plan["upsertKeys"] = ["id"]
        with self.assertRaises(runner.InvalidPlan):
            runner.validate_plan(self.plan)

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
