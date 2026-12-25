"""Reviewed upstream fork-base pin; no network access during grading.

The commit identity below is recorded in tooling/upstream/sources.json and
docs/development/UPSTREAM.md. Reachability proves an ancestor, not a recorded
upgrade merge. Once Upstream: merge commits exist, recorded merge parents are
always used and this pin is never consulted. Never treat a tag from the PR
checkout or a newer non-ancestor as historical evidence.
"""
import subprocess

UPSTREAM_FORK_BASE = "210261853a5d8a35bbceb08e83591a53a1a03756"

PINS = {
    "upstream": (
        ("fork-base", UPSTREAM_FORK_BASE),
    ),
}
# Verified exact fork bases with zero intervening upstream imports before the
# first recorded integration.
FORK_BASES = {
    "upstream": frozenset({UPSTREAM_FORK_BASE}),
}
REPOSITORY = {"upstream": "DavidVentura/offline-translator"}


def is_ancestor(fp, left, right):
    try:
        fp.git("merge-base", "--is-ancestor", left, right)
        return True
    except subprocess.CalledProcessError as e:
        if e.returncode == 1:
            return False
        # A reviewed pin may legitimately not exist in another repository.
        # Distinguish missing objects from an ordinary non-ancestor.
        try:
            fp.git("cat-file", "-e", left + "^{commit}")
        except subprocess.CalledProcessError:
            return False
        raise


def recover(fp, origin, kind, pins=None):
    """Select the uniquely maximal reachable release; incomparable pins are ambiguous."""
    candidates = [(tag, oid) for tag, oid in (PINS if pins is None else pins).get(kind, ())
                  if is_ancestor(fp, oid, origin)]
    maxima = [(tag, oid) for tag, oid in candidates
              if not any(other != oid and is_ancestor(fp, oid, other) for _, other in candidates)]
    if not maxima or len({oid for _, oid in maxima}) != 1:
        return None
    tag, oid = maxima[-1]
    source = "fork_base" if oid in FORK_BASES.get(kind, ()) else "reachable_release"
    return {"kind": kind, "repository": REPOSITORY[kind], "ref": tag, "upstream_parent": oid,
            "source": source}
