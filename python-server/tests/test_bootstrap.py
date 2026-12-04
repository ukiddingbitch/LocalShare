"""Portable dependency lifecycle tests using tiny synthetic installation payloads."""
import hashlib
import json
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import types
import unittest
from unittest import mock

from scripts import launch


LOCK = "samplepkg==1.0 " + "\\" + "\n    --hash=sha256:" + "0" * 64 + "\n"


class DependencyLifecycleTests(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.parent = Path(self.temporary.name)
        self.root = self.parent / "Local Share žluťoučký"
        self.root.mkdir()
        (self.root / "requirements.lock.txt").write_text(LOCK, encoding="utf-8")
        self.installs = []
        self.probe = mock.patch.object(launch, "probe_dependencies", return_value=True)
        self.probe.start()
        self.addCleanup(self.probe.stop)

    def install(self, root, target):
        self.assertEqual(root, self.root)
        self.installs.append(target)
        package = target / "samplepkg"
        package.mkdir(parents=True)
        (package / "__init__.py").write_text("VERSION = '1.0'\n", encoding="utf-8")
        metadata = target / "samplepkg-1.0.dist-info"
        metadata.mkdir()
        (metadata / "METADATA").write_text(
            "Metadata-Version: 2.1\nName: samplepkg\nVersion: 1.0\n", encoding="utf-8"
        )

    def prepare(self):
        return launch.ensure_dependencies(self.root, installer=self.install)

    def state(self):
        return json.loads((self.root / ".deps/state.json").read_text(encoding="utf-8"))

    def write_state(self, state):
        (self.root / ".deps/state.json").write_text(json.dumps(state), encoding="utf-8")

    def test_first_prepare_ignores_broken_venv_and_reuses_without_installing(self):
        stale = self.root / ".venv"
        stale.mkdir()
        old_config = stale / "pyvenv.cfg"
        old_config.write_text("home = missing-interpreter\n", encoding="utf-8")
        first = self.prepare()
        self.assertTrue(first.is_relative_to(self.root / ".deps"))
        self.assertEqual((first / "samplepkg/__init__.py").read_text(), "VERSION = '1.0'\n")
        self.assertEqual(self.prepare(), first)
        self.assertEqual(len(self.installs), 1)
        self.assertEqual(old_config.read_text(), "home = missing-interpreter\n")

    def test_missing_and_modified_payloads_are_replaced_without_mutating_old_generation(self):
        first = self.prepare()
        package = first / "samplepkg/__init__.py"
        package.write_text("damaged\n", encoding="utf-8")
        second = self.prepare()
        self.assertNotEqual(second, first)
        self.assertEqual(package.read_text(), "damaged\n")
        (second / "samplepkg/__init__.py").unlink()
        third = self.prepare()
        self.assertNotEqual(third, second)
        self.assertEqual(len(self.installs), 3)
        self.assertTrue((third / "samplepkg/__init__.py").is_file())

    def test_missing_state_and_invalid_manifest_are_not_accepted(self):
        self.prepare()
        (self.root / ".deps/state.json").unlink()
        self.prepare()
        state = self.state()
        state["files"] = {"samplepkg/__init__.py": "f" * 64}
        self.write_state(state)
        ready = self.prepare()
        self.assertEqual(len(self.installs), 3)
        self.assertEqual((ready / "samplepkg/__init__.py").read_text(), "VERSION = '1.0'\n")

    def test_lock_hash_change_rebuilds_even_when_package_versions_match(self):
        first = self.prepare()
        with (self.root / "requirements.lock.txt").open("a", encoding="utf-8") as file:
            file.write("# A revised reviewed dependency lock\n")
        second = self.prepare()
        self.assertNotEqual(first, second)
        self.assertEqual(len(self.installs), 2)

    def test_architecture_and_python_abi_fingerprint_change_requires_new_generation(self):
        first = self.prepare()
        original = launch.environment_fingerprint((self.root / "requirements.lock.txt").read_bytes())
        changed = dict(original, bits=32 if original["bits"] == 64 else 64,
                       soabi="different-test-abi", python="3.99.0-test")
        with mock.patch.object(launch, "environment_fingerprint", return_value=changed):
            second = self.prepare()
        self.assertNotEqual(first, second)
        self.assertEqual(self.state()["fingerprint"], changed)

    def test_failed_install_cannot_publish_partial_payload_or_replace_ready_state(self):
        first = self.prepare()
        prior = (self.root / ".deps/state.json").read_bytes()
        (self.root / "requirements.lock.txt").write_text(LOCK + "# changed\n", encoding="utf-8")

        def interrupted(root, target):
            (target / "partial.py").write_text("incomplete\n", encoding="utf-8")
            raise OSError("synthetic interrupted installation")

        with self.assertRaises(launch.LaunchError):
            launch.ensure_dependencies(self.root, installer=interrupted)
        self.assertEqual((self.root / ".deps/state.json").read_bytes(), prior)
        self.assertTrue((first / "samplepkg/__init__.py").is_file())
        self.assertFalse(list((self.root / ".deps").rglob("partial.py")))
        self.assertNotEqual(self.prepare(), first)

    def test_first_install_failure_leaves_no_active_state(self):
        def interrupted(root, target):
            (target / "partial.py").write_text("incomplete\n", encoding="utf-8")
            raise OSError("synthetic interrupted installation")

        with self.assertRaises(launch.LaunchError):
            launch.ensure_dependencies(self.root, installer=interrupted)
        self.assertFalse((self.root / ".deps/state.json").exists())
        self.assertFalse(list((self.root / ".deps").rglob("partial.py")))
        self.assertTrue(self.prepare().is_dir())

    def test_failed_import_probe_never_commits_a_generation(self):
        with mock.patch.object(launch, "probe_dependencies", return_value=False):
            with self.assertRaises(launch.LaunchError):
                self.prepare()
        self.assertFalse((self.root / ".deps/state.json").exists())

    def test_import_failure_on_reuse_regenerates_dependencies(self):
        first = self.prepare()
        with mock.patch.object(launch, "probe_dependencies", side_effect=[False, True]):
            second = self.prepare()
        self.assertNotEqual(first, second)
        self.assertEqual(len(self.installs), 2)

    def test_keyboard_interrupt_cleans_partial_install_without_active_state(self):
        def interrupted(root, target):
            (target / "partial.py").write_text("incomplete\n", encoding="utf-8")
            raise KeyboardInterrupt()

        with self.assertRaises(KeyboardInterrupt):
            launch.ensure_dependencies(self.root, installer=interrupted)
        self.assertFalse((self.root / ".deps/state.json").exists())
        self.assertFalse(list((self.root / ".deps").rglob("partial.py")))
        self.assertTrue(self.prepare().is_dir())

    def test_move_and_foreign_working_directory_do_not_require_reinstallation(self):
        first = self.prepare()
        destination = self.parent / "Moved project číselný" / "LocalShare"
        destination.parent.mkdir()
        shutil.move(self.root, destination)
        self.root = destination
        with mock.patch.object(Path, "cwd", return_value=self.parent):
            second = self.prepare()
        self.assertEqual(first.name, second.name)
        self.assertEqual(len(self.installs), 1)
        self.assertTrue((second / "samplepkg/__init__.py").is_file())

    def test_fingerprint_covers_runtime_and_lock_without_project_absolute_paths(self):
        value = launch.environment_fingerprint(LOCK.encode())
        for key in ("python", "cache_tag", "soabi", "platform", "machine", "bits", "libc", "lock_sha256", "schema"):
            self.assertIn(key, value)
        self.assertEqual(value["lock_sha256"], hashlib.sha256(LOCK.encode()).hexdigest())
        self.assertIn(value["bits"], (32, 64))
        self.assertNotIn(str(self.root), json.dumps(value))

    def test_lock_parser_normalizes_distribution_names(self):
        lock = self.root / "requirements.lock.txt"
        lock.write_text("Sample_Pkg==1.2.3 " + "\\" + "\n    --hash=sha256:" + "a" * 64 + "\n", encoding="utf-8")
        self.assertEqual(launch.parse_requirements(lock), {"sample-pkg": "1.2.3"})


class PreloadedDependencyTests(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name) / "Local Share žluťoučký"
        self.root.mkdir()
        self.target = self.root / ".deps/gen-test"
        self.target.mkdir(parents=True)
        (self.root / "requirements.lock.txt").write_text(LOCK, encoding="utf-8")

    def test_preloaded_aiohttp_outside_candidate_is_rejected_without_path_mutation(self):
        lock = LOCK.replace("samplepkg==1.0", "aiohttp==3.14.5")
        (self.root / "requirements.lock.txt").write_text(lock, encoding="utf-8")
        outside = self.root / "unrelated-site-packages/aiohttp/__init__.py"
        outside.parent.mkdir(parents=True)
        outside.write_text("# Synthetic external import origin\n", encoding="utf-8")
        fake = types.SimpleNamespace(__file__=str(outside))
        prior_path = list(sys.path)
        with mock.patch.object(launch, "ROOT", self.root), mock.patch.dict(sys.modules, {"aiohttp": fake}):
            with self.assertRaisesRegex(launch.LaunchError, "preloaded outside .deps"):
                launch.activate_dependencies(self.target)
            self.assertIs(sys.modules["aiohttp"], fake)
            self.assertEqual(sys.path, prior_path)

    def test_preloaded_package_inside_candidate_is_accepted(self):
        inside = self.target / "samplepkg/__init__.py"
        inside.parent.mkdir()
        inside.write_text("# Synthetic prepared import origin\n", encoding="utf-8")
        fake = types.SimpleNamespace(__file__=str(inside))
        # Restore both process-wide settings after checking the successful path.
        with mock.patch.object(launch, "ROOT", self.root), mock.patch.dict(sys.modules, {"samplepkg": fake}), mock.patch.object(sys, "path", list(sys.path)), mock.patch.object(sys, "dont_write_bytecode", sys.dont_write_bytecode):
            launch.activate_dependencies(self.target)
            self.assertEqual(sys.path[:2], [str(self.root), str(self.target.resolve())])
            self.assertTrue(sys.dont_write_bytecode)
            self.assertIs(sys.modules["samplepkg"], fake)

    def test_preloaded_attr_alias_outside_candidate_is_rejected(self):
        lock = LOCK.replace("samplepkg==1.0", "attrs==26.1.0")
        (self.root / "requirements.lock.txt").write_text(lock, encoding="utf-8")
        outside = self.root / "unrelated-site-packages/attr/__init__.py"
        outside.parent.mkdir(parents=True)
        outside.write_text("# Synthetic external alias import origin\n", encoding="utf-8")
        fake = types.SimpleNamespace(__file__=str(outside))
        with mock.patch.object(launch, "ROOT", self.root), mock.patch.dict(sys.modules, {"attr": fake}):
            with self.assertRaisesRegex(launch.LaunchError, "preloaded outside .deps"):
                launch.activate_dependencies(self.target)
            self.assertIs(sys.modules["attr"], fake)


class InstallerCommandTests(unittest.TestCase):
    """Assert preparation policy without executing pip or downloading anything."""

    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name) / "Local Share žluťoučký"
        self.root.mkdir()
        (self.root / "requirements.lock.txt").write_text(LOCK, encoding="utf-8")
        self.target = self.root / ".deps/install-test"
        self.target.mkdir(parents=True)
        self.success = subprocess.CompletedProcess([], 0, stdout="", stderr="")

    def assert_isolated_install(self, command):
        self.assertEqual(command[:5], [sys.executable, "-I", "-m", "pip", "--isolated"])
        for flag in ("--target", "--require-hashes", "--only-binary=:all:", "--ignore-installed", "--no-user"):
            self.assertIn(flag, command)
        self.assertEqual(command[command.index("--target") + 1], str(self.target))
        self.assertNotIn("--break-system-packages", command)
        self.assertFalse(any(".venv" in argument for argument in command[1:]))

    def windows_312(self):
        return mock.patch.multiple(launch.sys, platform="win32", version_info=(3, 12, 0))

    def test_old_python_has_specific_upgrade_error(self):
        with mock.patch.object(launch.sys, "version_info", (3, 10, 99)):
            with self.assertRaisesRegex(launch.LaunchError, "Python 3.11 or newer"):
                launch.check_runtime()

    def test_missing_pip_has_windows_repair_instructions(self):
        failure = subprocess.CompletedProcess([], 1, stdout=b"", stderr=b"No module named pip")
        with mock.patch.object(launch.subprocess, "run", return_value=failure), mock.patch.object(launch.os, "name", "nt"):
            with self.assertRaisesRegex(launch.LaunchError, "ensurepip --upgrade"):
                launch.install_dependencies(self.root, self.target)

    def test_missing_pip_has_debian_package_instructions(self):
        failure = subprocess.CompletedProcess([], 1, stdout=b"", stderr=b"No module named pip")
        with mock.patch.object(launch.subprocess, "run", return_value=failure), mock.patch.object(launch.os, "name", "posix"):
            with self.assertRaisesRegex(launch.LaunchError, "sudo apt install python3-pip"):
                launch.install_dependencies(self.root, self.target)

    def test_non_312_environment_uses_hash_checked_online_target_install(self):
        with mock.patch.object(launch.subprocess, "run", return_value=self.success) as run, mock.patch.object(launch.sys, "version_info", (3, 11, 0)):
            launch.install_dependencies(self.root, self.target)
        command = run.call_args_list[-1].args[0]
        self.assert_isolated_install(command)
        self.assertEqual(command[command.index("--index-url") + 1], "https://pypi.org/simple")
        self.assertNotIn("--no-index", command)

    def test_compatible_offline_wheel_hash_mismatch_fails_before_install(self):
        wheels = self.root / "wheelhouse/windows-cp312-amd64"
        wheels.mkdir(parents=True)
        (wheels / "samplepkg-1.0-cp312-cp312-win_amd64.whl").write_bytes(b"corrupt synthetic wheel")
        with self.windows_312(), mock.patch.object(launch.struct, "calcsize", return_value=8), mock.patch.object(launch.sysconfig, "get_platform", return_value="win-amd64"), mock.patch.object(launch.subprocess, "run", return_value=self.success) as run:
            with self.assertRaisesRegex(launch.LaunchError, "SHA-256 verification"):
                launch.install_dependencies(self.root, self.target)
        self.assertEqual(run.call_count, 1, "Only pip availability may be checked before rejecting the damaged wheel")

    def test_matching_offline_manifest_uses_no_index_and_retains_hash_enforcement(self):
        wheels = self.root / "wheelhouse/windows-cp312-amd64"
        wheels.mkdir(parents=True)
        # This is a command-policy fixture, not a real wheel/install compatibility test.
        data = b"synthetic command-policy wheel"
        (wheels / "samplepkg-1.0-cp312-cp312-win_amd64.whl").write_bytes(data)
        digest = hashlib.sha256(data).hexdigest()
        (self.root / "requirements.lock.txt").write_text(LOCK.replace("0" * 64, digest), encoding="utf-8")
        with self.windows_312(), mock.patch.object(launch.struct, "calcsize", return_value=8), mock.patch.object(launch.sysconfig, "get_platform", return_value="win-amd64"), mock.patch.object(launch.subprocess, "run", return_value=self.success) as run:
            launch.install_dependencies(self.root, self.target)
        command = run.call_args_list[-1].args[0]
        self.assert_isolated_install(command)
        self.assertIn("--no-index", command)
        self.assertNotIn("--index-url", command)
        self.assertEqual(command[command.index("--find-links") + 1], str(wheels))


if __name__ == "__main__":
    unittest.main()
