from contextlib import ExitStack, closing
from datetime import datetime, timezone
import io
import json
from pathlib import Path
import sqlite3
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

from archive_history import export, snapshot_sql, write_snapshot
from recovery_drill import LiveLedger, backup_coordinates
from release_measurements import check_history, snapshot_digest
from standby import SshStandby
from scale_check import measure, verify_metrics


class HistoryTests(unittest.TestCase):
    def test_scale_verifies_each_arms_retention_and_revenue_columns(self):
        events = business = ""
        for arm, net in (("A", "27.50"), ("B", "32.50")):
            events += f"<td>{arm}</td><td>5</td><td>1</td><td>1</td>"
            business += (f'<tr><th><strong>{arm}</strong><small>USD</small></th>'
                         '<td data-label="노출"><span>5</span></td><td data-label="유효 주문"><span>1</span></td>'
                         f'<td data-label="순매출"><strong>{net}</strong></td></tr>')
            for day, eligible in ((1, 5), (7, 5), (30, 0)):
                business += (f'<tr><th scope="row">{arm}</th><td>D{day}</td>'
                             f'<td>{eligible}</td><td>0</td></tr>')
        verify_metrics(10, events, business)
        for broken in (business.replace("D7", "D8"), business.replace("27.50", "32.50"),
                       business.replace("유효 주문", "노출"), business.replace("0</td></tr>", "1</td></tr>")):
            with self.assertRaises(AssertionError):
                verify_metrics(10, events, broken)

    @patch("scale_check.check_history")
    @patch("scale_check.seed_recovery", return_value={})
    def test_scale_checks_cold_and_repeated_responses(self, seed, check):
        def sql(query):
            return "100\t50" if "ANALYZE TABLE" in query else "1"

        samples = [(200, f"sample-{n}") for n in range(8)]
        with patch("scale_check.verify_metrics") as verify, patch("builtins.print"):
            get = iter(samples)
            measure(sql, lambda _: next(get), [10], [])
            self.assertEqual([call.args for call in verify.call_args_list],
                             [(10, f"sample-{i}", f"sample-{i + 4}") for i in range(4)])

    def test_recovered_history_requires_same_experiment_and_refund_ledger(self):
        with closing(sqlite3.connect(":memory:")) as db:
            db.executescript("""
                CREATE TABLE experiments AS SELECT 1 id, 'history' experiment_key;
                CREATE TABLE log_impression AS SELECT 7 id, 'history' experiment_key, 'u' user_id, 'A' variant;
                CREATE TABLE analysis_observations AS SELECT 1 experiment_id, 7 exposure_id,
                    'u' user_id, 'A' variant, 1 finalized_at, 2750 outcome_value;
                CREATE TABLE log_conversion AS SELECT 8 id, 7 impression_id, 'history' experiment_key,
                    'u' user_id, 'A' variant, 'purchase' event_name, 3250 amount_minor, 500 refunded_minor;
                CREATE TABLE revenue_refund AS SELECT 8 purchase_id, 'r' event_id, 500 amount_minor;
            """)

            def verify():
                check_history(lambda query: " ".join(map(str, db.execute(query).fetchone())),
                              dict(users=1, purchases=1, refunds=1), "history")

            verify()
            for change in ("analysis_observations SET experiment_id=2",
                           "log_conversion SET experiment_key='other'",
                           "log_conversion SET refunded_minor=0",
                           "log_conversion SET event_name='other'"):
                with self.subTest(change=change), self.assertRaises(AssertionError):
                    db.execute("UPDATE " + change)
                    try:
                        verify()
                    finally:
                        db.rollback()

    def test_snapshot_coordinates_are_taken_from_the_dump(self):
        header = b"-- CHANGE REPLICATION SOURCE TO SOURCE_LOG_FILE='binlog.000019', SOURCE_LOG_POS=152;\n"
        self.assertEqual(backup_coordinates(io.BytesIO(header)), ("binlog.000019", 152))
        self.assertEqual(snapshot_digest(io.BytesIO(header + b"data")), snapshot_digest(io.BytesIO(b"data")))
        for line in (b"", header * 2, header.replace(b"152", b"1"), header.replace(b"binlog.", b"../")):
            with self.assertRaises(ValueError):
                backup_coordinates(io.BytesIO(line))

    def test_missing_tail_is_counted_but_bad_attribution_gaps_and_duplicates_fail(self):
        ledger = LiveLedger(None)
        ledger.entries = [(9, "user", "A", "exposure"), (9, "user", "A", "purchase"),
                          (11, "next", "B", "exposure")]
        shown = "9\tuser\tA\texposure\t0\n"
        paid = "9\tuser\tA\tpurchase\t1\n"
        self.assertEqual(ledger.reconcile(lambda _: shown),
                         dict(acknowledged=3, restored=1, lost=2, lost_purchases=1))
        for data in (paid, shown + shown, shown + paid.replace("A", "B"), shown + paid.replace("9", "10")):
            with self.assertRaises(AssertionError):
                ledger.reconcile(lambda _: data)

    def test_archive_refuses_partial_files_wrong_user_wrong_refund_or_wrong_totals(self):
        rows = [
            ["snapshot", "staging", "test", "shop", "cutoff", "now"],
            ["experiments", 1, "test", "paid", "ENDED", "then", None],
            ["log_impression", 9, "test", "A", "a\t😀", "then", "shown", "now"],
            ["log_conversion", 11, "test", "A", "a\t😀", 9, "paid", "then", "paid", "now", 120, "USD", 3, 20],
            ["revenue_refund", "refund", 11, 20, "then"],
            ["metric", "log_impression", "A", 1, 1],
            ["metric", "log_conversion", "A", "paid", "USD", 1, 1, 120, 3, 20],
            ["metric", "revenue_refund", 1, 20],
            ["variants", 1, 1, "A", 100, None],
            ["metric", "variants", "A", 100, 1],
            ["analysis_plans", 1, "A", 168, 24, "{}", 0, None, None, None, "CUSTOM", "INCREASE",
             "주문당 상품 수", "ITEMS", "VALID_ORDERS", 1, "USD", "then"],
            ["metric", "analysis_plans", 1, 1],
            ["analysis_observations", "sample", 1, "a\t😀", "A", 9, "then", "then", "then", "{}",
             None, None, 3, 1, "then"],
            ["metric", "analysis_observations", "A", 1, 1, 3, 1],
            ["complete"]
        ]
        def write(items):
            with closing(sqlite3.connect(":memory:")) as db:
                return write_snapshot(map(json.dumps, items), db)
        self.assertEqual(write(rows)["log_conversion"], 1)
        with self.assertRaisesRegex(ValueError, "Incomplete"):
            write(rows[:-1])
        for index, col, value in ((3, 4, "other"), (4, 3, 10), (5, 3, 3), (1, 4, "ACTIVE"),
                                  (3, 2, "other-experiment"), (8, 2, 99), (8, 4, 50), (4, 2, 999),
                                  (3, -2, 1), (12, -2, 0)):
            broken = [row.copy() for row in rows]
            broken[index][col] = value
            with self.assertRaises(ValueError):
                write(broken)
        # Totals can match even when the source has an impossible reversal.
        for amount in (0, -1, 121):
            broken = [row.copy() for row in rows]
            broken[4][3] = amount
            for index in (3, 6, 7):
                broken[index][-1] = amount
            with self.assertRaisesRegex(ValueError, "refund amount"):
                write(broken)
        premature = [row.copy() for row in rows]
        premature[3][7] = "2026-01-02 00:00:00"
        premature[4][4] = "2026-01-01 23:59:59"
        with self.assertRaisesRegex(ValueError, "occurrence time"):
            write(premature)
        with self.assertRaisesRegex(ValueError, "matching variant"):
            write(rows[:8] + rows[9:])
        with tempfile.TemporaryDirectory() as temp:
            path = Path(temp) / "report.sqlite"
            command = [sys.executable, "-c", "print(" + repr("\n".join(map(json.dumps, rows))) + ")"]
            with self.assertRaises(RuntimeError):
                export(command[:2] + [command[2] + ";exit(1)"], 1, datetime.now(timezone.utc), path)
            self.assertFalse(path.exists())
            export(command, 1, datetime.now(timezone.utc), path)
            self.assertEqual(path.stat().st_mode & 0o777, 0o600)
            with self.assertRaises(FileExistsError):
                export(command, 1, datetime.now(timezone.utc), path)

    def test_archive_preserves_minor_units_above_the_sqlite_integer_limit(self):
        amount = 999_999_999_999_999
        orders = 10_000
        def records(total):
            yield ["snapshot", "staging", "test", "shop", "cutoff", "now"]
            yield ["experiments", 1, "test", "paid", "ENDED", "then", None]
            yield ["variants", 1, 1, "A", 100, None]
            yield ["metric", "variants", "A", 100, 1]
            yield ["log_impression", 1, "test", "A", "user", "then", "shown", "now"]
            yield ["metric", "log_impression", "A", 1, 1]
            for i in range(orders):
                yield ["log_conversion", i, "test", "A", "user", 1, "paid", "then", str(i), "now", amount, "KRW", None, 0]
            yield ["metric", "log_conversion", "A", "paid", "KRW", orders, 1, total, 0, 0]
            yield ["metric", "revenue_refund", 0, 0]
            yield ["complete"]

        with closing(sqlite3.connect(":memory:")) as db:
            counts = write_snapshot(map(json.dumps, records(orders * amount)), db)
            self.assertEqual(counts["log_conversion"], orders)
        with closing(sqlite3.connect(":memory:")) as db, self.assertRaisesRegex(ValueError, "metrics differ"):
            write_snapshot(map(json.dumps, records(orders * amount - 1)), db)

    def test_snapshot_parameters_are_validated_before_mysql(self):
        for invalid in ("1 OR 1", 0, -1, True):
            with self.assertRaises(ValueError):
                snapshot_sql(invalid, datetime.now(timezone.utc))
        with self.assertRaises(ValueError):
            snapshot_sql(1, datetime.now())

    def test_reject_invalid_drills_before_installing(self):
        for args in (["--measure", "scale", "--scale-users", "10", "10"], ["--measure", "scale", "--product"],
                     ["--measure", "recovery", "--tail-visits", "3"], ["--live-recovery", "--measure", "http"],
                     ["--measure", "recovery", "--live-recovery", "--point-in-time"],
                     ["--measure", "recovery", "--standby-host", "lab"],
                     ["--measure", "recovery", "--live-recovery", "--standby-host", "-F"]):
            result = subprocess.run([sys.executable, Path(__file__).with_name("verify-distribution.py"),
                                     "missing.zip", *args], capture_output=True)
            self.assertEqual(result.returncode, 2, result.stderr)

    def test_ssh_drill_uses_only_the_new_container_and_keeps_passwords_off_argv(self):
        with tempfile.TemporaryDirectory() as temp, patch("standby.subprocess.Popen") as tunnel, \
                patch("standby.select.select", return_value=([1], [], [])), patch("standby.subprocess.run") as run:
            tunnel.return_value.stdout.readline.return_value = b"ready\n"
            run.return_value.stdout = "a" * 64
            run.return_value.returncode = 0
            root = Path(temp)
            for name in ("schema.sql", "app-grants.sql"):
                (root / name).write_text("SELECT 1;")
            with ExitStack() as stack:
                SshStandby(stack, "test-host", root, dict(PRISM_DB_ROOT_PASSWORD="private-root",
                           SPRING_DATASOURCE_PASSWORD="private-app"), 1111, 2222)
            self.assertIn("ForwardAgent=no", tunnel.call_args.args[0])
            self.assertIn("private-root", run.call_args_list[0].kwargs["input"])
            self.assertNotIn("private-", str([c.args for c in run.call_args_list]))
            self.assertTrue(run.call_args.args[0][-1].endswith("stop " + "a" * 64))
