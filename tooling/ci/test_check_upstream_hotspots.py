"""Focused tests for check_upstream_hotspots.py."""

from dataclasses import replace
import io
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch

import check_upstream_hotspots as hot
import fork_grader_config as fg_config


def _config_with_fork_base(oid):
    cfg = fg_config.load_config()
    upstream = replace(cfg.upstreams["upstream"], fork_bases=frozenset({oid}))
    return replace(cfg, upstreams={**cfg.upstreams, "upstream": upstream})


class CheckUpstreamHotspotsTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.repo = Path(self.tmp.name)
        self.addCleanup(patch.stopall)
        patch.object(hot, "REPO_DIR", self.repo).start()
        self.git("init", "-b", "master")
        self.git("config", "user.name", "Fixture")
        self.git("config", "user.email", "fixture@example.invalid")
        self.git("config", "commit.gpgsign", "false")
        self.write("app/src/main/Engine.kt", "\n".join(f"line {i}" for i in range(40)) + "\n")
        self.write(".github/workflows/ci.yml", "name: CI\n")
        self.write("app/src/hardened/Provider.kt", "class Provider {}\n")
        self.fork_base = self.commit("initial fork base")

    def git(self, *args):
        return subprocess.check_output(["git", *args], cwd=self.repo, stderr=subprocess.PIPE).decode().strip()

    def write(self, path, content):
        target = self.repo / path
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_text(content)

    def commit(self, message):
        self.git("add", ".")
        self.git("commit", "-m", message)
        return self.git("rev-parse", "HEAD")

    def valid_hotspot_block(self, path):
        return (
            f"Hotspot: {path}\n"
            "Choice: Kept the single hook to isolate fork changes cleanly.\n"
            "Alternative: Splitting into helper classes adds indirection and churn.\n"
            "Compatibility: Preserves upstream defaults and limits future merge pain.\n"
            "Evidence: Verified with targeted unit tests covering both branches.\n"
        )

    def test_latest_upstream_release_falls_back_to_pinned_fork_base(self):
        self.assertEqual(
            hot.latest_upstream_release(self.fork_base, config=_config_with_fork_base(self.fork_base)),
            (self.fork_base, f"fork-base@{self.fork_base[:12]}", set()),
        )
        self.assertEqual(
            hot.latest_upstream_release(self.fork_base, config=_config_with_fork_base("0" * 40)),
            (None, None, set()),
        )

    def test_fork_owned_prefixes_are_excluded_from_hotspot_budgets(self):
        self.write(".github/workflows/ci.yml", "name: Updated CI\n" + "".join(f"# extra {i}\n" for i in range(15)))
        self.write("app/src/hardened/Provider.kt", "\n".join(f"val x{i} = {i}" for i in range(15)) + "\n")
        head = self.commit("edit fork-owned files")
        release, rows = hot.busy_file_edits(
            self.fork_base,
            head,
            days=180,
            min_commits=1,
            max_hunks=1,
            config=_config_with_fork_base(self.fork_base),
        )
        self.assertEqual(release, f"fork-base@{self.fork_base[:12]}")
        self.assertEqual(rows, [])

    def test_compared_paths_requires_four_distinct_substantive_fields(self):
        path = "app/src/main/Engine.kt"
        self.assertEqual(hot.compared_paths(self.valid_hotspot_block(path)), {path})
        self.assertEqual(hot.compared_paths(f"Hotspot: `{path}`\n" + self.valid_hotspot_block(path).split("\n", 1)[1]), {path})

        # Missing one field.
        incomplete = "\n".join(self.valid_hotspot_block(path).splitlines()[:-1])
        self.assertEqual(hot.compared_paths(incomplete), set())

        # Placeholder angle bracket value rejected.
        placeholder = (
            f"Hotspot: {path}\n"
            "Choice: <what you implemented and why it wins overall>\n"
            "Alternative: Splitting into helper classes adds indirection and churn.\n"
            "Compatibility: Preserves upstream defaults and limits future merge pain.\n"
            "Evidence: Verified with targeted unit tests covering both branches.\n"
        )
        self.assertEqual(hot.compared_paths(placeholder), set())

        # Duplicate field values rejected.
        duplicate = (
            f"Hotspot: {path}\n"
            "Choice: Repeated explanation text that is long enough.\n"
            "Alternative: Repeated explanation text that is long enough.\n"
            "Compatibility: Preserves upstream defaults and limits future merge pain.\n"
            "Evidence: Verified with targeted unit tests covering both branches.\n"
        )
        self.assertEqual(hot.compared_paths(duplicate), set())

    def test_check_fails_without_comparison_and_passes_with_valid_hotspot_block(self):
        # Create >3 non-contiguous hunks on a file touched in the fork-base history.
        lines = (self.repo / "app/src/main/Engine.kt").read_text().splitlines()
        for idx in (2, 10, 18, 26, 34):
            lines[idx] = f"changed {idx}"
        self.write("app/src/main/Engine.kt", "\n".join(lines) + "\n")
        head = self.commit("scattered upstream edit")

        cfg = _config_with_fork_base(self.fork_base)
        out = io.StringIO()
        self.assertFalse(hot.check(self.fork_base, head, "", days=180, min_commits=1, max_hunks=3, out=out, config=cfg))
        self.assertIn("FAIL: Busy upstream files", out.getvalue())
        self.assertIn("Hotspot: app/src/main/Engine.kt", out.getvalue())

        out_ok = io.StringIO()
        body = self.valid_hotspot_block("app/src/main/Engine.kt")
        self.assertTrue(hot.check(self.fork_base, head, body, days=180, min_commits=1, max_hunks=3, out=out_ok, config=cfg))
        self.assertIn("PASS: Busy upstream files", out_ok.getvalue())
        self.assertIn("over budget, comparison provided", out_ok.getvalue())


if __name__ == "__main__":
    unittest.main()
