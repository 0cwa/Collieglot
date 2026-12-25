#!/usr/bin/env python3
"""Verify and ingest pinned speech (tinyasr, Silero VAD, tinylid) assets into model-policy.json."""
import argparse
from concurrent.futures import ThreadPoolExecutor
import gzip
import hashlib
import json
from pathlib import Path
import tempfile
from urllib.parse import urlsplit
from urllib.request import HTTPRedirectHandler, Request, build_opener

import verify

ROOT = Path(__file__).resolve().parents[2]
MIRROR = "offline-translator.davidv.dev"
TINYASR_COMMIT = "39021c5372df3d311c9968583c60331e03ab097b"
MIB = 1024 * 1024
MAX_WIRE = 64 * MIB
MAX_DECODED = 128 * MIB


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, message, headers, new_url):
        return None


def load(path):
    return json.loads(path.read_text(encoding="utf-8"))


def hash_stream(source, limit, destination=None, git_blob_size=None):
    sha256 = hashlib.sha256()
    git_sha1 = hashlib.sha1(f"blob {git_blob_size}\0".encode("ascii")) if git_blob_size is not None else None
    length = 0
    while chunk := source.read(64 * 1024):
        length += len(chunk)
        if length > limit:
            raise ValueError("Speech asset exceeded its byte limit")
        sha256.update(chunk)
        if git_sha1 is not None:
            git_sha1.update(chunk)
        if destination is not None:
            destination.write(chunk)
    if length == 0:
        raise ValueError("Speech asset has no bytes")
    return {"sha256": sha256.hexdigest(), "length": length}, (git_sha1.hexdigest() if git_sha1 is not None else None)


def extract_speech_entries(index_data):
    entries = []
    for pack_id, pack in sorted(index_data["packs"].items()):
        if pack.get("feature") != "asr" and not pack_id.startswith("support-asr"):
            continue
        files = pack.get("files", [])
        if len(files) != 1:
            raise ValueError(f"Expected single file in speech pack {pack_id}")
        item = files[0]
        entries.append(
            {
                "id": pack_id,
                "role": item["role"],
                "installPath": item["installPath"],
                "url": item["url"],
                "wireLength": item["sizeBytes"],
            }
        )
    if not entries:
        raise ValueError("No speech entries found in catalog index")
    return entries


def validate_speech_index(speech_index, catalog_index):
    if speech_index.get("tinyasrCommit") != TINYASR_COMMIT:
        raise ValueError("Unexpected tinyasr commit in speech-index.json")
    expected_entries = {e["id"]: e for e in extract_speech_entries(catalog_index)}
    pinned = speech_index.get("assets", {})
    if set(pinned.keys()) != set(expected_entries.keys()):
        raise ValueError("speech-index.json does not match app/src/main/assets/index_v7.json")
    validated = []
    for pack_id, cat in sorted(expected_entries.items()):
        git_sha1 = pinned[pack_id]
        parsed = urlsplit(cat["url"])
        if parsed.scheme != "https" or parsed.netloc != MIRROR or parsed.query or parsed.fragment:
            raise ValueError(f"Unapproved speech URL: {cat['url']}")
        if not 0 < cat["wireLength"] <= MAX_WIRE:
            raise ValueError(f"Invalid speech wire length: {pack_id}")
        if not isinstance(git_sha1, str) or len(git_sha1) != 40 or any(c not in "0123456789abcdef" for c in git_sha1):
            raise ValueError(f"Invalid git blob SHA-1 for {pack_id}")
        validated.append({**cat, "tinyasrGitBlobSha1": git_sha1})
    return validated


def retrieve_one(entry, local_cache=None):
    url = entry["url"]
    expected_length = entry["wireLength"]
    expected_git_sha1 = entry["tinyasrGitBlobSha1"]
    filename = url.rsplit("/", 1)[-1]
    cached_path = (local_cache / filename) if local_cache is not None else None

    with tempfile.TemporaryFile() as staging:
        if cached_path is not None and cached_path.is_file() and cached_path.stat().st_size == expected_length:
            with cached_path.open("rb") as local_stream:
                wire, got_git_sha1 = hash_stream(local_stream, expected_length, staging, git_blob_size=expected_length)
            source_label = f"cache:{cached_path.name}"
        else:
            request = Request(url, headers={"Accept-Encoding": "identity"})
            with build_opener(NoRedirect).open(request, timeout=120) as response:
                if response.status != 200 or response.headers.get("Content-Encoding") not in (None, "identity"):
                    raise ValueError(f"Unexpected transfer representation for {url}")
                wire, got_git_sha1 = hash_stream(response, expected_length, staging, git_blob_size=expected_length)
            source_label = "https"

        if wire["length"] != expected_length:
            raise ValueError(f"Incomplete speech transfer for {url}: got {wire['length']} != {expected_length}")
        if got_git_sha1 != expected_git_sha1:
            raise ValueError(
                f"Git blob SHA-1 mismatch for {url}: got {got_git_sha1}, expected {expected_git_sha1} (tinyasr@{TINYASR_COMMIT[:8]})"
            )
        staging.seek(0)
        with gzip.GzipFile(fileobj=staging) as payload:
            installed, _ = hash_stream(payload, MAX_DECODED)

    license_id = "MIT" if entry["role"] == "vad" else "GPL-3.0-or-later"
    print(f"verified {entry['id']} ({source_label}, wire={wire['length']:,}B, installed={installed['length']:,}B)", flush=True)
    return {
        "id": entry["id"],
        "role": entry["role"],
        "installPath": entry["installPath"],
        "encoding": "gzip",
        "url": url,
        "wire": wire,
        "installed": installed,
        "license": license_id,
        "provenance": verify.SPEECH_PROVENANCE,
    }


def main():
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("--speech-index", type=Path, default=ROOT / "tooling/models/speech-index.json")
    cli.add_argument("--catalog-index", type=Path, default=ROOT / "app/src/main/assets/index_v7.json")
    cli.add_argument("--policy", type=Path, default=ROOT / "app/src/hardened/assets/model-policy.json")
    cli.add_argument("--local-cache", type=Path, default=None)
    cli.add_argument("--write", action="store_true", help="Write updated model-policy.json in place")
    args = cli.parse_args()

    speech_index = load(args.speech_index)
    catalog_index = load(args.catalog_index)
    entries = validate_speech_index(speech_index, catalog_index)
    print(f"{len(entries)} speech files, {sum(e['wireLength'] for e in entries):,} wire bytes", flush=True)

    with ThreadPoolExecutor(max_workers=4) as pool:
        speech_assets = list(pool.map(lambda e: retrieve_one(e, args.local_cache), entries))

    speech_assets.sort(key=lambda item: item["id"])
    baseline = verify.load(args.policy)
    updated = dict(baseline)
    updated["speech"] = speech_assets
    verify.validate(updated)

    if args.write:
        args.policy.write_text(json.dumps(updated, indent=2, sort_keys=True) + "\n", encoding="utf-8")
        print(f"Wrote {len(speech_assets)} verified speech assets to {args.policy}", flush=True)


if __name__ == "__main__":
    main()
