import io
import json
import shlex
import subprocess
import threading
import unittest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from unittest.mock import patch

import release_measurements as measurements


class MeasurementTests(unittest.TestCase):
    def test_probe_checks_the_response_and_uses_the_original_exposure(self):
        seen = []

        class Handler(BaseHTTPRequestHandler):
            def do_POST(self):
                body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
                seen.append((self.path, body, self.headers.get("X-Prism-Api-Key")))
                self.send_response(200)
                self.end_headers()
                self.wfile.write(json.dumps(dict(resultCode="0000", userId=body["userId"],
                                                variant="B", remoteImpressionId=42)).encode())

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
                self.assertEqual(seen[-1][1]["impressionId"], 42)
                self.assertEqual([h for _, _, h in seen], ["test-only"] * 2)
            finally:
                server.shutdown()
                worker.join()

    def test_ssh_worker_uses_the_same_probe_and_keeps_the_test_key_off_the_command_line(self):
        probe = measurements.http_probe(45432, "private-test-value", "load-test")
        with patch("release_measurements.subprocess.run") as child:
            child.return_value = subprocess.CompletedProcess([], 0, stdout="{}")
            probe(2, 75, 15)
            command = child.call_args.args[0]
            self.assertIn("127.0.0.1:45432:127.0.0.1:45432", command)
            self.assertNotIn("private-test-value", " ".join(command))
            self.assertIn("StrictHostKeyChecking=yes", command)
            self.assertEqual(json.loads(child.call_args.kwargs["input"])["key"], "private-test-value")
            self.assertEqual(shlex.split(command[-1])[-1], (measurements.ROOT / "scripts/http_probe.py").read_text())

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

    def test_empty_timer_interval_has_no_mean(self):
        elapsed = measurements.timer_deltas({"db": (3, 7.5)}, {"db": (3, 7.5)})
        self.assertEqual(elapsed["db"], {"count": 0, "mean_ms": None})


if __name__ == "__main__":
    unittest.main()
