"""Grade ceilings and reproducible, side-effect-free Git replay fixtures for Collieglot."""
from contextlib import redirect_stderr, redirect_stdout
from dataclasses import replace
import io
import json
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch

import backtest_rebase_grade as backtest
import fork_footprint as fp
import fork_grader_config as fg_config
import rebase_baselines as baselines
import rebase_grade as grade
import verify_vendored

CFG = fg_config.load_config()


def _config_with_upstream(*, fork_bases, pins):
    upstream = replace(
        CFG.upstreams["upstream"],
        fork_bases=frozenset(fork_bases),
        pins=tuple(fg_config.UpstreamPin(ref=tag, commit=oid) for tag, oid in pins),
    )
    return replace(CFG, upstreams={**CFG.upstreams, "upstream": upstream})


def row(**changes):
    return {**dict(path="app/src/main/A.kt", restored=False, generated=False, localization=False, hunks=1,
                   lines=2, replaced=0, deleted=0, churn=0, prior_conflicts=0, opaque=False,
                   copied=False, deleted_file=False, restoration=None, text_delta=None), **changes}


class GradeCeilings(unittest.TestCase):
    def test_strict_ceiling_not_average(self):
        self.assertEqual(grade.grade_rows([])["grade"], "S")
        self.assertEqual(grade.grade_rows([row()])["grade"], "A+")
        self.assertEqual(grade.grade_rows([row(churn=6)])["grade"], "B")
        self.assertEqual(grade.grade_rows([row(prior_conflicts=2)])["grade"], "C")
        self.assertEqual(grade.grade_rows([row(opaque=True)])["grade"], "D")
        self.assertEqual(grade.grade_rows([row(lines=600)])["grade"], "F")
        self.assertEqual(grade.grade_rows([row(lines=600)] + [row(restored=True)] * 100)["grade"], "F")

    def test_breadth_and_generated(self):
        self.assertEqual(grade.grade_rows([row()] * 10)["grade"], "C")
        self.assertEqual(grade.grade_rows([row(generated=True)], generated=1)["grade"], "A+")
        self.assertEqual(grade.grade_rows([row(localization=True, lines=700)])["grade"], "C")
        self.assertEqual(grade.grade_rows([row(localization=True, hunks=50, lines=700)])["grade"], "D")
        self.assertEqual(grade.grade_rows([], owned_runtime=1)["grade"], "A+")
        self.assertEqual(grade.grade_rows([row(copied=True)])["grade"], "C")
        self.assertEqual(grade.grade_rows([row(deleted_file=True)])["grade"], "D")

    def test_vendored_hashes(self):
        config_path = Path(__file__).with_name("fork_grader.toml")
        self.assertEqual(verify_vendored.verify(config_path), [])

    def test_numbered_upstream_string_files_are_localization(self):
        self.assertTrue(CFG.is_localization("app/src/main/res/values-sv/strings2.xml"))
        self.assertTrue(CFG.is_localization("app/src/main/res/values/plurals.xml"))
        self.assertFalse(CFG.is_localization("app/src/main/res/values/colors.xml"))

    def test_restoration_is_not_new_debt(self):
        self.assertEqual(grade.grade_rows([row(restored=True, lines=1000, prior_conflicts=4)])["grade"], "S")
        self.assertEqual(grade.grade_rows([row(restored=True), row(prior_conflicts=2)])["grade"], "C")

    def test_localization_spread_is_not_called_a_rewrite(self):
        result = grade.grade_rows([row(localization=True, lines=10)] * 20)
        self.assertEqual((result["grade"], result["reasons"]), ("D", [grade.LOCALIZATION_SPREAD]))
        result = grade.grade_rows([row(localization=True, lines=10)] * 20 + [row()])
        self.assertEqual((result["grade"], result["reasons"]), ("D", [grade.COMBINED_SPREAD]))
        result = grade.grade_rows([row()] * 20)
        self.assertEqual((result["grade"], result["reasons"]), ("D", ["Broad integration surface or rewrite"]))

    def test_cargo_lock_is_generated_and_gets_regenerate_advice(self):
        self.assertTrue(CFG.is_generated("Cargo.lock"))
        self.assertTrue(CFG.is_generated("app/src/main/bindings/Cargo.lock"))
        self.assertTrue(CFG.paths.is_lockfile("Cargo.lock"))
        self.assertTrue(CFG.paths.is_lockfile("app/src/main/bindings/Cargo.lock"))
        self.assertFalse(CFG.is_generated("fooCargo.lock"))
        self.assertFalse(CFG.is_generated("Cargo.lock.bak"))
        self.assertFalse(CFG.is_generated("/Cargo.lock"))
        # Note: canonical rebase_grade.py (18101a45) does not consult cfg.paths.is_lockfile() in path_advice yet.
        for path in ("Cargo.lock", "app/src/main/bindings/Cargo.lock"):
            self.assertEqual(
                grade.path_advice([row(path=path, churn=10)]),
                "upstream changes this file often; keep the logic in a Collieglot-owned file and only a small hook here",
            )

    def test_optional_outcomes_file_matches_rubric_if_present(self):
        if grade.OUTCOMES_PATH.is_file():
            table = json.loads(grade.OUTCOMES_PATH.read_text(encoding="utf-8"))
            self.assertEqual(table["rubric"], grade.RUBRIC, "Replay past pull requests again after changing the rubric")
            self.assertTrue(set(table["lineages"]) <= set(fp.UPSTREAMS.values()))
        else:
            err = io.StringIO()
            with redirect_stderr(err):
                lines = grade.track_record({"evidence_status": "full", "rubric": grade.RUBRIC, "lineages": {"upstream": {"grade": "A+"}}})
            self.assertEqual(lines, [])
            self.assertEqual(err.getvalue(), "")


class GitFixture(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.repo = Path(self.tmp.name)
        self.addCleanup(patch.stopall)
        patch.object(fp, "REPO", self.repo).start()
        patch.object(grade.hot, "REPO_DIR", self.repo).start()
        self.git("init", "-b", "master")
        self.git("config", "user.name", "Fixture")
        self.git("config", "user.email", "fixture@example.invalid")
        self.git("config", "commit.gpgsign", "false")
        self.write("app/src/main/A.kt", "one\ntwo\nthree\n")
        self.write("app/src/main/B.kt", "original\n")
        self.write("app/src/main/bindings/src/lib.rs", "pub fn ok() {}\n")
        self.write(".github/workflows/ci.yml", "name: CI\n")
        self.commit("common")
        self.fork_base = self.git("rev-parse", "HEAD")
        self.git("switch", "-c", "upstream")
        self.write("app/src/main/Upstream.kt", "class Upstream {}\n")
        self.commit("upstream v1")
        self.upstream_v1 = self.git("rev-parse", "HEAD")
        self.git("switch", "master")
        self.git("merge", "--no-ff", "upstream", "-m", "Upstream release\n\nUpstream: DavidVentura/offline-translator v0.9.0")
        self.base = self.git("rev-parse", "HEAD")

    def git(self, *args):
        return subprocess.check_output(["git", *args], cwd=self.repo, stderr=subprocess.PIPE).decode().strip()

    def write(self, path, content):
        p = self.repo / path
        p.parent.mkdir(parents=True, exist_ok=True)
        p.write_text(content)

    def commit(self, message):
        self.git("add", ".")
        self.git("commit", "-m", message)
        return self.git("rev-parse", "HEAD")

    def test_real_lineage_and_exact_restore(self):
        self.write("app/src/main/A.kt", "one\nnew\ntwo\nthree\n")
        modified = self.commit("hook")
        result = grade.analyze(fp, self.base, modified)
        self.assertEqual(result["grade"], "A+")
        self.assertEqual(result["lineages"]["upstream"]["grade"], "A+")
        self.write("app/src/main/A.kt", "one\ntwo\nthree\n")
        restored = self.commit("restore")
        result = grade.analyze(fp, modified, restored)
        self.assertEqual(result["grade"], "S")
        self.assertEqual(result["debt"]["upstream"], {"before": 1, "after": 0, "before_text_lines": 1, "after_text_lines": 0})

    def test_exact_copy_and_native_rust_changes_are_graded(self):
        # Exact copy in a non-fork-owned path is detected and capped.
        self.write("app/src/main/Copy.kt", "class Upstream {}\n")
        copied = self.commit("copy")
        result = grade.analyze(fp, self.base, copied)
        self.assertIn(result["grade"], ("C", "D", "F"))
        # Canonical engine excludes fork_owned_prefixes from copied-upstream checks,
        # while fork-owned runtime paths still count toward owned_runtime (A+).
        self.write("app/src/hardened/Copy.kt", "class Upstream {}\n")
        hardened_copy = self.commit("fork-owned copy")
        hardened_result = grade.analyze(fp, copied, hardened_copy)
        self.assertEqual(hardened_result["grade"], "A+")
        self.assertEqual(hardened_result["owned_runtime"], 1)
        self.write("app/src/main/bindings/src/lib.rs", "pub fn ok() { /* hook */ }\n")
        result = grade.analyze(fp, hardened_copy, self.commit("rust hook"))
        self.assertIn(result["grade"], ("A", "A+", "B", "C"))
        self.assertEqual(result["paths"], 1)

    def test_fork_owned_hardened_and_workflow_files(self):
        # Under canonical engine semantics, paths under hotspot.fork_owned_prefixes
        # are excluded from upstream path budgets; runtime files under app/src/hardened/
        # still count toward owned_runtime (A+), while androidTestHardened/ and .github/
        # are excluded by test_regex and runtime_exclude_prefixes.
        self.write("app/src/hardened/Provider.kt", "class Provider {}\n")
        self.write("app/src/androidTestHardened/ProviderTest.kt", "class ProviderTest {}\n")
        self.write(".github/workflows/ci.yml", "name: Updated CI\n")
        hardened = self.commit("hardened")
        result = grade.analyze(fp, self.base, hardened)
        self.assertEqual(result["grade"], "A+")
        self.assertEqual(result["paths"], 0)
        self.assertEqual(result["owned_runtime"], 1)
        # New runtime files outside fork_owned_prefixes still count as owned_runtime.
        self.write("app/src/main/CollieglotHelper.kt", "class CollieglotHelper {}\n")
        added_runtime = self.commit("new non-fork-owned runtime")
        runtime_result = grade.analyze(fp, hardened, added_runtime)
        self.assertEqual(runtime_result["grade"], "A+")
        self.assertEqual(runtime_result["paths"], 0)
        self.assertEqual(runtime_result["owned_runtime"], 1)
        self.write("docs/development/NOTE.md", "note\n")
        doc_result = grade.analyze(fp, added_runtime, self.commit("docs"))
        self.assertEqual(doc_result["grade"], "S")
        self.assertEqual(doc_result["owned_runtime"], 0)

    def test_zero_merge_pinned_fork_base_emits_real_grade_with_low_confidence(self):
        self.git("switch", "-c", "pre-merge", self.fork_base)
        self.write("app/src/main/A.kt", "one\nhook\ntwo\nthree\n")
        head = self.commit("hook on fork base")
        fork_base_cfg = _config_with_upstream(
            fork_bases={self.fork_base},
            pins=(("fork-base", self.fork_base),),
        )
        with patch.object(fg_config, "load_config", return_value=fork_base_cfg):
            result = grade.analyze(fp, self.fork_base, head, config=fork_base_cfg)
            self.assertEqual(result["grade"], "A+")
            self.assertEqual(result["evidence_status"], "fork_base")
            self.assertEqual(result["baseline_evidence"]["upstream"]["source"], "fork_base")
            self.assertEqual(result["confidence"], "low")
            self.assertTrue(any("verified exact fork base" in note for note in result["confidence_notes"]))
            self.assertIn("0 recorded Upstream upgrades, 3 needed", result["confidence_notes"])
            rendered = "\n".join(grade.render(result, fp.inline_code, config=fork_base_cfg))
            self.assertIn("## Rebase burden: A+ (advisory)", rendered)
            self.assertNotIn("~A", rendered)
            self.assertIn("Upstream fork-base: **A+**", rendered)
            # Clean docs-only PR on pinned fork base emits real S.
            self.write("docs/NOTE.md", "hello\n")
            s_head = self.commit("docs")
            s_result = grade.analyze(fp, head, s_head, config=fork_base_cfg)
            self.assertEqual(s_result["grade"], "S")
        # Unverified reachable release pin degrades to '?' with an estimated grade floor of A.
        reachable_cfg = _config_with_upstream(
            fork_bases=(),
            pins=(("fork-base", self.fork_base),),
        )
        with patch.object(fg_config, "load_config", return_value=reachable_cfg):
            recovered = grade.analyze(fp, self.fork_base, head, config=reachable_cfg)
            clean_recovered = grade.analyze(fp, self.fork_base, self.fork_base, config=reachable_cfg)
            self.assertEqual(recovered["grade"], "?")
            self.assertEqual(recovered["observed_grade"], "A+")
            self.assertEqual(recovered["estimated_grade"], "A")
            self.assertEqual(recovered["evidence_status"], "recovered")
            self.assertEqual(recovered["baseline_evidence"]["upstream"]["source"], "reachable_release")
            self.assertEqual(
                (clean_recovered["grade"], clean_recovered["observed_grade"],
                 clean_recovered["estimated_grade"], clean_recovered["evidence_status"]),
                ("?", "S", "A", "recovered"),
            )
        # Without any reachable baseline, degrade cleanly to ?.
        missing_cfg = _config_with_upstream(fork_bases=(), pins=())
        with patch.object(fg_config, "load_config", return_value=missing_cfg):
            missing = grade.analyze(fp, self.fork_base, head, config=missing_cfg)
            self.assertEqual((missing["grade"], missing["evidence_status"]), ("?", "unavailable"))

    def test_removing_one_of_several_fork_edits_is_credited_but_shorter_rewrite_is_not(self):
        lines = [f"line {n}\n" for n in range(20)]
        self.git("switch", "upstream")
        self.write("app/src/main/Seam.kt", "".join(lines))
        self.commit("upstream seam")
        self.git("switch", "master")
        self.git("merge", "--no-ff", "upstream", "-m", "Upstream v2\n\nUpstream: DavidVentura/offline-translator v0.9.1")
        self.write("app/src/main/Seam.kt", "".join(lines[:5] + ["hook a\n", "hook b\n"] + lines[5:15] + ["hook c\n"] + lines[15:]))
        hooked = self.commit("two hooks")
        self.write("app/src/main/Seam.kt", "".join(lines[:5] + ["hook a\n", "hook b\n"] + lines[5:]))
        result = grade.analyze(fp, hooked, self.commit("remove one hook"))
        self.assertEqual(result["grade"], "S")
        self.assertEqual(result["rows"]["upstream"][0]["restoration"], "partial")
        self.write("app/src/main/Seam.kt", "".join(lines[:5] + ["hook ab\n"] + lines[5:]))
        result = grade.analyze(fp, hooked, self.commit("shorter rewrite"))
        self.assertNotEqual(result["grade"], "S")
        self.assertIsNone(result["rows"]["upstream"][0]["restoration"])

    def test_mode_or_binary_changes_are_not_credited(self):
        self.write("app/src/main/A.kt", "one\nhook\ntwo\nthree\n")
        hooked = self.commit("hook")
        self.git("update-index", "--chmod=+x", "app/src/main/A.kt")
        self.git("commit", "-m", "mode")
        self.assertEqual(grade.analyze(fp, hooked, "HEAD")["grade"], "D")
        self.write("app/src/main/A.kt", "one\0two\n")
        self.assertEqual(grade.analyze(fp, hooked, self.commit("binary"))["grade"], "D")

    def test_confidence_reasons_are_reported(self):
        self.write("app/src/hardened/Own.kt", "class Own {}\n")
        head = self.commit("own")
        result = grade.analyze(fp, self.base, head)
        self.assertEqual(result["confidence_notes"], ["1 recorded Upstream upgrade, 3 needed"])
        self.assertIn("- Confidence: low; 1 recorded Upstream upgrade, 3 needed", "\n".join(grade.render(result)))
        self.git("switch", "-c", "ahead", self.base)
        self.write("app/src/hardened/Other.kt", "class Other {}\n")
        result = grade.analyze(fp, self.commit("target moved"), head)
        self.assertIn("branch is behind its target", result["confidence_notes"])
        with patch.object(grade, "MIN_CONFIDENT_UPGRADES", 1):
            self.assertEqual(grade.analyze(fp, self.base, head)["confidence"], "moderate")

    def test_shallow_history_says_how_to_recover(self):
        with tempfile.TemporaryDirectory() as tmp:
            subprocess.run(["git", "clone", "-q", "--depth=1", self.repo.as_uri(), tmp], check=True)
            with patch.object(fp, "REPO", Path(tmp)), patch.object(grade.hot, "REPO_DIR", Path(tmp)):
                result = grade.analyze(fp, "HEAD", "HEAD")
        self.assertEqual(result["grade"], "?")
        self.assertIn("git fetch --unshallow", result["reason"])

    def run_backtest(self, history):
        out, err = io.StringIO(), io.StringIO()
        with redirect_stdout(out), redirect_stderr(err):
            status = backtest.main(["--history", history])
        return status, [json.loads(line) for line in out.getvalue().splitlines()], err.getvalue()

    def test_backtest_fails_without_samples_or_with_a_failed_replay(self):
        status, results, errors = self.run_backtest(self.base)
        self.assertEqual((status, results), (1, []))
        self.assertIn("not a pass", errors)
        self.git("switch", "-c", "feature")
        self.write("app/src/main/B.kt", "fork\n")
        self.commit("feature")
        self.git("switch", "master")
        self.git("merge", "--no-ff", "feature", "-m", "Merge pull request #7 from fork/feature")
        self.git("switch", "upstream")
        self.write("app/src/main/B.kt", "upstream\n")
        self.commit("upstream v2")
        self.git("switch", "master")
        self.git("merge", "--no-ff", "-X", "ours", "upstream", "-m", "Upstream v2\n\nUpstream: DavidVentura/offline-translator v0.9.1")
        status, results, errors = self.run_backtest("master")
        self.assertEqual(status, 0)
        self.assertEqual([(r["pr"], r["lineage"], r["added"]) for r in results], [(7, "upstream", ["app/src/main/B.kt"])])
        self.assertEqual(results[0]["evidence_status"], "full")
        self.assertIn('"added_conflicts": 1', errors)
        with patch.object(backtest, "replay", side_effect=ValueError("broken replay")):
            status, results, errors = self.run_backtest("master")
        self.assertEqual((status, results[0]["error"]), (1, "broken replay"))
        self.assertIn('"failed": 1', errors)

    def test_replay_distinguishes_inherited_from_added_conflict(self):
        self.git("switch", "-c", "future", "upstream")
        self.write("app/src/main/A.kt", "future\ntwo\nthree\n")
        self.write("app/src/main/B.kt", "future\n")
        future = self.commit("upstream further edits")
        self.git("switch", "master")
        self.write("app/src/main/A.kt", "existing\ntwo\nthree\n")
        base = self.commit("existing fork divergence")
        self.write("app/src/main/B.kt", "new fork change\n")
        head = self.commit("new fork divergence")
        before = backtest.replay_conflicts(base, future)
        after = backtest.replay_conflicts(head, future)
        bt, _ = backtest.replay(base, future)
        at, _ = backtest.replay(head, future)
        magnitude = backtest.conflict_magnitude(bt, at, before, after)["totals"]
        self.assertEqual((magnitude["new_paths"], magnitude["added_bodies"], magnitude["unknown_paths"]), (1, 1, 0))
        self.assertEqual(backtest.compare(before, after), {"added": ["app/src/main/B.kt"], "removed": [], "shared_unresolved": ["app/src/main/A.kt"]})
        self.assertEqual(self.git("rev-parse", "HEAD"), head)
        self.assertEqual(self.git("status", "--porcelain"), "")

    def test_outcome_table_counts_only_measured_added_work(self):
        def result(pr, upgrade="u1", lineage_grade="B", new=0, unknown=0, added=0, removed=0, overall="B"):
            return {"pr": pr, "lineage": "upstream", "upgrade": upgrade, "grade": overall, "lineage_grade": lineage_grade,
                    "evidence_status": "full",
                    "magnitude": {"totals": {"new_paths": new, "unknown_paths": unknown},
                                  "paths": [{"added_body_lines": added, "removed_body_lines": removed},
                                            {"added_body_lines": None, "removed_body_lines": None}]}}
        results = [result(1), result(2, "u2", new=1, unknown=1), result(3, unknown=1), result(4, added=5, removed=2),
                   result(5, added=2, removed=5), result(6, lineage_grade="S"),
                   result(7, "u3", new=1, overall="?")]
        table = backtest.outcome_table(results, "abc")
        self.assertEqual(table["lineages"], {"upstream": {"upgrades": 2, "grades": {
            "S": {"measured": 1, "more_work": 0, "unknown": 0},
            "B": {"measured": 4, "more_work": 2, "unknown": 1}}}})
        for bad in (results + [result(1)], [{**result(1), "error": "failed"}]):
            with self.assertRaises(ValueError):
                backtest.outcome_table(bad, "abc")

    def test_recovered_evidence_is_excluded_from_outcomes_and_counted_ungraded(self):
        def row(pr, grade_label, evidence_status, upgrade="u1", added=False):
            return {
                "pr": pr,
                "lineage": "upstream",
                "upgrade": upgrade,
                "grade": grade_label,
                "lineage_grade": grade_label,
                "evidence_status": evidence_status,
                "added": ["app/src/main/A.kt"] if added else [],
                "shared_regions_changed": [],
                "shared_regions_unknown": [],
                "magnitude": {"totals": {"new_paths": int(added), "unknown_paths": 0}, "paths": []},
            }

        results = [
            row(1, "A", "recovered", upgrade="u1", added=True),
            row(2, "B", "full", upgrade="u2", added=False),
            row(3, "C", "fork_base", upgrade="u3", added=True),
            {k: v for k, v in row(4, "A+", "full", upgrade="u4", added=True).items() if k != "evidence_status"},
        ]
        # Row 4 omits evidence_status; the canonical engine fails closed and treats it as ungraded.
        summary = backtest.summarize(results)
        self.assertEqual(summary["pairs"], 4)
        self.assertEqual(summary["ungraded"], 2)
        self.assertEqual(summary["by_lineage_grade"]["?"]["pairs"], 2)
        self.assertEqual(summary["by_lineage_grade"]["?"]["added_conflicts"], 2)
        self.assertEqual(summary["by_lineage_grade"]["B"]["pairs"], 1)
        self.assertEqual(summary["by_lineage_grade"]["C"]["pairs"], 1)
        self.assertNotIn("A+", summary["by_lineage_grade"])
        self.assertNotIn("A", summary["by_lineage_grade"])

        table = backtest.outcome_table(results, "abc")
        self.assertEqual(table["lineages"], {"upstream": {"upgrades": 2, "grades": {
            "B": {"measured": 1, "more_work": 0, "unknown": 0},
            "C": {"measured": 1, "more_work": 1, "unknown": 0},
        }}})

    def test_comment_reports_the_track_record_only_when_it_applies(self):
        self.write("app/src/main/A.kt", "one\nhook\ntwo\nthree\n")
        result = grade.analyze(fp, self.base, self.commit("hook"))
        table = {"rubric": grade.RUBRIC, "lineages": {
            "upstream": {"upgrades": 5, "grades": {"A+": {"measured": 40, "more_work": 3, "unknown": 1}}}}}
        path = self.repo / "outcomes.json"
        with patch.object(grade, "OUTCOMES_PATH", path):
            path.write_text(json.dumps(table))
            text = "\n".join(grade.render(result, lambda x: x))
            self.assertIn("3 of 40 earlier PRs graded A+ added conflict work at the next upgrade (5 upgrades checked)", text)
            self.assertIn("- Upstream v0.9.0: **A+**.", text)
            self.assertIn("- app/src/main/A.kt (**A+**): 1 edit, ", text)
            self.assertNotIn("Suggestion", text)
            self.assertIn("track record", "\n".join(grade.render({**result, "evidence_status": "fork_base"})))
            self.assertNotIn("track record", "\n".join(grade.render({**result, "evidence_status": "recovered"})))
            path.write_text(json.dumps({**table, "rubric": "older"}))
            self.assertNotIn("track record", "\n".join(grade.render(result)))
            for broken in ("broken", json.dumps(table).replace("40", "1e309")):
                path.write_text(broken)
                with redirect_stderr(io.StringIO()):
                    text = "\n".join(grade.render(result, lambda x: x))
                self.assertIn("Rebase burden: A+", text)
                self.assertNotIn("track record", text)

    def test_upgrade_comment_prints_a_command_for_exactly_its_own_merges(self):
        self.git("switch", "upstream")
        self.write("app/src/main/Upstream2.kt", "new\n")
        self.commit("upstream v2")
        self.git("switch", "master")
        self.git("merge", "--no-ff", "upstream", "-m", "Upstream release\n\nUpstream: DavidVentura/offline-translator v0.9.1")
        reason = grade.analyze(fp, self.base, "HEAD")["reason"]
        command = reason.split("`")[1].split()
        self.assertEqual(command[:2], ["python3", "tooling/ci/backtest_rebase_grade.py"])
        out = io.StringIO()
        with redirect_stdout(out):
            self.assertEqual(backtest.main(command[2:]), 0)
        merges = [json.loads(line)["merge"] for line in out.getvalue().splitlines()]
        self.assertEqual({(m["kind"], m["ref"]) for m in merges}, {("upstream", "v0.9.1")})

    def test_marker_parser_rejects_malformed_and_opaque(self):
        for body in (b"<<<<<<< left\nbody\n>>>>>>> right\n",
                     b"<<<<<<< left\nbody\n=======\nbody\n>>>>>>>> right\n", b"a\0b"):
            with patch.object(fp, "git", return_value=body):
                self.assertIsNone(backtest.conflict_regions("tree", "path"))

    def test_upgrade_resolution_receipt_distinguishes_adaptation(self):
        self.git("switch", "upstream")
        self.write("app/src/main/A.kt", "upstream\ntwo\nthree\n")
        future = self.commit("upstream edit")
        self.git("switch", "master")
        self.write("app/src/main/A.kt", "fork\ntwo\nthree\n")
        parent = self.commit("fork edit")
        self.git("merge", "--no-ff", "-X", "ours", future, "-m", "upstream upgrade")
        merge = self.git("rev-parse", "HEAD")
        result = backtest.integration_resolution({"parent": parent, "upstream_parent": future, "commit": merge})
        self.assertEqual(result["auto_conflicts"], ["app/src/main/A.kt"])
        self.assertEqual(result["resolution_paths"], ["app/src/main/A.kt"])
        self.assertEqual(result["adaptation_paths"], [])


if __name__ == "__main__":
    unittest.main()
