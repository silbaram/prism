import os
from pathlib import Path
import runpy
import subprocess
import tempfile
import unittest
from unittest.mock import patch

from first_use import observe, summarize


class OnboardingTests(unittest.TestCase):
    def setUp(self):
        root = tempfile.TemporaryDirectory()
        self.addCleanup(root.cleanup)
        self.settings = Path(root.name) / "private"
        self.initialize = runpy.run_path(str(Path(__file__).with_name("init-environment.py")))["initialize"]

    def test_admin_and_approver_need_distinct_safe_names_before_prompt(self):
        with patch("getpass.getpass") as prompt:
            for stage, admin, approver in (("production", "alice", "Alice"), ("production", "alice", None),
                                          ("staging", "alice", "bob"), ("staging", "alice\nX=1", None),
                                          ("production", None, "bob")):
                with self.assertRaises(ValueError):
                    self.initialize(stage, self.settings, 3306, admin=admin, approver=approver)
            self.assertFalse(self.settings.exists())
            prompt.assert_not_called()

    def test_password_mismatch_and_failed_hash_leave_no_partial_install(self):
        with patch("getpass.getpass", side_effect=["one", "two", "one", "one", "가" * 25, "가" * 25]), \
                patch("subprocess.run") as runner:
            runner.return_value.stdout = "invalid"
            for _ in range(3):
                with self.assertRaises(ValueError):
                    self.initialize("staging", self.settings, 3306, admin="alice")
                self.assertFalse(self.settings.exists())
            runner.assert_called_once()

    def test_production_rejects_a_shared_password_before_creating_files(self):
        with patch("getpass.getpass", return_value="shared"), patch("subprocess.run") as runner:
            runner.return_value.stdout = "$2a$10$" + "x" * 53
            with self.assertRaisesRegex(ValueError, "달라야"):
                self.initialize("production", self.settings, 3306, admin="alice", approver="bob")
        self.assertFalse(self.settings.exists())

    def test_only_hashes_stored_in_private_admin_file(self):
        with patch("getpass.getpass", side_effect=["first-secret"] * 2 + ["second-secret"] * 2), \
                patch("subprocess.run") as runner:
            runner.return_value = subprocess.CompletedProcess([], 0, stdout="$2a$10$" + "x" * 53)
            self.initialize("production", self.settings, 3306, admin="alice", approver="bob")
            for call in runner.call_args_list:
                self.assertNotIn("secret", str(call.args))
                self.assertNotIn("secret", str(call.kwargs["env"]))
            with self.assertRaises(FileExistsError):
                self.initialize("production", self.settings, 3306, admin="alice", approver="bob")
        for path in self.settings.iterdir():
            self.assertEqual(os.stat(path).st_mode & 0o777, 0o600)
            self.assertNotIn("secret", path.read_text())
        admin = (self.settings / "admin.env").read_text()
        self.assertIn("PRISM_ADMIN_APPROVER_USERNAME=bob", admin)
        self.assertIn("SERVER_SERVLET_SESSION_COOKIE_SECURE=true", admin)
        self.assertEqual(admin.count("$2a$10$"), 2)

    def test_observations_keep_assisted_and_stopped_trials_in_the_denominator(self):
        with patch("builtins.input", side_effect=["", "h", "h", "y", "", "y", "", KeyboardInterrupt, "", "n"]), \
                patch("first_use.time.monotonic", side_effect=[0, 1, 3, 30, 40, 940, 950, 960, 970, 980]):
            records = [observe(task) for task in ("install", "install", "install", "demo")]
        self.assertEqual(records[0]["first_help_seconds"], 1)
        results = summarize(records)
        self.assertEqual(results["install"], dict(attempts=3, stopped=1, assisted_completions=1,
            independent_completions=1, independent_percent=33.3, independent_median_seconds=900, independent_within_target=1))
        self.assertIsNone(results["demo"]["independent_median_seconds"])
