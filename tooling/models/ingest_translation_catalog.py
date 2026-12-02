#!/usr/bin/env python3
"""Verify Offline Translator's pinned download inventory on a hosted builder."""

import argparse
from concurrent.futures import ThreadPoolExecutor
import gzip
import hashlib
import json
from pathlib import Path
import re
import tempfile
from urllib.parse import urlsplit
from urllib.request import HTTPRedirectHandler, Request, build_opener


ROOT = Path(__file__).resolve().parents[2]
MIRROR = "offline-translator.davidv.dev"
PREFIX = "/translation/1/"
OBJECT = re.compile(r"models/[a-z_]+-[a-z_]+/[A-Za-z0-9._/-]+\.gz")
MIB = 1024 * 1024
MAX_WIRE = 64 * MIB
MAX_DECODED = 128 * MIB
MAX_TOTAL_WIRE = 4 * 1024 * MIB
ROLES = {
    "model": "model",
    "lex": "shortlist",
    "vocab": "vocabulary",
    "srcVocab": "source-vocabulary",
    "tgtVocab": "target-vocabulary",
}


def load(path):
    return json.loads(path.read_text())


def mirror_object(url):
    parsed = urlsplit(url)
    if parsed.scheme != "https" or parsed.netloc != MIRROR or parsed.query or parsed.fragment:
        raise ValueError(f"Unapproved model mirror: {url}")
    path = parsed.path.removeprefix(PREFIX)
    if (
        not parsed.path.startswith(PREFIX)
        or not OBJECT.fullmatch(path)
        or any(part in {"", ".", ".."} for part in path.split("/"))
    ):
        raise ValueError(f"Unapproved model path: {url}")
    return path


def known_objects():
    objects = {}
    for source in ("gcs_models", "upstream_previous", "custom_models"):
        manifest = load(ROOT / "data_sources" / f"{source}.json")
        for variants in manifest["models"].values():
            for variant in variants:
                for record in variant["files"].values():
                    objects.setdefault(record["path"], []).append((source, record))
    return objects


def validate_index(index, objects):
    routes = {}
    wire_lengths = {}
    for pack in index["packs"].values():
        if pack["feature"] != "translation" or pack["dependsOn"]:
            raise ValueError("Unexpected translation pack dependency")
        direction = tuple("zh-Hant" if pack[key] == "zh_hant" else pack[key] for key in ("from", "to"))
        if direction in routes or direction[0] == direction[1]:
            raise ValueError(f"Duplicate or invalid direction {direction}")
        variants = {}
        for file in pack["files"]:
            url, length = file["url"], file["sizeBytes"]
            if mirror_object(url) not in objects or not 0 < length <= MAX_WIRE:
                raise ValueError(f"Missing provenance or invalid wire length: {url}")
            if wire_lengths.setdefault(url, length) != length:
                raise ValueError(f"Conflicting lengths for {url}")
            roles = variants.setdefault(file["priority"], {})
            role = ROLES[file["role"]]
            if role in roles:
                raise ValueError(f"Duplicate role {role} for {direction}")
            roles[role] = url
        if not variants:
            raise ValueError(f"Missing assets for {direction}")
        for roles in variants.values():
            if roles.keys() not in (
                {"model", "shortlist", "vocabulary"},
                {"model", "shortlist", "source-vocabulary", "target-vocabulary"},
            ):
                raise ValueError(f"Incomplete vocabulary for {direction}")
        routes[direction] = variants
    if not routes or sum(wire_lengths.values()) > MAX_TOTAL_WIRE:
        raise ValueError("Catalog is empty or over its transfer budget")
    return routes, wire_lengths


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, message, headers, new_url):
        return None


def commitment(source, limit, destination=None):
    digest = hashlib.sha256()
    length = 0
    while chunk := source.read(64 * 1024):
        length += len(chunk)
        if length > limit:
            raise ValueError("Model exceeded its byte limit")
        digest.update(chunk)
        if destination is not None:
            destination.write(chunk)
    if length == 0:
        raise ValueError("Model has no bytes")
    return {"sha256": digest.hexdigest(), "length": length}


def retrieve(url, length, records):
    request = Request(url, headers={"Accept-Encoding": "identity"})
    with tempfile.TemporaryFile() as staging:
        with build_opener(NoRedirect).open(request, timeout=60) as response:
            if response.status != 200 or response.headers.get("Content-Encoding") not in (None, "identity"):
                raise ValueError(f"Unexpected transfer representation: {url}")
            wire = commitment(response, length, staging)
        if wire["length"] != length:
            raise ValueError(f"Incomplete model transfer: {url}")
        staging.seek(0)
        with gzip.GzipFile(fileobj=staging) as payload:
            installed = commitment(payload, MAX_DECODED)
    for _, record in records:
        if "uncompressedHash" in record and record["uncompressedHash"] != installed["sha256"]:
            raise ValueError(f"Model hash differs from source inventory: {url}")
        if "uncompressedSize" in record and record["uncompressedSize"] != installed["length"]:
            raise ValueError(f"Model size differs from source inventory: {url}")
    return {
        "url": url,
        "encoding": "gzip",
        "wire": wire,
        "installed": installed,
        "license": "NOASSERTION",
        "provenance": "offline-translator-" + records[0][0].replace("_", "-"),
    }


def policy_packs(routes, receipts, old_policy):
    old_packs = {(p["source"], p["target"]): p for p in old_policy["packs"]}
    packs = []
    for (source, target), variants in sorted(routes.items()):
        primary = variants[max(variants)]
        pack_id = f"catalog-{source.lower()}-{target.lower()}"
        old = old_packs.get((source, target))
        if old is not None:
            pack_id = old["id"]
        assets = [
            {"id": f"{pack_id}-{role}", "role": role, **receipts[url]}
            for role, url in sorted(primary.items())
        ]
        if old is not None:
            def bytes_by_role(items):
                return {item["role"]: (item["wire"], item["installed"]) for item in items}

            if bytes_by_role(old["assets"]) != bytes_by_role(assets):
                raise ValueError(f"Existing model {pack_id} needs an explicit compatibility migration")
            assets = old["assets"]
        packs.append({"id": pack_id, "source": source, "target": target,
                      "engine": "slimt-intgemm-alpha-v1", "assets": assets})
    return packs


def main():
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("--inventory", type=Path, default=ROOT / "tooling/models/translation-index.json")
    cli.add_argument("--output", type=Path)
    args = cli.parse_args()
    index = load(args.inventory)
    objects = known_objects()
    routes, wire_lengths = validate_index(index, objects)
    print(f"{len(routes)} directions, {len(wire_lengths)} files, {sum(wire_lengths.values()):,} wire bytes")
    if args.output is None:
        return

    def fetch(item):
        url, length = item
        return url, retrieve(url, length, objects[mirror_object(url)])

    with ThreadPoolExecutor(max_workers=6) as pool:
        receipts = dict(pool.map(fetch, sorted(wire_lengths.items())))
    baseline = load(ROOT / "app/src/hardened/assets/model-policy.json")
    policy = {"version": 1, "packs": policy_packs(routes, receipts, baseline)}
    args.output.mkdir(parents=True, exist_ok=True)
    for filename, content in (
        ("model-policy.json", policy),
        ("verified-model-inventory.json", {"upstreamSha256": index["upstreamSha256"], "assets": receipts}),
    ):
        (args.output / filename).write_text(json.dumps(content, indent=2, sort_keys=True) + "\n")


if __name__ == "__main__":
    main()
