"""Focused tests for the Collieglot fork footprint CLI and workflows."""

import contextlib
import importlib.util
import io
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch
from urllib.error import HTTPError


SCRIPT = Path(__file__).with_name("fork_footprint.py")
spec = importlib.util.spec_from_file_location("fork_footprint", SCRIPT)
fp = importlib.util.module_from_spec(spec)
sys.modules[spec.name] = fp
spec.loader.exec_module(fp)
import fork_grader_config as fg_config

CFG = fg_config.load_config()
COMMENT_MARKER = CFG.comment_marker


class ForkFootprintTests(unittest.TestCase):
    @staticmethod
    def manifest_rows(out, parts):
        return [row for name in parts for row in json.loads((out / name).read_text())]

    class Response(io.BytesIO):
        def __init__(self, payload, headers=None):
            super().__init__(json.dumps(payload).encode())
            self.headers = headers or {}

        def __enter__(self):
            return self

        def __exit__(self, *args):
            self.close()

    def github_env(self):
        return patch.dict("os.environ", {"GITHUB_TOKEN": "test", "GITHUB_REPOSITORY": "owner/repo",
                                         "PR_NUMBER": "7"})

    def test_sticky_comment_checks_live_shas_and_updates_only_own_bot_comment(self):
        pr = {"head": {"sha": "head-full-sha"}, "base": {"sha": "base-full-sha"}}
        comments = [
            {"id": 1, "body": f"{COMMENT_MARKER} old", "user": {"type": "Bot", "login": "other[bot]"}},
            {"id": 2, "body": f"{COMMENT_MARKER} old", "user": {"type": "Bot", "login": "github-actions[bot]"}},
        ]
        requests = []

        def open_request(req, timeout):
            requests.append(req)
            if req.get_method() == "GET" and "/pulls/" in req.full_url:
                return self.Response(pr)
            if req.get_method() == "GET":
                return self.Response(comments)
            return self.Response({"id": 2})

        with self.github_env(), patch.object(fp, "urlopen", side_effect=open_request):
            result = fp.sticky_comment("full report", "base-full-sha", "head-full-sha")
        self.assertEqual(result["id"], 2)
        self.assertEqual([req.get_method() for req in requests], ["GET", "GET", "GET", "PATCH"])
        self.assertTrue(requests[-1].full_url.endswith("/issues/comments/2"))

    def test_sticky_comment_rechecks_revisions_immediately_before_write(self):
        current = {"head": {"sha": "head-full-sha"}, "base": {"sha": "base-full-sha"}}
        pull_reads = 0
        requests = []

        def open_request(req, timeout):
            nonlocal pull_reads
            requests.append(req)
            if "/pulls/" in req.full_url:
                pull_reads += 1
                if pull_reads == 2:
                    current["head"]["sha"] = "new-head"
                return self.Response(current)
            return self.Response([])

        with self.github_env(), patch.object(fp, "urlopen", side_effect=open_request):
            self.assertIsNone(fp.sticky_comment("report", "base-full-sha", "head-full-sha"))
        self.assertEqual([req.get_method() for req in requests], ["GET", "GET", "GET"])

    def test_sticky_comment_rejects_repo_and_pr_number_url_injection(self):
        for env, message in (({"GITHUB_REPOSITORY": "owner/repo?x=1"}, "owner/repository"),
                             ({"GITHUB_REPOSITORY": "owner/repo", "PR_NUMBER": "7/comments"}, "positive decimal")):
            values = {"GITHUB_TOKEN": "test", "GITHUB_REPOSITORY": "owner/repo", "PR_NUMBER": "7", **env}
            with patch.dict("os.environ", values):
                with self.assertRaisesRegex(ValueError, message):
                    fp.sticky_comment("body", "base", "head")

    def test_redirect_rejects_destinations_outside_github_api_origin(self):
        req = fp.Request("https://api.github.com/path", headers={"Authorization": "Bearer test"})
        handler = fp.GitHubApiRedirectHandler()
        for destination in ("https://attacker.invalid/collect", "http://api.github.com/path",
                            "https://api.github.com:8443/path", "https://user@api.github.com/path"):
            with self.subTest(destination=destination):
                self.assertIsNone(handler.redirect_request(req, None, 302, "Found", {}, destination))

    def test_redirect_keeps_credentials_for_same_origin(self):
        req = fp.Request("https://api.github.com/path", headers={"Authorization": "Bearer test"})
        redirected = fp.GitHubApiRedirectHandler().redirect_request(
            req, None, 302, "Found", {}, "https://api.github.com/next")
        self.assertEqual(redirected.headers.get("Authorization"), "Bearer test")

    def test_comment_is_bounded_and_paths_render_as_single_safe_code_spans(self):
        rendered = fp.inline_code("`\n<img src=x>" + "x" * 400)
        self.assertNotIn("\n", rendered)
        self.assertIn("<img src=x>", rendered)
        self.assertEqual(fp.inline_code("`path`"), "`` `path` ``")
        self.assertEqual(fp.inline_code("path`"), "`` path` ``")
        content = fp.bounded_comment("line\n" * 100_000)
        self.assertTrue(content.startswith(COMMENT_MARKER + "\n"))
        self.assertLessEqual(len(content.encode("utf-8")), fp.MAX_COMMENT_BYTES)
        self.assertIn("shortened to fit", content)

    def test_workflows_keep_read_only_producer_and_separate_privileged_commenter(self):
        root = SCRIPT.parent.parent.parent
        workflow = (root / ".github/workflows/fork-footprint.yml").read_text()
        consumer = (root / ".github/workflows/fork-footprint-comment.yml").read_text()
        self.assertIn("name: Fork footprint (advisory)", workflow)
        self.assertIn("  pull_request:", workflow)
        self.assertNotIn("pull_request_target", workflow + consumer)
        self.assertNotIn("ref: main", workflow + consumer)
        self.assertIn("permissions:\n  contents: read", workflow)
        self.assertNotIn("pull-requests: write", workflow)
        self.assertIn("repository: ${{ github.event.pull_request.base.repo.full_name }}", workflow)
        self.assertIn("ref: ${{ github.event.pull_request.base.sha }}", workflow)
        self.assertIn("persist-credentials: false", workflow)
        sha_pin_re = re.compile(
            r"^\s*(?:-\s*)?uses:\s+([A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+)@[0-9a-f]{40}(?:\s*(?:#.*)?)?$"
        )

        def pinned_actions(text, filename):
            uses_lines = [line for line in text.splitlines() if re.match(r"^\s*(?:-\s*)?uses:", line)]
            self.assertTrue(uses_lines, f"No uses: lines found in {filename}")
            actions = []
            for line in uses_lines:
                match = sha_pin_re.match(line)
                self.assertIsNotNone(
                    match,
                    f"Action in {filename} must be pinned to a full 40-char hex SHA: {line!r}",
                )
                actions.append(match.group(1))
            return actions

        self.assertEqual(
            sorted(pinned_actions(workflow, "fork-footprint.yml")),
            ["actions/checkout", "actions/setup-python", "actions/upload-artifact"],
        )
        self.assertIn("git -c core.hooksPath=/dev/null -c core.fsmonitor=false fetch --no-tags --no-recurse-submodules", workflow)
        self.assertIn("refs/pull/$PR_NUMBER/head", workflow)
        self.assertIn("types: [opened, synchronize, reopened, ready_for_review, edited]", workflow)
        self.assertIn("github.event.changes.base != null", workflow)
        self.assertIn("tooling/ci/fork_footprint.py pr-report --base", workflow)
        self.assertIn("name: Fork footprint comment", consumer)
        self.assertIn("workflow_run:", consumer)
        self.assertIn("validate-run --event", consumer)
        self.assertIn("report_b64", consumer)
        self.assertIn("tooling/ci/fork_footprint.py post-report", consumer)
        self.assertIn("pull-requests: read", consumer)
        self.assertIn("pull-requests: write", consumer)
        self.assertEqual(consumer.count("persist-credentials: false"), 2)
        self.assertEqual(
            sorted(pinned_actions(consumer, "fork-footprint-comment.yml")),
            ["actions/checkout", "actions/checkout", "actions/download-artifact"],
        )
        privileged = consumer.split("  comment:", 1)[1]
        self.assertNotIn("download-artifact", privileged)
        self.assertNotIn("git fetch", privileged)
        self.assertNotIn("refs/pull/", privileged)
        self.assertIn("ref: ${{ github.event.repository.default_branch }}", privileged)
        self.assertIn(
            """  group: >-
    fork-footprint-report-pr-${{ github.event.pull_request.number }}${{
      (github.run_attempt != '1' || (github.event.action == 'edited' && github.event.changes.base == null))
      && format('-isolated-{0}', github.run_id) || '' }}
  cancel-in-progress: true""",
            workflow,
        )
        self.assertIn("group: fork-footprint-comment-pr-${{ needs.validate.outputs.pr_number }}", consumer)
        self.assertNotIn("concurrency:", consumer.split("jobs:", 1)[0])
        self.assertIn('post-report --repository "$REPORTED_REPOSITORY" --pr "$PR_NUMBER" --base "$BASE_SHA" --head "$HEAD_SHA"', consumer)
        self.assertNotIn("--report-b64", consumer)
        self.assertEqual(consumer.count("group: fork-footprint-comment-pr-"), 1)
        self.assertIn("queue: max", consumer)

    def test_ownership_boundary(self):
        upstream_tree = {
            ".github/workflows/build.yml",
            "fastlane/metadata/android/en-US/short_description.txt",
            "app/build.gradle.kts",
            "app/src/main/java/dev/davidv/translator/MainActivity.kt",
            "app/src/test/java/dev/davidv/translator/SharedTextTest.kt",
            "app/src/androidTest/java/dev/davidv/translator/ExampleInstrumentedTest.kt",
            "build.gradle.kts",
        }
        for path in (
            "app/src/hardened/java/dev/davidv/translator/ipc/ProviderTrust.kt",
            "app/src/androidTestHardened/java/dev/davidv/translator/privacy/HardenedProfileTest.kt",
            "tooling/ci/fork_footprint.py",
            "docs/development/UPSTREAM.md",
            ".agents/skills/verify-collieglot/SKILL.md",
            "fastlane/metadata/android/en-US/short_description.txt",
            ".github/workflows/build.yml",
        ):
            self.assertTrue(fp.is_fork_owned(path), path)
            self.assertFalse(fp.is_upstream_owned(path, upstream_tree), path)
        for path in (
            "app/src/main/java/dev/davidv/translator/MainActivity.kt",
            "app/src/test/java/dev/davidv/translator/SharedTextTest.kt",
            "app/src/androidTest/java/dev/davidv/translator/ExampleInstrumentedTest.kt",
            "app/build.gradle.kts",
            "build.gradle.kts",
        ):
            self.assertFalse(fp.is_fork_owned(path), path)
            self.assertTrue(fp.is_upstream_owned(path, upstream_tree), path)
        # Fork-added files inside upstream dirs are not in the upstream tree.
        self.assertFalse(fp.is_upstream_owned("app/src/test/hardened/java/dev/davidv/translator/ipc/ProviderPolicyTest.kt", upstream_tree))
        self.assertFalse(fp.is_upstream_owned("app/src/main/java/dev/davidv/translator/VerifiedTranslationHook.kt", upstream_tree))

    def test_conflict_paths_preserve_spaces_and_remove_status_suffix(self):
        section = "- app/src/main/java/My Lock Manager.kt (both modified)\n- app/src/main/java/Name (legacy).kt\n- file  (both modified)\n"
        self.assertEqual(fp.conflict_paths(section), {
            "app/src/main/java/My Lock Manager.kt", "app/src/main/java/Name (legacy).kt", "file "})

    def test_added_patch_lines_keep_content_starting_with_double_plus(self):
        patch = "diff --git a/file.kt b/file.kt\n--- a/file.kt\n+++ b/file.kt\n@@ -1 +1,4 @@\n+token\n++cryptoToken\n+++keyMaterial\n+value\u2028diff --git embedded\n"
        self.assertEqual(fp.added_patch_lines(patch), ["token", "+cryptoToken", "++keyMaterial", "value\u2028diff --git embedded"])

    def test_json_parts_bound_ascii_expanded_record_without_dropping_it(self):
        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp)
            pointer, parts = fp.write_json_parts(out, "rows", [{"path": "雪" * 200, "label": "雲" * 200,
                                                                  "count": 1}], 80)
            self.assertTrue((out / pointer).exists())
            for name in parts:
                data = (out / name).read_bytes()
                self.assertLessEqual(len(data), 80)
                json.loads(data)
            rows = [row for name in parts for row in json.loads((out / name).read_text())]
            self.assertEqual(len(rows), 1)
            self.assertEqual(rows[0]["count"], 1)
            self.assertIn("…", rows[0]["path"])
            self.assertIn("…", rows[0]["label"])

    def test_json_record_fitting_terminates_when_ellipsis_cannot_shrink(self):
        with self.assertRaisesRegex(ValueError, "cannot be shortened"):
            fp._fit_json_record({"path": "…"}, 1)

    def test_json_parts_try_compact_json_before_fitting_ascii_expansion(self):
        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp)
            row = {"path": "ascii-" + "x" * 12 + "雪" * 8, "count": 1}
            pointer, parts = fp.write_json_parts(out, "compact", [row], 90)
            written = (out / parts[0]).read_bytes()
            self.assertLessEqual(len(written), 90)
            self.assertEqual(json.loads(written), [row])

    def test_json_parts_keep_pretty_json_when_each_split_part_fits(self):
        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp)
            rows = [{"a": "b"}, {"c": "d"}]
            pointer, parts = fp.write_json_parts(out, "pretty", rows, 25)
            self.assertEqual(len(parts), 2)
            for name, row in zip(parts, rows):
                self.assertEqual((out / name).read_text(), json.dumps([row], indent=2) + "\n")

    def test_json_fitting_reduces_serialized_ascii_bytes_until_tiny_budget_fails(self):
        fitted = fp._fit_json_record({"a": "雪" * 10, "b": "x" * 10}, 40)
        self.assertLessEqual(len(json.dumps([fitted], ensure_ascii=True, separators=(",", ":")).encode("ascii")) + 1, 40)
        with self.assertRaisesRegex(ValueError, "cannot be shortened"):
            fp._fit_json_record({"path": "雪" * 100}, 12)

    def test_post_report_validates_identity_marker_head_and_bound(self):
        base = "b" * 40
        head = "a" * 40
        report = f"{COMMENT_MARKER}\nBase: `{base}` · Head: `{head}`\n"
        encoded = fp.base64.b64encode(report.encode()).decode()
        with patch.dict("os.environ", {"GITHUB_REPOSITORY": "owner/repo", "PR_NUMBER": "7",
                                        "EXPECTED_REPOSITORY": "owner/repo", "EXPECTED_PR_NUMBER": "7",
                                        "EXPECTED_BASE_SHA": base, "EXPECTED_HEAD_SHA": head}), \
                patch.object(fp, "sticky_comment", return_value={"id": 1}) as post:
            self.assertEqual(fp.post_report("owner/repo", "7", base, head, encoded), {"id": 1})
            post.assert_called_once_with(report, base, head, config=CFG)
            with self.assertRaisesRegex(ValueError, "repository, pull request number"):
                fp.post_report("other/repo", "7", base, head, encoded)
            with self.assertRaisesRegex(ValueError, "repository, pull request number"):
                fp.post_report("owner/repo", "8", base, head, encoded)
            with self.assertRaisesRegex(ValueError, "base or head SHA"):
                fp.post_report("owner/repo", "7", base, "c" * 40, encoded)
            with self.assertRaisesRegex(ValueError, "marker"):
                unmarked = f"Base: `{base}` · Head: `{head}`\n"
                fp.post_report("owner/repo", "7", base, head, fp.base64.b64encode(unmarked.encode()).decode())
            with patch.object(fp, "MAX_COMMENT_BYTES", 12):
                with self.assertRaisesRegex(ValueError, "size limit"):
                    fp.post_report("owner/repo", "7", base, head, encoded)

    def test_post_report_reads_encoded_payload_from_environment(self):
        base, head = "b" * 40, "a" * 40
        report = f"{COMMENT_MARKER}\nBase: `{base}` · Head: `{head}`\n"
        encoded = fp.base64.b64encode(report.encode()).decode()
        env = {"GITHUB_REPOSITORY": "owner/repo", "PR_NUMBER": "7", "EXPECTED_REPOSITORY": "owner/repo",
               "EXPECTED_PR_NUMBER": "7", "EXPECTED_BASE_SHA": base, "EXPECTED_HEAD_SHA": head,
               "REPORT_B64": encoded}
        with patch.dict("os.environ", env), patch.object(fp, "sticky_comment", return_value={"id": 1}) as post:
            self.assertEqual(fp.main(["post-report", "--repository", "owner/repo", "--pr", "7",
                                      "--base", base, "--head", head]), 0)
        post.assert_called_once_with(report, base, head, config=CFG)

    def test_workflow_run_fork_fallback_uses_encoded_head_and_validates_live_pr(self):
        sha = "a" * 40; base = "b" * 40; merge = "c" * 40
        run = {"event": "pull_request", "id": 12, "head_sha": sha, "head_branch": "feature/a b",
               "head_repository": {"full_name": "fork-owner/repo"}}
        pr = {"number": 7, "state": "open", "head": {"sha": sha, "repo": {"full_name": "fork-owner/repo"}},
              "base": {"sha": base, "repo": {"full_name": "owner/repo"}}}
        meta = {"run_id": 12, "run_head_sha": sha, "pr_number": 7, "base_sha": base,
                "head_sha": sha, "merge_sha": merge}
        responses = [self.Response([pr]), self.Response(pr)]
        requests = []

        def open_request(req, timeout):
            requests.append(req)
            return responses.pop(0)

        with patch.object(fp, "REPO", Path(".")), patch.object(fp, "urlopen", side_effect=open_request), \
                patch.object(fp, "git", return_value=b"true\n"), \
                patch.object(fp.subprocess, "run") as fetch, \
                patch.object(fp.subprocess, "check_output", side_effect=[merge + "\n", base + " " + sha]):
            result = fp.validate_workflow_run({"workflow_run": run, "pull_requests": []}, meta, "owner/repo", "token")
        self.assertEqual(result, {"pr_number": 7, "base_sha": base, "head_sha": sha})
        self.assertIn("head=fork-owner%3Afeature%2Fa+b", requests[0].full_url)
        self.assertEqual(len(requests), 2)
        fetch.assert_called_once()
        self.assertIn("--unshallow", fetch.call_args.args[0])

        with patch.object(fp, "urlopen", return_value=self.Response([pr])), \
                patch.object(fp.subprocess, "run") as fetch:
            stale = dict(meta, base_sha="d" * 40)
            self.assertIsNone(fp.validate_workflow_run({"workflow_run": run}, stale, "owner/repo", "token"))
            fetch.assert_not_called()

        closed_responses = [self.Response([pr]), self.Response({**pr, "state": "closed"})]
        with patch.object(fp, "REPO", Path(".")), patch.object(fp, "urlopen", side_effect=lambda *a, **k: closed_responses.pop(0)), \
                patch.object(fp, "git", return_value=b"false\n"), \
                patch.object(fp.subprocess, "run"), \
                patch.object(fp.subprocess, "check_output", side_effect=[merge + "\n", base + " " + sha]):
            self.assertIsNone(fp.validate_workflow_run({"workflow_run": run}, meta, "owner/repo", "token"))

    def test_workflow_run_outputs_bounded_base64_report_after_validation(self):
        base, head = "b" * 40, "a" * 40
        report = f"{COMMENT_MARKER}\nBase: `{base}` · Head: `{head}`\n"
        report += "measurement\n" * 6000 + "last file\n"
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            event, meta, output, summary = (root / name for name in ("event.json", "meta.json", "output", "summary"))
            event.write_text("{}")
            meta.write_text("{}")
            env = {"GITHUB_OUTPUT": str(output), "GITHUB_REPOSITORY": "owner/repo",
                   "GITHUB_STEP_SUMMARY": str(summary), "GITHUB_TOKEN": "test"}
            with patch.dict("os.environ", env), \
                    patch.object(fp, "validate_workflow_run", return_value={"pr_number": 7, "base_sha": base,
                                                                              "head_sha": head}), \
                    patch.object(fp, "entanglement", return_value={}), \
                    patch.object(fp, "pr_markdown", return_value=report), \
                    patch.object(fp, "live_pr_revisions_match", return_value=True):
                self.assertEqual(fp.main(["validate-run", "--event", str(event), "--meta", str(meta)]), 0)
            values = dict(line.split("=", 1) for line in output.read_text().splitlines())
            self.assertEqual(values["should_comment"], "true")
            self.assertEqual(values["repository"], "owner/repo")
            self.assertEqual(values["pr_number"], "7")
            posted = fp.base64.b64decode(values["report_b64"]).decode()
            self.assertLessEqual(len(posted.encode()), fp.MAX_COMMENT_BYTES)
            self.assertNotIn("last file", posted)
            self.assertEqual(summary.read_text(), report)

    def test_workflow_run_skips_comment_if_pr_moves_during_report_generation(self):
        base, head = "b" * 40, "a" * 40
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            event, meta, output, summary = (root / name for name in ("event.json", "meta.json", "output", "summary"))
            event.write_text("{}")
            meta.write_text("{}")
            env = {"GITHUB_OUTPUT": str(output), "GITHUB_REPOSITORY": "owner/repo", "GITHUB_TOKEN": "test",
                   "GITHUB_STEP_SUMMARY": str(summary)}
            with patch.dict("os.environ", env), \
                    patch.object(fp, "validate_workflow_run", return_value={"pr_number": 7, "base_sha": base,
                                                                              "head_sha": head}), \
                    patch.object(fp, "entanglement", return_value={}), \
                    patch.object(fp, "pr_markdown", return_value=f"{COMMENT_MARKER}\nBase: `{base}` · Head: `{head}`\n"), \
                    patch.object(fp, "live_pr_revisions_match", return_value=False):
                self.assertEqual(fp.main(["validate-run", "--event", str(event), "--meta", str(meta)]), 0)
            self.assertEqual(output.read_text(), "should_comment=false\n")
            self.assertFalse(summary.exists())

    def test_workflow_run_validation_skips_ambiguous_or_mismatched_pr(self):
        sha = "a" * 40
        base = "b" * 40
        merge = "c" * 40
        run = {"event": "pull_request", "id": 12, "head_sha": sha, "head_branch": "feature",
               "head_repository": {"full_name": "fork/repo"}}
        matching = {"number": 7, "head": {"sha": sha, "repo": {"full_name": "fork/repo"}},
                    "base": {"sha": base, "repo": {"full_name": "owner/repo"}}}
        deleted_repo_pr = {"number": 7, "head": {"sha": sha, "repo": None},
                           "base": {"sha": base, "repo": {"full_name": "owner/repo"}}}
        for prs in ([matching, matching], [dict(matching, number=8)], [deleted_repo_pr], []):
            with patch.object(fp, "urlopen", return_value=self.Response(prs)):
                self.assertIsNone(fp.validate_workflow_run({"workflow_run": run}, {"pr_number": 7},
                                                           "owner/repo", "token"))
        meta = {"run_id": 12, "run_head_sha": sha, "pr_number": 7, "base_sha": base,
                "head_sha": sha, "merge_sha": merge}
        responses = [self.Response([matching]), self.Response(deleted_repo_pr)]
        with patch.object(fp, "REPO", Path(".")), patch.object(fp, "urlopen", side_effect=lambda *a, **k: responses.pop(0)), \
                patch.object(fp, "git", return_value=b"false\n"), \
                patch.object(fp.subprocess, "run"), \
                patch.object(fp.subprocess, "check_output", side_effect=[merge + "\n", base + " " + sha]):
            self.assertIsNone(fp.validate_workflow_run({"workflow_run": run}, meta, "owner/repo", "token"))

    def test_sticky_comment_skips_when_live_pr_shas_changed(self):
        response = self.Response({"head": {"sha": "new-head"}, "base": {"sha": "base-full-sha"}})
        with self.github_env(), patch.object(fp, "urlopen", return_value=response) as open_request:
            self.assertIsNone(fp.sticky_comment("report", "base-full-sha", "head-full-sha"))
        open_request.assert_called_once()

    def test_sticky_comment_rejects_pagination_outside_github_api_origin(self):
        responses = [self.Response({"head": {"sha": "head-full-sha"}, "base": {"sha": "base-full-sha"}}),
                     self.Response([], {"Link": '<https://attacker.invalid/comments?page=2>; rel="next"'})]
        with self.github_env(), patch.object(fp, "urlopen", side_effect=responses) as open_request:
            with self.assertRaisesRegex(ValueError, "left api.github.com"):
                fp.sticky_comment("report", "base-full-sha", "head-full-sha")
        self.assertEqual(open_request.call_count, 2)

    def test_pr_report_writes_full_summary_before_graceful_403(self):
        with tempfile.TemporaryDirectory() as tmp:
            summary = Path(tmp) / "summary.md"
            error = HTTPError("https://api.github.com", 403, "forbidden", {}, None)
            with patch.dict("os.environ", {"GITHUB_STEP_SUMMARY": str(summary)}), \
                    patch.object(fp, "entanglement", return_value={"base": "base-full-sha", "head": "head-full-sha"}), \
                    patch.object(fp, "pr_markdown", return_value="## full report\n"), \
                    patch.object(fp, "sticky_comment", side_effect=error):
                self.assertEqual(fp.main(["pr-report", "--base", "base-full-sha", "--head", "head-full-sha", "--post-comment"]), 0)
            self.assertEqual(summary.read_text(), "## full report\n")

    @patch.object(fp, "target_policy_matches", return_value=True)
    def test_pr_markdown_reports_full_shas(self, matches):
        report = {"base": "base-full-sha", "head": "head-full-sha", "upgrade_merges": [],
                  "upgrade_conflict_recurrence": [], "drift_intersection": [], "feature_collisions": []}
        with patch.object(fp, "baseline_upstreams", return_value={}), patch.object(fp, "paths_between", return_value=[]), \
                patch.object(fp, "suspicious_upstream_trailers", return_value=[]), \
                patch.object(fp, "untrailered_upstream_merges", return_value=[]), \
                patch("check_upstream_hotspots.range_has_upstream_merge", return_value=True), \
                contextlib.redirect_stderr(io.StringIO()):
            body = fp.pr_markdown(report)
        self.assertIn("Base: `base-full-sha` · Head: `head-full-sha`", body)

    @patch.object(fp, "target_policy_matches", return_value=True)
    def test_grader_fault_keeps_the_footprint_report(self, matches):
        import rebase_grade
        report = {"base": "base-full-sha", "head": "head-full-sha", "upgrade_conflict_recurrence": [],
                  "drift_intersection": []}
        for target in ("analyze", "render"):
            real, calls = getattr(rebase_grade, target), []

            def fail_once(*args, **kwargs):
                calls.append(args)
                if len(calls) == 1:
                    raise KeyError("::error::forged\nline")
                return real(*args, **kwargs)

            errors = io.StringIO()
            with self.subTest(target), patch.object(rebase_grade, target, side_effect=fail_once), \
                    patch.object(fp, "baseline_upstreams", return_value={}), \
                    patch.object(fp, "paths_between", return_value=[]), \
                    patch.object(fp, "suspicious_upstream_trailers", return_value=[]), \
                    patch.object(fp, "untrailered_upstream_merges", return_value=[]), \
                    patch("check_upstream_hotspots.range_has_upstream_merge", return_value=True), \
                    contextlib.redirect_stderr(errors):
                body = fp.pr_markdown(report)
            self.assertIn("Rebase burden: ?", body)
            self.assertIn("Upstream merge is exempt from edit limits", body)
            self.assertIn("KeyError", errors.getvalue())
            self.assertFalse(any(line.startswith("::") for line in errors.getvalue().splitlines()))

    @patch.object(fp, "target_policy_matches", return_value=True)
    def test_pr_reports_only_upstream_edits_and_ranks_replacements_first(self, matches):
        import check_upstream_hotspots as busy
        report = {"base": "base", "head": "head", "delta_base": "ancestor",
                  "upgrade_conflict_recurrence": [], "drift_intersection": []}
        edits = {"app/src/main/A.kt": busy.Edit(1, 0, 30, 0, 2), "app/src/main/B.rs": busy.Edit(2, 4, 1, 3, 0)}
        with patch.object(fp, "baseline_upstreams", return_value={"upstream": "ref"}), \
                patch.object(fp, "tree_blobs", return_value=edits), \
                patch.object(fp, "paths_between", return_value=[*edits, "app/src/hardened/Collieglot.kt", ".github/workflows/ci.yml"]), \
                patch.object(fp, "suspicious_upstream_trailers", return_value=[]), \
                patch.object(fp, "untrailered_upstream_merges", return_value=[]), \
                patch.object(busy, "file_edit", side_effect=lambda *args, **kwargs: edits[args[-1]]) as measure, \
                patch.object(busy, "range_has_upstream_merge", return_value=False), \
                patch.object(busy, "busy_file_edits", return_value=("fork-base@210261853a5d", [])):
            body = fp.pr_markdown(report)
        measure.assert_any_call("base", "ancestor", "head", "app/src/main/A.kt", config=CFG)
        measure.assert_any_call("base", "ref", "ancestor", "app/src/main/A.kt", config=CFG)
        measure.assert_any_call("base", "ref", "head", "app/src/main/A.kt", config=CFG)
        self.assertIn("Cumulative difference from Upstream", body)
        self.assertIn("3 hunks, 4 replaced, +31 inserted, -3 deleted, 2 decision lines", body)
        self.assertLess(body.index("B.rs"), body.index("A.kt"))
        self.assertNotIn("Collieglot.kt", body)
        self.assertNotIn(".github/workflows/ci.yml", body)

    def test_cumulative_difference_shrinks_when_upstream_code_is_restored(self):
        import check_upstream_hotspots as busy
        pairs = [(busy.Edit(3, 5, 2, 1, 0), busy.Edit(0, 0, 0, 0, 0)),
                 (busy.Edit(1, 2, 0, 0, 1), busy.Edit(1, 2, 0, 0, 1))]
        self.assertEqual(fp.divergence_summary(pairs),
                         "hunks 4 → 1, replaced 7 → 2, inserted 2 → 0, deleted 1 → 0")

    @patch.object(fp, "target_policy_matches", return_value=True)
    def test_busy_upstream_lines_use_the_required_check_rules(self, matches):
        import check_upstream_hotspots as busy
        rows = [busy.BusyFile("app/Thread.kt", busy.Edit(1, 10, 0, 0, 2), 1, True),
                busy.BusyFile("app/Small.kt", busy.Edit(1, 1, 0, 0, 0), 20, False)]
        with patch.object(busy, "range_has_upstream_merge", return_value=False), \
                patch.object(busy, "busy_file_edits", return_value=("v0.9.0", rows)) as edits:
            lines = fp.busy_upstream_lines("base-sha", "head-sha", {})
        edits.assert_called_once_with("base-sha", "head-sha", edits={}, config=CFG)
        text = "\n".join(lines)
        self.assertIn("1 of 2 checked files over budget", text)
        self.assertIn("`app/Thread.kt` — 1 hunk, 10 replaced", text)
        self.assertIn("conflicted in last upstream merge", text)
        self.assertIn("Hotspot: path/to/file", text)
        self.assertIn("best overall option", text)
        self.assertIn("Alternative:", text)
        self.assertIn("Evidence:", text)
        self.assertLess(text.index("Thread.kt"), text.index("Small.kt"))
        self.assertIn("| `app/Thread.kt` | 1 / 3 | **10 / 9** | — | Replacements, Branching, Prior conflict |", text)
        self.assertNotIn("Scattered edits", text)
        self.assertLess(text.index("Thread.kt"), text.index("### Investigate"))
        self.assertLess(text.index("### Investigate"), text.index("### Verify"))
        self.assertLess(text.index("--base base-sha --head HEAD"), text.index("<details>"))
        self.assertLess(text.index("</details>"), text.index("Hotspot: path/to/file"))
        with patch.object(busy, "range_has_upstream_merge", return_value=True):
            self.assertIn("exempt", fp.busy_upstream_lines("base", "head", {})[0])

    def test_publisher_does_not_prescribe_a_different_target_policy(self):
        import check_upstream_hotspots as busy
        rows = [busy.BusyFile("Busy.kt", busy.Edit(7, 1, 0, 0, 0), 8, False)]
        with patch.object(fp, "ref_text", return_value="Hotspot reason: old policy") as read, \
                patch.object(busy, "range_has_upstream_merge", return_value=False), \
                patch.object(busy, "busy_file_edits", return_value=("v1", rows)):
            body = "\n".join(fp.busy_upstream_lines("target", "head", {}))
        read.assert_called_once_with("target", "tooling/ci/check_upstream_hotspots.py")
        self.assertIn("Advisory only", body)
        self.assertIn("Maintenance checks", body)
        self.assertIn("Busy.kt", body)
        self.assertNotIn("Hotspot:", body)
        self.assertNotIn("--base target", body)

    @patch.object(fp, "target_policy_matches", return_value=True)
    def test_all_flagged_files_precede_instructions_and_survive_before_details(self, matches):
        import check_upstream_hotspots as busy
        rows = [busy.BusyFile(f"app/File{i}.kt", busy.Edit(7, 0, 8, 0, 0), 1, False, 6)
                for i in range(20)]
        pair = (busy.Edit(4, 2, 1, 0, 0), busy.Edit(11, 2, 9, 0, 0))
        revision = f"Base: `{'a'*40}` · Head: `{'b'*40}`"
        with patch.object(busy, "range_has_upstream_merge", return_value=False), \
                patch.object(busy, "busy_file_edits", return_value=("v1", rows)):
            body = "\n".join(fp.busy_upstream_lines("a"*40, "b"*40, {}, {rows[0].path: pair}, [revision]))
        table = body.partition("### Investigate")[0]
        self.assertEqual(table.count("| `app/"), 20)
        self.assertIn("**7 / 6** | 0 / 9 | 4 → 11 | Scattered edits, Existing changes", table)
        with patch.object(fp, "MAX_COMMENT_BYTES", 3000):
            short = fp.bounded_comment(body)
            self.assertLessEqual(len(short.encode()), 3000)
            self.assertIn(revision, short)
            self.assertIn("Actions summary", short)
            self.assertIn("### Verify", short)
            self.assertIn("Hotspot: path/to/file", short)
            self.assertEqual(fp.bounded_comment(short), short)

    @patch.object(fp, "target_policy_matches", return_value=True)
    def test_under_budget_and_unavailable_reports_never_prompt_for_exceptions(self, matches):
        import check_upstream_hotspots as busy
        rows = [busy.BusyFile("file.kt", busy.Edit(1, 1, 0, 0, 0), 9, False)]
        with patch.object(busy, "range_has_upstream_merge", return_value=False), \
                patch.object(busy, "busy_file_edits", side_effect=[("v1", rows), OSError()]):
            clean, unavailable = ("\n".join(fp.busy_upstream_lines("base", "head", {})) for _ in range(2))
        self.assertTrue(clean.startswith("## Within upstream edit limits"))
        self.assertIn("unavailable", unavailable)
        self.assertNotIn("Hotspot:", clean + unavailable)

    def test_domain_assignment_is_stable_and_covers_unknown_paths(self):
        self.assertEqual(fp.domain("app/src/hardened/java/dev/davidv/translator/ipc/ProviderTrust.kt")[0], "D1")
        self.assertEqual(fp.domain("app/src/main/java/dev/davidv/translator/PackInstaller.kt")[0], "D2")
        self.assertEqual(fp.domain("app/src/main/bindings/src/bergamot.rs")[0], "D3")
        self.assertEqual(fp.domain("app/src/main/java/dev/davidv/translator/ProcessTextActivity.kt")[0], "D4")
        self.assertEqual(fp.domain("app/src/main/AndroidManifest.xml")[0], "D5")
        self.assertEqual(fp.domain("tooling/ci/check.py")[0], "D6")

    def test_localized_string_detection_does_not_classify_build_properties(self):
        self.assertTrue(fp.is_string_path("app/src/main/res/values-fr/strings.xml"))
        # Canonical engine unifies is_string_path with paths.localization_regex (includes default strings/plurals).
        self.assertTrue(fp.is_string_path("app/src/main/res/values/strings.xml"))
        self.assertFalse(fp.is_string_path("app/src/main/res/values/colors.xml"))
        self.assertFalse(fp.is_string_path("app/src/main/resources/i18n/messages.properties"))
        self.assertFalse(fp.is_string_path("gradle.properties"))

    def test_chunks_respect_byte_budget_except_single_long_line(self):
        with patch.object(fp, "MAX_PART_BYTES", 10):
            parts = fp.chunks("abc\ndefgh\nijk\n")
            self.assertEqual("".join(parts), "abc\ndefgh\nijk\n")
            self.assertTrue(all(len(part.encode()) <= 10 for part in parts))

    def test_git_diff_never_runs_external_diff_or_textconv(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            with patch.object(fp, "REPO", root):
                def run(*args):
                    subprocess.run(["git", *args], cwd=root, check=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
                run("init", "-q")
                run("config", "user.name", "Test")
                run("config", "user.email", "test@example.invalid")
                run("config", "commit.gpgsign", "false")
                marker = root / "external-called"
                external = root / "external-tool"
                external.write_text(f"#!/bin/sh\ntouch '{marker}'\n")
                external.chmod(0o755)
                run("config", "diff.external", str(external))
                run("config", "diff.unsafe.textconv", str(external))
                (root / ".gitattributes").write_text("*.txt diff=unsafe\n")
                (root / "sample.txt").write_text("first\n")
                run("add", ".")
                run("commit", "-qm", "first")
                first = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=root, text=True).strip()
                (root / "sample.txt").write_text("second\n")
                run("add", ".")
                run("commit", "-qm", "second")
                second = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=root, text=True).strip()
                fp.paths_between(first, second)
                fp.diff_text(first, second)
                self.assertFalse(marker.exists())

    def test_git_path_lists_are_nul_delimited_and_per_file_diffs_are_literal(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            with patch.object(fp, "REPO", root):
                def run(*args):
                    return subprocess.run(["git", *args], cwd=root, check=True, stdout=subprocess.PIPE,
                                          stderr=subprocess.PIPE).stdout.decode().strip()
                run("init", "-q"); run("config", "user.name", "Test"); run("config", "user.email", "test@example.invalid")
                run("config", "commit.gpgsign", "false")
                names = ["line\nbreak.kt", ":(glob)other*.kt"]
                for i, name in enumerate(names):
                    (root / name).write_text(f"before-{i}\n")
                run("add", "."); run("commit", "-qm", "base"); base = run("rev-parse", "HEAD")
                for i, name in enumerate(names):
                    (root / name).write_text(f"after-{i}\n")
                run("add", "."); run("commit", "-qm", "head"); head = run("rev-parse", "HEAD")
                self.assertEqual(fp.paths_between(base, head), sorted(names))
                patch_text = fp.diff_text(base, head, [names[1]])
                self.assertIn("after-1", patch_text)
                self.assertNotIn("after-0", patch_text)

    def test_numstat_and_hunks_handle_quoted_unicode_and_non_utf8_paths(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            with patch.object(fp, "REPO", root):
                def run(*args):
                    return subprocess.run(["git", *args], cwd=root, check=True, stdout=subprocess.PIPE,
                                          stderr=subprocess.PIPE).stdout.decode().strip()
                run("init", "-q"); run("config", "user.name", "Test"); run("config", "user.email", "test@example.invalid")
                run("config", "commit.gpgsign", "false")
                names = ['quote " and 雪.kt', os.fsdecode(b"invalid-\xff.kt"),
                         "space b/ inside b/name.kt", "control-\x07-and-\x08.kt"]
                for i, name in enumerate(names):
                    path = root / name; path.parent.mkdir(parents=True, exist_ok=True)
                    path.write_text(f"before-{i}\n")
                localized = root / "app/src/main/res/values-fr/strings.xml"
                localized.parent.mkdir(parents=True); localized.write_text("<resources/>\n")
                binary = root / "binary.dat"; binary.write_bytes(b"\x00\xffbefore")
                run("add", "."); run("commit", "-qm", "base"); base = run("rev-parse", "HEAD")
                for i, name in enumerate(names):
                    (root / name).write_text(f"after-{i}\n")
                localized.write_text("<resources>texte</resources>\n")
                binary.write_bytes(b"\x00\xfeafter")
                run("add", "."); run("commit", "-qm", "head"); head = run("rev-parse", "HEAD")
                stat = fp.diff_numstat(base, head)
                for name in names:
                    self.assertEqual(stat[name], (1, 1))
                self.assertEqual(stat["app/src/main/res/values-fr/strings.xml"], (1, 1))
                self.assertEqual(stat["binary.dat"], (0, 0))
                count, path_counts, spans = fp.diff_hunk_metadata(base, head, names)
                self.assertEqual(count, 4)
                self.assertEqual(path_counts, {name: 1 for name in names})
                self.assertEqual(set(spans), set(names))
                literal = "literal-\\xff.kt"
                raw_byte = os.fsdecode(b"raw-\xff.kt")
                safe = fp.json_safe({literal: literal, raw_byte: raw_byte})
                self.assertEqual(len(safe), 2)
                self.assertEqual(safe["literal-\\\\xff.kt"], "literal-\\\\xff.kt")
                self.assertEqual(safe[r"raw-\xff.kt"], r"raw-\xff.kt")
                self.assertIn(r"invalid-\xff.kt", fp.inline_code(names[1]))

    def test_tree_diff_respects_diff_attributes_and_attr_source_refs(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            with patch.object(fp, "REPO", root):
                def run(*args):
                    return subprocess.run(["git", *args], cwd=root, check=True, stdout=subprocess.PIPE,
                                          stderr=subprocess.PIPE).stdout
                run("init", "-q"); run("config", "user.name", "Test"); run("config", "user.email", "test@example.invalid")
                run("config", "commit.gpgsign", "false")
                (root / ".gitattributes").write_text("sample.txt diff\n")
                (root / "sample.txt").write_text("before\n")
                run("add", "."); run("commit", "-qm", "text diff enabled")
                base = run("rev-parse", "HEAD").decode().strip()
                (root / ".gitattributes").write_text("sample.txt -diff\n")
                (root / "sample.txt").write_text("after\n")
                run("add", "."); run("commit", "-qm", "text diff disabled")
                head = run("rev-parse", "HEAD").decode().strip()
                count, path_counts, spans = fp.diff_hunk_metadata(base, head, ["sample.txt"], attr_source=base)
                self.assertEqual(count, 1)
                self.assertEqual(path_counts, {"sample.txt": 1})
                self.assertEqual(spans["sample.txt"][0]["old_count"], 1)
                self.assertEqual(fp.diff_numstat(base, head, attr_source=base)["sample.txt"], (1, 1))
                self.assertIn("-before", fp.diff_text(base, head, ["sample.txt"], attr_source=base))
                default_count, _, _ = fp.diff_hunk_metadata(base, head, ["sample.txt"])
                self.assertEqual(default_count, 0)

    def test_hunks_for_file_replaced_by_directory_count_exact_paths(self):
        import check_upstream_hotspots as busy
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            with patch.object(fp, "REPO", root), patch.object(busy, "REPO_DIR", root):
                def run(*args):
                    return subprocess.run(["git", *args], cwd=root, check=True, stdout=subprocess.PIPE,
                                          stderr=subprocess.PIPE).stdout.decode().strip()
                run("init", "-q"); run("config", "user.name", "Test"); run("config", "user.email", "test@example.invalid")
                run("config", "commit.gpgsign", "false")
                (root / "node").write_text("old file\n")
                run("add", "."); run("commit", "-qm", "base"); base = run("rev-parse", "HEAD")
                (root / "node").unlink()
                (root / "node").mkdir()
                (root / "node/child.kt").write_text("new child\n")
                run("add", "-A"); run("commit", "-qm", "head"); head = run("rev-parse", "HEAD")
                self.assertEqual(busy.file_edit(base, base, head, "node"), busy.Edit(1, 0, 0, 1, 0))
                count, path_counts, spans = fp.diff_hunk_metadata(base, head, ["node", "node/child.kt"])
                self.assertEqual(count, 2)
                self.assertEqual(path_counts, {"node": 1, "node/child.kt": 1})
                self.assertEqual(spans["node"][0]["old_count"], 1)
                self.assertEqual(spans["node"][0]["new_count"], 0)

    def test_provenance_uses_upstream_contents_and_merge_evidence(self):
        head = {"local.kt": b"local", "upstream.kt": b"upstream", "edited.kt": b"collieglot", "seam.kt": b"resolution"}
        trees = {"upstream": {"upstream.kt": b"upstream", "edited.kt": b"old", "seam.kt": b"upstream"}}
        self.assertEqual(fp.provenance("local.kt", head, trees), "collieglot-original")
        self.assertEqual(fp.provenance("upstream.kt", head, trees), "upstream-inherited")
        self.assertEqual(fp.provenance("edited.kt", head, trees), "collieglot-modified")
        self.assertEqual(fp.provenance("seam.kt", head, trees, {"seam.kt": {b"resolution"}}), "upgrade-seam")

    def test_pr_delta_uses_merge_base_and_feature_catalog_uses_trusted_base(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            with patch.object(fp, "REPO", root):
                def run(*args):
                    return subprocess.run(["git", *args], cwd=root, check=True, stdout=subprocess.PIPE,
                                          stderr=subprocess.PIPE).stdout.decode().strip()
                run("init", "-q"); run("config", "user.name", "Test"); run("config", "user.email", "test@example.invalid")
                run("config", "commit.gpgsign", "false")
                source = root / "app/src/main/java/Feature.kt"; source.parent.mkdir(parents=True)
                source.write_text("class Feature { val original = true }\n")
                catalog = root / "tooling/features.toml"; catalog.parent.mkdir(parents=True)
                catalog.write_text('[features.one]\npaths=["app/**"]\n[features.two]\npaths=["app/**"]\n')
                run("add", "."); run("commit", "-qm", "common"); common = run("rev-parse", "HEAD")
                run("checkout", "-qb", "target")
                (root / "target-only.kt").write_text("target\n"); run("add", "."); run("commit", "-qm", "target advance")
                base = run("rev-parse", "HEAD")
                run("checkout", "-q", common); run("checkout", "-qb", "pr")
                source.write_text("class Feature { val changed = true }\n")
                catalog.write_text('[features.one]\npaths=["app/**"]\n[features.two]\npaths=["app/**"]\n[features.three]\npaths=["app/**"]\n')
                run("add", "."); run("commit", "-qm", "PR change"); head = run("rev-parse", "HEAD")
                standalone = fp.entanglement(base, head)
                pr = fp.entanglement(base, head, history_ref=base)
                self.assertEqual(pr["base"], base)
                self.assertEqual(pr["delta_base"], common)
                self.assertEqual(pr["added_code_to_localized_string_ratio"]["code"], 3)
                self.assertEqual(standalone["feature_collisions"][0]["layers"], ["one", "three", "two"])
                self.assertEqual(pr["feature_collisions"], [])

    def test_dossier_discovers_upstream_merge_and_security_lead_from_ref(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            with patch.object(fp, "REPO", root):
                def run(*args):
                    return subprocess.run(["git", *args], cwd=root, check=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE).stdout.decode().strip()
                run("init", "-q"); run("config", "user.name", "Test"); run("config", "user.email", "test@example.invalid"); run("config", "commit.gpgsign", "false")
                (root / "base.kt").write_text("base\n"); run("add", "."); run("commit", "-qm", "base")
                run("branch", "upstream")
                run("checkout", "-q", "upstream")
                target = root / "app/src/main/java/ipc/TrustManager.kt"
                target.parent.mkdir(parents=True)
                target.write_text("class TrustManager { val trust = true }\n")
                native_file = root / "app/src/main/bindings/src/bergamot.rs"
                native_file.parent.mkdir(parents=True)
                native_file.write_text("pub fn translate() {}\n")
                run("add", "."); run("commit", "-qm", "upstream trust change")
                upstream_sha = run("rev-parse", "HEAD")
                run("checkout", "-q", "-")
                (root / "app/src/hardened/java/Collieglot.kt").parent.mkdir(parents=True)
                (root / "app/src/hardened/java/Collieglot.kt").write_text("class Collieglot\n")
                run("add", "."); run("commit", "-qm", "collieglot change")
                run("merge", "--no-ff", "upstream", "-m", "Upstream update", "-m", "Layer: upgrade\nUpstream: DavidVentura/offline-translator v0.9.0")
                head = run("rev-parse", "HEAD")
                report = fp.dossiers(head, root / "dossier")
                self.assertEqual(report["upstream_merges"][0]["upstream_parent"], upstream_sha)
                self.assertEqual(report["security_leads"], 1)
                all_rows = [row for d in report["domains"].values()
                            for row in self.manifest_rows(root / "dossier", d["manifest_parts"])]
                self.assertFalse(any(row["path"] == "app/src/main/bindings/src/bergamot.rs" for row in all_rows))
                self.assertFalse(any(row["path"] == "app/src/main/java/ipc/TrustManager.kt" for row in all_rows))
                self.assertTrue(any(row["path"] == "app/src/hardened/java/Collieglot.kt" and row["provenance"] == "collieglot-original" for row in all_rows))


if __name__ == "__main__":
    unittest.main()
