import io
import json
import runpy
import shlex
import sqlite3
from contextlib import closing
import subprocess
import sys
import threading
import unittest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from unittest.mock import patch

import release_measurements as measurements
from http_probe import visitors
from recovery_drill import RelayArchive, coordinates


class MeasurementTests(unittest.TestCase):
    def test_required_http_load_and_latency_fail_before_report_is_marked_complete(self):
        finish = runpy.run_path(str(measurements.ROOT / "scripts/verify-distribution.py"))["finish_report"]
        for data in ({}, {"all_scheduled_verified": False},
                     {"all_scheduled_verified": True, "assignment_check": {"passed": False, "violations": ["slow"]}}):
            report = dict(data, completed=False)
            with self.assertRaises(SystemExit):
                finish(report, True)
            self.assertFalse(report["completed"])
        for strict in (True, False):
            report = dict(completed=False, all_scheduled_verified=strict)
            finish(report, strict)
            self.assertTrue(report["completed"])

    def test_assignment_limits_check_each_stage_and_only_the_initial_cold_second(self):
        first = dict(stage=1, completed=20, scheduled=20, direct_db_matches=True,
                     first_second_p95_ms=90, p95_ms=30)
        second = dict(first, stage=2, first_second_p95_ms=95)
        self.assertTrue(measurements.assignment_check([first, second], 30, 90)["passed"])
        check = measurements.assignment_check([first, dict(second, p95_ms=31)], 30, 89)
        self.assertEqual([(v["stage"], v["reason"]) for v in check["violations"]],
                         [(1, "first_second_p95_ms"), (2, "p95_ms")])
        for change in (dict(completed=19), dict(direct_db_matches=False), dict(p95_ms=None)):
            self.assertFalse(measurements.assignment_check([dict(first, **change)], 30, None)["passed"])
        self.assertFalse(measurements.assignment_check([], None, 90)["passed"])

    def test_latency_options_reject_warmups_or_nonpositive_limits_before_install(self):
        for args in (["--measure", "peak", "--max-cold-p95-ms", "100"],
                     ["--measure", "http", "--max-p95-ms", "0"],
                     ["--measure", "aa", "--max-p95-ms", "30"],
                     ["--measure", "aa", "--product"]):
            result = subprocess.run([sys.executable, measurements.ROOT / "scripts/verify-distribution.py",
                                     "unused.zip", *args], capture_output=True, text=True)
            self.assertEqual(result.returncode, 2, result.stderr)
            self.assertIn("error:", result.stderr)

    def test_ambiguous_disconnect_does_not_resubmit_the_post(self):
        requests = []

        class Handler(BaseHTTPRequestHandler):
            def do_POST(self):
                requests.append(self.rfile.read(int(self.headers["Content-Length"])))
                self.close_connection = True

        with ThreadingHTTPServer(("127.0.0.1", 0), Handler) as server:
            worker = threading.Thread(target=server.serve_forever, daemon=True)
            worker.start()
            try:
                probe = measurements.http_probe(server.server_port, "test-only")
                self.assertEqual(probe(1, 1, 1)["failures"], {"RemoteDisconnected": 1})
                self.assertEqual(len(requests), 1)
            finally:
                server.shutdown()
                worker.join()

    def test_probe_checks_the_response_and_uses_the_original_exposure(self):
        seen = []
        connections = []

        class Handler(BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def do_POST(self):
                connections.append(self.client_address)
                body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
                seen.append((self.path, body, self.headers.get("X-Prism-Api-Key")))
                response = json.dumps(dict(resultCode="0000", userId=body["userId"],
                                           variant="B", remoteImpressionId=42)).encode()
                self.send_response(200)
                self.send_header("Content-Length", str(len(response)))
                self.end_headers()
                self.wfile.write(response)

            def log_message(self, *_):
                pass

        with ThreadingHTTPServer(("127.0.0.1", 0), Handler) as server:
            worker = threading.Thread(target=server.serve_forever, daemon=True)
            worker.start()
            try:
                probe = measurements.http_probe(server.server_port, "test-only")
                stage = probe(3, 1, 1)
                self.assertEqual(stage["failures"], {})
                self.assertEqual(stage["done"][0][2:5], [True, "peak-3-1-0", 42])
                self.assertEqual([p for p, _, _ in seen], ["/v1/assign", "/v1/conversions/exposure"])
                self.assertEqual(len(set(connections)), 1)
                self.assertEqual(seen[-1][1]["impressionId"], 42)
                self.assertEqual([h for _, _, h in seen], ["test-only"] * 2)
            finally:
                server.shutdown()
                worker.join()

    def test_assignment_refusal_is_a_sent_failure_not_a_drop_or_a_success(self):
        class Handler(BaseHTTPRequestHandler):
            def do_POST(self):
                self.rfile.read(int(self.headers["Content-Length"]))
                self.send_response(503)
                self.send_header("Retry-After", "1")
                self.end_headers()
                self.wfile.write(self.server.response_body)

            def log_message(self, *_):
                pass

        with ThreadingHTTPServer(("127.0.0.1", 0), Handler) as server:
            worker = threading.Thread(target=server.serve_forever, daemon=True)
            worker.start()
            try:
                probe = measurements.http_probe(server.server_port, "test-only")
                server.response_body = b'{"code":"ASSIGNMENT_BUSY"}'
                with patch("builtins.print"):
                    stage, = measurements.peak_traffic(None, lambda _: "", [1], 1, warmup=0, probe=probe)
                self.assertEqual((stage["completed"], stage["dropped"], stage["overload_rejections"]), (0, 0, 1))
                self.assertEqual(stage["errors"], {"AssignmentBusy": 1})
                self.assertEqual(stage["error_percent"], 100)
                self.assertIsNone(stage["p95_ms"])
                self.assertEqual(stage["first_second_completed"], 0)
                self.assertIsNone(stage["first_second_request_p95_ms"])
                self.assertTrue(stage["direct_db_matches"])
                for response in (b'{"code":"UNAVAILABLE"}', b"proxy down"):
                    server.response_body = response
                    self.assertEqual(probe(1, 1, 1)["failures"], {"HTTPError": 1})
            finally:
                server.shutdown()
                worker.join()

    def test_ssh_worker_uses_the_same_probe_and_keeps_the_test_key_off_the_command_line(self):
        probe = measurements.http_probe(45432, "private-test-value", "load-test", workers=64)
        with patch("release_measurements.subprocess.run") as child:
            child.return_value = subprocess.CompletedProcess([], 0, stdout="{}")
            probe(2, 75, 15)
            command = child.call_args.args[0]
            self.assertIn("127.0.0.1:45432:127.0.0.1:45432", command)
            self.assertNotIn("private-test-value", " ".join(command))
            self.assertIn("StrictHostKeyChecking=yes", command)
            payload = json.loads(child.call_args.kwargs["input"])
            self.assertEqual(payload["key"], "private-test-value")
            self.assertEqual(payload["workers"], 64)
            self.assertEqual(shlex.split(command[-1])[-1], (measurements.ROOT / "scripts/http_probe.py").read_text())

    def test_unexpected_conversion_cannot_be_hidden_by_a_join_on_identity(self):
        def probe(*_):
            return dict(elapsed=1, failures={}, dropped_by_second={},
                        done=[["A", 3, False, "peak-1-1-0", 4, 1, 2, None, 0]])

        with closing(sqlite3.connect(":memory:")) as db, patch("builtins.print"):
            db.executescript("""
                CREATE TABLE log_impression(id, experiment_key, variant, user_id);
                CREATE TABLE log_conversion(id, impression_id, experiment_key, variant, user_id, event_name);
                INSERT INTO log_impression VALUES (4,'release-check','A','peak-1-1-0'),(5,'release-check','B','sdk-peak-0');
            """)
            def sql(query):
                if "SHOW GLOBAL" in query:
                    return ""
                return "\n".join("\t".join(map(str, row)) for row in db.execute(query))

            def verify():
                stage, = measurements.peak_traffic(None, sql, [1], 1, warmup=0, probe=probe)
                return stage["direct_db_matches"]

            self.assertTrue(verify())
            self.assertEqual(measurements.sdk_db_counts(sql, "peak"), (1, 1, 0))
            db.executescript("""
                INSERT INTO log_conversion VALUES (1,4,'release-check','B','peak-1-1-0','purchase'),
                    (2,5,'wrong-key','B','sdk-peak-0','purchase');
            """)
            self.assertFalse(verify())
            with self.assertRaisesRegex(AssertionError, "Misattributed"):
                measurements.sdk_db_counts(sql, "peak")

    def test_missing_requests_and_misattribution_are_measured_independently(self):
        def probe(stage, rate, seconds):
            return dict(elapsed=1, failures={}, dropped_by_second={"0": 1},
                        done=[["A", 3, True, "peak-1-2-0", 4, 1, 2, 1, 0]])

        def sql(query):
            return "Com_commit\t1" if "SHOW GLOBAL" in query else "B\tpeak-1-2-0\t4\t1"

        with patch("builtins.print"):
            result, = measurements.peak_traffic(None, sql, [2], 1, warmup=0, probe=probe)
        self.assertEqual((result["dropped"], result["completed"]), (1, 1))
        self.assertFalse(result["direct_db_matches"])
        self.assertEqual((result["dispatch_mean_ms"], result["request_mean_ms"]), (1, 2))
        self.assertEqual(result["first_second_completed"], 1)
        self.assertEqual(result["first_second_p95_ms"], 3)
        self.assertEqual(result["first_second_request_p95_ms"], 2)
        self.assertEqual(result["first_second_purchases"], 1)
        self.assertEqual(result["first_second_purchase_p95_ms"], 1)

    def test_purchase_latency_is_limited_to_visits_scheduled_in_the_first_second(self):
        def probe(*_):
            return dict(elapsed=2, failures={}, dropped_by_second={},
                        done=[["A", 2, False, "peak-1-1-0", 4, 0, 2, None, 0],
                              ["A", 2, True, "peak-1-1-1", 5, 0, 2, 99, 1]])

        with patch("builtins.print"):
            result, = measurements.peak_traffic(None, lambda _: "", [1], 2, warmup=0, probe=probe)
        self.assertEqual(result["purchase_p95_ms"], 99)
        self.assertEqual(result["first_second_purchases"], 0)
        self.assertIsNone(result["first_second_purchase_p95_ms"])

    def test_restore_tolerates_explicit_charset_only_in_matching_column_definitions(self):
        column = b"  `label` varchar(50) COLLATE utf8mb4_0900_bin DEFAULT NULL,\n"
        explicit = column.replace(b"COLLATE", b"CHARACTER SET utf8mb4 COLLATE")
        digest = lambda data: measurements.snapshot_digest(io.BytesIO(data))
        self.assertEqual(digest(column), digest(explicit))
        self.assertNotEqual(digest(column), digest(explicit.replace(b"0900_bin", b"0900_ai_ci")))
        self.assertNotEqual(digest(column), digest(explicit.replace(b"50", b"51")))
        self.assertNotEqual(digest(b"INSERT " + column), digest(b"INSERT " + explicit))
        self.assertNotEqual(digest(column + b"INSERT INTO orders VALUES (1)"),
                            digest(explicit + b"INSERT INTO orders VALUES (2)"))

    def test_revisit_sample_is_reproducible_and_includes_paying_customers(self):
        for length in (1, 7, 100, 1125):
            for percent in (0, 30, 99):
                ids = list(visitors(length, percent, 1))
                self.assertEqual(len(set(ids)), length - length * percent // 100)
                self.assertEqual(list(visitors(length, percent, 1)), ids)
        example = list(visitors(1125, 30, 1))
        self.assertTrue(any(example[i] in example[:i] for i in range(0, len(example), 5)))

    def test_returning_user_cannot_change_variant_even_when_both_records_exist(self):
        rows = [["A", 4, True, "peak-1-2-0", 4, 1, 3, 4, 0], ["B", 6, False, "peak-1-2-0", 5, 1, 5, None, 1]]
        def probe(*_):
            return dict(elapsed=1, failures={}, dropped_by_second={}, done=rows)
        def sql(query):
            return "Com_commit\t1" if "SHOW GLOBAL" in query else "A\tpeak-1-2-0\t4\t1\nB\tpeak-1-2-0\t5\t0"
        with self.assertRaisesRegex(AssertionError, "Variant changed"):
            measurements.peak_traffic(None, sql, [2], 1, warmup=0, probe=probe)

    def test_relay_refuses_ambiguous_snapshot_and_wrong_replay_boundary(self):
        relay = object.__new__(RelayArchive)
        relay.start = ("binlog.000001", 100)
        relay.source = lambda _: "binlog.000001\t120"
        with self.assertRaisesRegex(AssertionError, "Source changed"):
            relay.receive()
        with self.assertRaises(ValueError):
            coordinates(lambda _: "../invalid\t120")
        relay.cutoff = ("binlog.000002", 220)
        relay.target = lambda _, **options: "Replica_SQL_Running: No\nLast_IO_Errno: 0\nLast_SQL_Errno: 0\n" \
                                 "Relay_Source_Log_File: binlog.000002\nExec_Source_Log_Pos: 221"
        with self.assertRaises(AssertionError):
            relay.replay()

    def test_stage_distinguishes_cold_http_routes_pool_waits_and_mysql_updates(self):
        def sql(_):
            return "\n".join(f"statement/sql/{operation}\t12\t12000000000"
                             for operation in ("insert", "update", "select", "commit"))

        visits = {"hikaricp.connections.acquire": (3, .002), "hikaricp.connections.usage": (3, .03)}
        def metric(name):
            if name not in visits:
                return None
            count, seconds = visits[name]
            return dict(baseUnit="seconds", measurements=[
                dict(statistic="COUNT", value=count), dict(statistic="TOTAL_TIME", value=seconds)])

        before = measurements.traffic_timers(sql, metric)
        visits.update({"http.server.requests?tag=uri:/v1/assign": (2, .042),
                       "http.server.requests?tag=uri:/v1/conversions/exposure": (1, .009),
                       "hikaricp.connections.acquire": (5, .005)})
        after = measurements.traffic_timers(sql, metric)
        elapsed = measurements.timer_deltas(before, after)
        self.assertEqual(elapsed["api_assignment"], dict(count=2, mean_ms=21))
        self.assertEqual(elapsed["api_purchase"], dict(count=1, mean_ms=9))
        self.assertEqual(elapsed["api_connection_acquire"], dict(count=2, mean_ms=1.5))
        self.assertEqual(elapsed["mysql_update"], dict(count=0, mean_ms=None))
        with self.assertRaisesRegex(AssertionError, "Timer reset"):
            measurements.timer_deltas(after, before)

    def test_host_steal_excludes_guest_ticks_and_unavailable_counters(self):
        from unittest.mock import mock_open
        with patch("pathlib.Path.open", mock_open(read_data="cpu  10 5 20 42 7 3 5 8 12 6\n")):
            self.assertEqual(measurements.host_cpu_ticks(), (100, 8))
        self.assertEqual(measurements.steal_percent((100, 8), (180, 20)), 15)
        for start, end in ((None, (4, 1)), ((3, 0), None), ((3, 2), (4, 1)), ((4, 1), (4, 1))):
            self.assertIsNone(measurements.steal_percent(start, end))

    def test_planned_http_only_checks_first_exposures_without_an_sdk_tail(self):
        stages = [{"unique_users": 2}, {"unique_users": 1}]
        result = measurements.verify_mixed_observations(lambda _: "3 0 NULL 0 0", stages, 0)
        self.assertEqual(result["enrolled"], 3)
        self.assertIsNone(result["sdk_tail_ms"])
        for invalid in ("3 0 0 0 0", "3 1 NULL 0 0", "2 0 NULL 0 0", "3 0 NULL 0 1"):
            with self.subTest(invalid=invalid), self.assertRaises(AssertionError):
                measurements.verify_mixed_observations(lambda _: invalid, stages, 0)

    def test_mixed_requires_overlapping_sdk_activity_and_matching_segments(self):
        stages = [{"unique_users": 1}]
        result = measurements.verify_mixed_observations(lambda _: "3 0 1001 2 2", stages, 2, True)
        self.assertEqual(result["sdk_tail_ms"], 1)
        for invalid in ("3 0 NULL 2 2", "3 0 -1 2 2", "3 0 1001 1 2"):
            with self.subTest(invalid=invalid), self.assertRaises(AssertionError):
                measurements.verify_mixed_observations(lambda _: invalid, stages, 2, True)

    def test_empty_timer_interval_has_no_mean(self):
        elapsed = measurements.timer_deltas({"db": (3, 7.5)}, {"db": (3, 7.5)})
        self.assertEqual(elapsed["db"], {"count": 0, "mean_ms": None})


if __name__ == "__main__":
    unittest.main()
