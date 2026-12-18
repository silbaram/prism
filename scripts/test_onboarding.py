from contextlib import ExitStack
import os
from pathlib import Path
import runpy
import subprocess
import tempfile
import unittest
from unittest.mock import patch

from local_workspace import prepare
from quickstart import ports, check_requirements
from first_use import observe, summarize


class OnboardingTests(unittest.TestCase):
    def setUp(self):
        root = tempfile.TemporaryDirectory()
        self.addCleanup(root.cleanup)
        self.settings = Path(root.name) / "private"
        self.initialize = runpy.run_path(str(Path(__file__).with_name("init-environment.py")))["initialize"]

    def test_project_credentials_are_bound_and_separate(self):
        for bad in ("", "PAY", "pay.co", "-shop", "abc\nX=1", "a" * 33):
            with self.assertRaises(ValueError):
                self.initialize("staging", self.settings, 3306, project=bad)
        with patch("getpass.getpass", return_value="initial-secret"), patch("subprocess.run") as runner:
            runner.return_value.stdout = "$2a$10$" + "x" * 53
            self.initialize("staging", self.settings, 3306, admin="writer", project="checkout")
        def fields(name):
            path = self.settings / (name + ".env")
            self.assertEqual(os.stat(path).st_mode & 0o777, 0o600)
            return dict(line.split("=", 1) for line in path.read_text().splitlines())
        installation = fields("database")["PRISM_INSTALLATION_ID"]
        binding = "checkout.staging." + installation
        self.assertEqual(fields("admin")["PRISM_ADMIN_BINDING"], binding)
        self.assertEqual(fields("admin")["SERVER_SERVLET_SESSION_COOKIE_NAME"], "PRISM_" + installation)
        keys = fields("api")
        for purpose, client, field in (("sdk", "client", "PRISM_API_KEYS"), ("config", "config", "PRISM_API_CONFIG_KEYS"),
                                       ("events", "events", "PRISM_API_EVENT_KEYS"), ("monitor", "monitor", "PRISM_MONITORING_KEYS")):
            self.assertTrue(keys[field].startswith(f"prism.{binding}.{purpose}."))
            self.assertEqual([keys[field]], list(fields(client).values()))
        self.assertEqual(len({value.split(".")[-1] for value in keys.values()}), 4)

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

    def test_local_install_preserves_addresses_and_excludes_a_second_process(self):
        with ExitStack() as stack, patch("getpass.getpass", return_value="local-admin"), \
                patch("subprocess.run", return_value=subprocess.CompletedProcess([], 0, stdout="$2a$10$" + "x" * 53)):
            original = prepare(self.settings, stack, self.initialize, ports)
            self.assertNotIn("local-admin", (self.settings / "admin.env").read_text())
            self.assertIn(f"PRISM_API_URL=http://127.0.0.1:{original[0]}\n", (self.settings / "client.env").read_text())
            with ExitStack() as other, self.assertRaisesRegex(ValueError, "실행 중"):
                prepare(self.settings, other, self.initialize, ports)
        before = {file.name: file.read_bytes() for file in self.settings.iterdir()}
        with ExitStack() as stack:
            self.assertEqual(prepare(self.settings, stack, self.initialize, ports), original)
        self.assertEqual(before, {file.name: file.read_bytes() for file in self.settings.iterdir()})
        (self.settings / "initialized").touch()
        with ExitStack() as stack, patch("subprocess.run", return_value=subprocess.CompletedProcess([], 1)), \
                self.assertRaisesRegex(ValueError, "볼륨"):
            prepare(self.settings, stack, self.initialize, ports)

    def test_workspace_does_not_reuse_an_unrelated_installation(self):
        self.initialize("production", self.settings, 3306)
        with ExitStack() as stack, self.assertRaisesRegex(ValueError, "새 폴더"):
            prepare(self.settings, stack, self.initialize, ports)
        (self.settings / "prism-local.json").write_text('{"installation":"unknown","api":8080,"admin":8070}')
        with ExitStack() as stack, self.assertRaisesRegex(ValueError, "설치 ID"):
            prepare(self.settings, stack, self.initialize, ports)
        self.assertFalse((self.settings / "initialized").exists())

    def test_doctor_reports_old_java_and_unavailable_docker_without_starting_services(self):
        with patch("pathlib.Path.is_file", return_value=True), patch("subprocess.run") as probe:
            probe.return_value = subprocess.CompletedProcess([], 0, "", 'openjdk version "17.0.2"')
            with self.assertRaisesRegex(ValueError, "JDK 21"):
                check_requirements(False)
            probe.side_effect = [subprocess.CompletedProcess([], 0, "", 'openjdk version "21.0.1"'),
                                 subprocess.CompletedProcess([], 0, "v2.30.0", ""),
                                 subprocess.TimeoutExpired("docker", 15)]
            with self.assertRaisesRegex(ValueError, "Docker 데몬"):
                check_requirements(False)
            self.assertTrue(all("up" not in args.args[0] for args in probe.call_args_list))

    def test_observation_summary_keeps_only_known_steps_and_the_first_blocker(self):
        with patch("builtins.print"), patch("builtins.input", side_effect=["", "h secret", "h 2", "h 4", "y", "", "n 3"]):
            records = [observe("repeat"), observe("repeat")]
        result = summarize(records)["repeat"]
        self.assertEqual(result["blockers"], {"복제": 1, "변형 변경": 1})
        self.assertNotIn("secret", str(records))
        self.assertEqual(result["target_seconds"], 180)
        self.assertEqual(result["independent_within_target"], 0)

    def test_observations_keep_assisted_and_stopped_trials_in_the_denominator(self):
        with patch("builtins.input", side_effect=["", "h", "h", "y", "", "y", "", KeyboardInterrupt, "", "n"]), \
                patch("first_use.time.monotonic", side_effect=[0, 1, 3, 30, 40, 940, 950, 960, 970, 980]):
            records = [observe(task) for task in ("install", "install", "install", "demo")]
        self.assertEqual(records[0]["first_help_seconds"], 1)
        results = summarize(records)
        self.assertEqual(results["install"], dict(target_seconds=900, blockers={}, attempts=3, stopped=1, assisted_completions=1,
            independent_completions=1, independent_percent=33.3, independent_median_seconds=900, independent_within_target=1))
        self.assertIsNone(results["demo"]["independent_median_seconds"])
