# Upstream integration

The initial upstream baseline is `210261853a5d8a35bbceb08e83591a53a1a03756`; subsequent applied upstream revisions come from reviewed merge second parents, not a discovery registry. Discover candidates from `https://github.com/DavidVentura/offline-translator.git` and record the exact selected ref and full commit before beginning. Take an exclusive integration window. Review the full upstream diff, especially security-sensitive paths and all affected seams, including clean merges. `python3 tooling/upstream/report.py OLD CANDIDATE` reports exact seam paths and removal-related changes as advisory prompts, not behavioral proof. Descriptive and cross-repository seam paths remain pending investigation.

Fetch the selected ref into a fresh review ref and verify its identity. Verify that the last integrated upstream revision is an ancestor of both the reviewed downstream HEAD and the candidate with `git merge-base --is-ancestor LAST HEAD` and `git merge-base --is-ancestor LAST CANDIDATE`; stop if either fails. In a clean integration branch at the reviewed downstream commit, run `python3 tooling/upstream/merge.py REVIEW_REF EXPECTED_CANDIDATE EXPECTED_HEAD LAST_UPSTREAM`. All three revisions are full SHA-1s; the helper also checks that LAST_UPSTREAM is an ancestor of both expected commits. A moved ref, moved HEAD, dirty worktree or already-integrated candidate stops before the merge. The helper merges the verified object, not the ref. Review all conflicts manually; do not use blanket ours/theirs strategies or ancestry-only joins. A modify/delete conflict is not permission to delete automatically. Review registered removals, re-additions, renames and alternate implementations; every entry must cite a commit that deleted the exact path.

Review staged and unstaged changes and run the applicable security, build and platform checks on the candidate. Commit a real signed merge with downstream as first parent and the exact candidate as second parent. Verify with `python3 tooling/upstream/check_parent.py HEAD EXPECTED_HEAD EXPECTED_CANDIDATE` and `git verify-commit HEAD` using the project's trusted signer policy. Record evidence and limitations in the PR. Do not fabricate signatures or mark pending seams as verified. Retire a fork seam only after its documented retirement condition and equivalent behavior have been verified.

## CI and ownership

Proposed required check: `Maintenance checks`. This is a proposal: no branch protection is currently configured. The existing Android build matrix also provides build coverage; inspect the actual GitHub check names before adding either matrix job to a rule. The maintenance job validates registries and exercises fixtures. The shared-path helper `python3 tooling/ci/layer.py BASE HEAD LAYER` checks declared ownership and rejects unknown layer IDs when run by an integration owner; it does not automatically establish one-feature PRs or replace review. Unclassified paths require review. Registry checks are blocking; seam and delta reports are advisory. Live rules and code-owner enforcement remain unconfigured.

The Android build uses a read-only token and pulls a public build image or builds it locally. It no longer publishes images. Release signing and publication require a separately reviewed trusted workflow; These workflows do not reference release credentials. Repository Actions defaults are read-only and there are no repository Actions secrets as checked on 2026-11-29. A contributor who can modify a same-repository workflow could reference any repository or organization secrets made available in future; keep release credentials in protected environments and restrict who can modify workflows. Fork pull requests normally receive a read-only token and no repository secrets; verify repository settings remain consistent with that policy. Image and action pinning remain separate build-hardening work.

## Shadow rebase burden grade (`shadow-v1`)

Pull requests receive an advisory footprint report and **S–F** rebase burden grade via `.github/workflows/fork-footprint.yml` (read-only producer) and `.github/workflows/fork-footprint-comment.yml` (trusted `workflow_run` commenter posting the sticky `<!-- collieglot-fork-footprint -->` comment). The full report is always written to `GITHUB_STEP_SUMMARY`. The grade is advisory only: it never replaces review, tests, or `Maintenance checks`.

The grader runtime scripts in `tooling/ci/` (`fork_grader_config.py`, `check_upstream_hotspots.py`, `rebase_baselines.py`, `fork_footprint.py`, `rebase_grade.py`, `backtest_rebase_grade.py`, and `verify_vendored.py`) are vendored verbatim from `0cwa/collie-release-engineering` (`tools/fork-grader/`) and configured by `tooling/ci/fork_grader.toml`. Verify vendored SHA-256 digests with:

```sh
python3 tooling/ci/verify_vendored.py
```

`Maintenance checks` runs both `verify_vendored.py` and the `test_vendored_hashes` unit test on every pull request.

### Ownership boundary

- **Collieglot-owned:** `app/src/hardened/`, `app/src/androidTestHardened/`, `tooling/`, `docs/`, `.agents/`, `fastlane/`, and `.github/` (configured in `hotspot.fork_owned_prefixes` in `tooling/ci/fork_grader.toml`).
- **Upstream-owned (`DavidVentura/offline-translator`):** `app/src/main/`, `app/src/test/`, `app/src/androidTest/`, and upstream build/script files present at the fork base commit `210261853a5d8a35bbceb08e83591a53a1a03756` (excluding fork-owned directories listed above).

### Baseline and upgrade merge trailer

`tooling/ci/rebase_grade.py`, `tooling/ci/check_upstream_hotspots.py`, and `tooling/ci/fork_footprint.py` identify recorded upstream upgrade merges by the trailer:

```
Upstream: DavidVentura/offline-translator <ref>
```

Add this trailer on each signed two-parent upgrade merge commit (with Collieglot as first parent and the verified upstream commit as second parent), alongside an optional `Conflicts at merge time:` bullet list so future runs can track repeat-conflict paths.

When no `Upstream:` merge commit exists yet in history, `tooling/ci/rebase_baselines.py` recovers the pinned fork base `210261853a5d8a35bbceb08e83591a53a1a03756` after proving it is an ancestor of the PR's merge base. The grader emits real **S–F** grades against that verified fork base with `confidence: low` and explicit notes (`pinned fork base 210261853a5d`, `0 recorded upstream upgrades, 3 needed`). Shallow clones and histories where no ancestor baseline is reachable degrade to `?`.

### Hotspot edit limits and PR comparison

`tooling/ci/check_upstream_hotspots.py` counts zero-context Git hunks and paired line replacements across upstream source files (`.kt`, `.java`, `.kts`, `.cpp`, `.cc`, `.c`, `.h`, `.hpp`, `.rs`):

- Busy upstream files (6+ upstream commits in the 180 days before the baseline commit, or conflicted in the last recorded upgrade merge): **3 hunks**, **9 replaced lines**.
- Other upstream source files: **6 hunks**, **9 replaced lines**.

Generated files and upstream merge PRs are exempt. For files over budget, compare alternatives locally with:

```sh
python3 tooling/ci/check_upstream_hotspots.py --base origin/master --head HEAD
```

and add one `Hotspot:` block per remaining file (`Choice:`, `Alternative:`, `Compatibility:`, `Evidence:`, at least 20 distinct characters each) to the PR description.

### Backtesting and outcomes

Run the grader locally with:

```sh
python3 tooling/ci/rebase_grade.py --base origin/master --head HEAD
python3 tooling/ci/rebase_grade.py --base origin/master --head HEAD --json
```

For an upgrade PR containing recorded `Upstream: DavidVentura/offline-translator <ref>` merge commits, the grader outputs `?` and prints the command to inspect its conflict resolutions vs. automatic merge replay:

```sh
python3 tooling/ci/backtest_rebase_grade.py --integrations --history <base>..<head>
```

Once real upstream upgrades accumulate, replay past PRs against the first subsequent upgrade commit to build the optional `tooling/ci/rebase_outcomes.json` track-record table:

```sh
python3 tooling/ci/backtest_rebase_grade.py --history origin/master \
  --per-window 500 --windows 10 --magnitude > replay.jsonl
python3 tooling/ci/backtest_rebase_grade.py --history origin/master \
  --outcomes-from replay.jsonl > tooling/ci/rebase_outcomes.json
```

While `tooling/ci/rebase_outcomes.json` is absent, track-record lines are omitted silently. If the file is missing, unreadable, corrupt, or has a different `rubric`, only the track-record lines are dropped.
