"""Unit tests for tooling/release/resolve-release-env.sh."""

import os
from pathlib import Path
import re
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
SCRIPT = ROOT / "tooling/release/resolve-release-env.sh"
RELEASE_WORKFLOW = ROOT / ".github/workflows/collieglot-release.yml"


class ResolveReleaseEnvTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.root = Path(self.tmp.name)
        gradle = self.root / "app/build.gradle.kts"
        gradle.parent.mkdir(parents=True)
        gradle.write_text('versionName = if (collieglotProduction) "0.9.0-1" else "0.9.0"\n', encoding="utf-8")

    def tearDown(self):
        self.tmp.cleanup()

    def run_resolve(self, *, input_tag="", github_ref="", github_env=None):
        env = {
            "PATH": os.environ["PATH"],
            "INPUT_RELEASE_TAG": input_tag,
            "GITHUB_REF": github_ref,
        }
        if github_env is not None:
            env["GITHUB_ENV"] = str(github_env)
        return subprocess.run(
            ["bash", str(SCRIPT)],
            cwd=self.root,
            env=env,
            text=True,
            capture_output=True,
        )

    def test_derives_from_gradle_when_input_empty(self):
        github_env = self.root / "github_env"
        res = self.run_resolve(github_ref="refs/heads/master", github_env=github_env)
        self.assertEqual(res.returncode, 0, res.stderr)
        expected = "RELEASE_TAG=collieglot-v0.9.0-1\nAPK_NAME=Collieglot-v0.9.0-1-arm64-v8a.apk\n"
        self.assertEqual(res.stdout, expected)
        self.assertEqual(github_env.read_text(encoding="utf-8"), expected)

    def test_ignores_tag_ref_fallback_and_derives_from_gradle(self):
        res = self.run_resolve(github_ref="refs/tags/collieglot-v9.9.9")
        self.assertEqual(res.returncode, 0, res.stderr)
        self.assertEqual(
            res.stdout,
            "RELEASE_TAG=collieglot-v0.9.0-1\nAPK_NAME=Collieglot-v0.9.0-1-arm64-v8a.apk\n",
        )

    def test_accepts_explicit_input_over_branch_ref(self):
        res = self.run_resolve(input_tag="collieglot-v0.9.0-1", github_ref="refs/heads/master")
        self.assertEqual(res.returncode, 0, res.stderr)
        self.assertIn("RELEASE_TAG=collieglot-v0.9.0-1", res.stdout)

    def test_rejects_malformed_or_mismatched_tags(self):
        for bad in (
            "v0.9.0-1",
            "collieglot-v0.9.0-1; rm -rf /",
            "collieglot-v0.9.0-1/../evil",
            "collieglot-v0.9.0-2",
            "collieglot-v1.0.0",
        ):
            with self.subTest(bad=bad):
                res = self.run_resolve(input_tag=bad)
                self.assertNotEqual(res.returncode, 0)
                self.assertEqual(res.stdout, "")

    def test_release_workflow_queues_pending_runs_serially(self):
        workflow = RELEASE_WORKFLOW.read_text(encoding="utf-8")
        header = workflow.split("\njobs:", 1)[0]
        match = re.search(r"(?ms)^concurrency:\n((?:[ \t]+.*\n|#.*\n|\n)*)", header)
        self.assertIsNotNone(match, "missing top-level concurrency block")
        block = match.group(1)
        self.assertRegex(block, r"(?m)^[ \t]+group:[ \t]+collieglot-release[ \t]*$")
        self.assertRegex(block, r"(?m)^[ \t]+queue:[ \t]+max[ \t]*$")
        self.assertNotRegex(block, r"(?m)^[ \t]+cancel-in-progress:[ \t]+true\b")


if __name__ == "__main__":
    unittest.main()
