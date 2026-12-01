import base64
import importlib.util
import json
import os
from pathlib import Path
import unittest


spec = importlib.util.spec_from_file_location("datax_doris_run", Path(__file__).with_name("datax-doris-run.py"))
runner = importlib.util.module_from_spec(spec)
spec.loader.exec_module(runner)


class DataxDorisRunnerTest(unittest.TestCase):
    def setUp(self):
        self.plan = {
            "sourceDatabaseId": "101", "targetDatabaseId": "104", "sourceProduct": "POSTGRESQL",
            "sourceSchema": "public", "sourceTable": "order_lines", "targetSchema": "warehouse",
            "targetTable": "order_lines", "columns": ["id", "amount"], "batchSize": 100,
        }
        self.bindings = {
            "101": {"product": "POSTGRESQL", "jdbcUrl": "jdbc:postgresql://pg/fixture",
                    "username": "reader", "password": "source_test_secret"},
            "104": {"product": "DORIS", "jdbcUrl": "jdbc:mysql://doris:9030/warehouse",
                    "username": "writer", "password": "target_test_secret"},
            "datax": {"104": {"dorisLoadUrls": ["doris:8030"]}},
        }

    @staticmethod
    def parse(plan):
        token = base64.urlsafe_b64encode(json.dumps(plan).encode()).decode().rstrip("=")
        return runner.parse_plan(token)

    def test_fixed_postgresql_projection_and_doris_row_batch(self):
        job = runner.make_job(self.parse(self.plan), self.bindings)["job"]
        node = job["content"][0]
        reader, writer = node["reader"], node["writer"]
        self.assertEqual(reader["name"], "postgresqlreader")
        self.assertEqual(reader["parameter"]["connection"][0]["querySql"],
                         ['SELECT "id", "amount" FROM "public"."order_lines"'])
        self.assertEqual(writer["name"], "doriswriter")
        self.assertEqual(writer["parameter"]["maxBatchRows"], 100)
        self.assertEqual(writer["parameter"]["preSql"], [])
        self.assertEqual(writer["parameter"]["postSql"], [])
        self.assertEqual(writer["parameter"]["loadProps"]["max_filter_ratio"], "0")
        self.assertEqual(job["setting"]["errorLimit"], {"record": 0, "percentage": 0})

    def test_forbid_invalid_and_unrequested_plan_values(self):
        for delta in ({"sourceDatabaseId": "104"}, {"batchSize": True}, {"batchSize": 10001},
                      {"sourceTable": "a; truncate b"}, {"columns": ["id", "id"]},
                      {"rawScript": "echo"}, {"targetSchema": "another-db"}, {"sourceProduct": "ODPS"}):
            with self.subTest(delta=delta), self.assertRaises(runner.InvalidPlan):
                self.parse(self.plan | delta)

    def test_mariadb_maps_reader_to_mysql_at_same_endpoint(self):
        self.plan.update(sourceProduct="MARIADB", sourceSchema="fixture")
        self.bindings["101"].update(product="MARIADB", jdbcUrl="jdbc:mariadb://maria/fixture")
        self.bindings["datax"]["101"] = {"jdbcUrl": "jdbc:mysql://maria:3306/fixture?useSSL=false"}
        node = runner.make_job(self.parse(self.plan), self.bindings)["job"]["content"][0]
        self.assertEqual(node["reader"]["name"], "mysqlreader")
        self.assertEqual(node["reader"]["parameter"]["connection"][0]["querySql"],
                         ["SELECT `id`, `amount` FROM `fixture`.`order_lines`"])
        self.bindings["datax"]["101"]["jdbcUrl"] = "jdbc:mysql://different-host/fixture"
        with self.assertRaisesRegex(runner.InvalidPlan, "相同数据库"):
            runner.make_job(self.parse(self.plan), self.bindings)

    def test_forbid_url_credentials_and_jdbc_schema_drift(self):
        for bad_url in ("jdbc:mysql://user@doris/warehouse", "jdbc:mysql://doris/warehouse?pass%77ord=secret",
                        "jdbc:mysql://doris/other", "jdbc:postgresql://doris/warehouse"):
            with self.subTest(url=bad_url), self.assertRaises(runner.InvalidPlan):
                self.bindings["104"]["jdbcUrl"] = bad_url
                runner.make_job(self.parse(self.plan), self.bindings)

    def test_capture_only_numeric_complete_summary_lines(self):
        result = runner.DataxSummary()
        result.accept(b'{"password":"fixture-secret"}\n' + b"x" * runner.MAX_LINE_BYTES)
        result.accept("x读出记录总数 : 999\n读出记录总数 : 2".encode())
        result.accept("\n读写失败总数 : 0\n".encode())
        self.assertEqual(result.counts, {"读出记录总数": 2, "读写失败总数": 0})

    @unittest.skipUnless(hasattr(os, "memfd_create"), "Linux Worker")
    def test_job_is_private_and_descriptor_is_closed(self):
        with runner.private_file("test", b"protected") as fd:
            self.assertEqual(os.fstat(fd).st_mode & 0o777, 0o600)
            self.assertEqual(os.read(fd, 99), b"protected")
        with self.assertRaises(OSError):
            os.fstat(fd)


if __name__ == "__main__":
    unittest.main()
