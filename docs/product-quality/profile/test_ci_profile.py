"""Host-only regression checks for the profiling entry point. Never invoke adb."""
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest


class ProfileEntrypointTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory(prefix="quality-profile-test-")
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.scripts = self.root / "script dir"
        self.scripts.mkdir()
        shutil.copyfile(Path(__file__).with_name("run_ci_profile.sh"), self.scripts / "run_ci_profile.sh")
        (self.scripts / "run_profile.sh").write_text(
            '#!/usr/bin/env bash\nprintf "%s\\0" "$@" > "$PROFILE_TEST_ARGS"\n'
            'exit "${PROFILE_TEST_EXIT:-0}"\n')
        (self.scripts / "summarize_profile.py").write_text(
            'import json, os, sys\nfrom pathlib import Path\n'
            'Path(os.environ["PROFILE_TEST_SUMMARY"]).write_text(json.dumps(sys.argv[1:]))\n'
            'sys.exit(int(os.environ.get("PROFILE_TEST_SUMMARY_EXIT", "0")))\n')
        self.env = dict(os.environ, RUNNER_TEMP=str(self.root / "runner temp"),
                        GITHUB_WORKSPACE=str(self.root / "workspace"), FINAL_PROFILE="true",
                        PROFILE_TEST_ARGS=str(self.root / "args"),
                        PROFILE_TEST_SUMMARY=str(self.root / "summary"),
                        PROFILE_TEST_EXIT="0", PROFILE_TEST_SUMMARY_EXIT="0")
        self.output = self.env["GITHUB_WORKSPACE"] + "/quality-profile"
        self.common = [self.env["RUNNER_TEMP"] + "/profile-base",
                       self.env["RUNNER_TEMP"] + "/profile-head", self.output]

    def run_entrypoint(self):
        # One POSIX shell invocation, like the CI emulator action. The script
        # itself is explicitly executed by Bash, not by sh.
        return subprocess.run(["sh", "-c", 'bash "$1"', "sh",
                               str(self.scripts / "run_ci_profile.sh")],
                              env=self.env, capture_output=True, text=True)

    def recorded_args(self):
        return (self.root / "args").read_bytes().decode().split("\0")[:-1]

    def test_final_mode_keeps_empty_control_and_reverses_order(self):
        result = self.run_entrypoint()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.recorded_args(), self.common + ["", "reverse"])
        self.assertEqual(json.loads((self.root / "summary").read_text()), [self.output])

    def test_standard_mode_retains_parent_control(self):
        self.env["FINAL_PROFILE"] = "false"
        result = self.run_entrypoint()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.recorded_args(), self.common + [self.env["RUNNER_TEMP"] + "/profile-control"])
        self.assertEqual(json.loads((self.root / "summary").read_text()), [self.output])

    def test_invalid_mode_refused_before_any_measurement(self):
        self.env["FINAL_PROFILE"] = "invalid"
        self.assertNotEqual(self.run_entrypoint().returncode, 0)
        self.assertFalse((self.root / "args").exists())
        self.assertFalse((self.root / "summary").exists())

    def test_missing_mode_refused_before_any_measurement(self):
        del self.env["FINAL_PROFILE"]
        self.assertNotEqual(self.run_entrypoint().returncode, 0)
        self.assertFalse((self.root / "args").exists())
        self.assertFalse((self.root / "summary").exists())

    def test_failed_measurement_never_generates_success_summary(self):
        self.env["PROFILE_TEST_EXIT"] = "7"
        self.assertEqual(self.run_entrypoint().returncode, 7)
        self.assertFalse((self.root / "summary").exists())

    def test_summary_failure_is_propagated(self):
        self.env["PROFILE_TEST_SUMMARY_EXIT"] = "8"
        self.assertEqual(self.run_entrypoint().returncode, 8)


if __name__ == "__main__":
    unittest.main(verbosity=2)
