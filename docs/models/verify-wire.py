#!/usr/bin/env python3
# Reproduces the recorded wire and fixture comparison; downloads approximately 26 MB.
import argparse
import gzip
import hashlib
import io
from pathlib import Path
from urllib.parse import urlencode, urlsplit
from urllib.request import Request, urlopen

origin = "https://storage.googleapis.com/moz-fx-translations-data--303e-prod-translations-data/models/es-en/retrain_hr_HbNjJ60BTwmVTbhfFxuduA/exported/"
assets = (
    ("model", "model.esen.intgemm.alphas.bin", 1763760395081224, 23288494, "54247f1e057180bca1d404dfd5c12836f65bc96cef7af98e59e55acb8bd093b1"),
    ("shortlist", "lex.50.50.esen.s2t.bin", 1763760390188514, 2543246, "3d7856bfa3b12804bdc80f12fd828fd9062c462113ab73fbf87c5c3b68420813"),
    ("vocabulary", "vocab.esen.spm", 1763760389802174, 409312, "1658b529b8858cf2e1e8cef2c4e2d69654d77b5f714ac52205864b336dfeb3ee"),
)

parser = argparse.ArgumentParser()
parser.add_argument("--fixture-dir", type=Path, help="Write verified .wire files for model setup instrumentation")
args = parser.parse_args()

for role, name, generation, wire_length, wire_hash in assets:
    url = origin + name + ".gz?" + urlencode({"generation": generation})
    request = Request(url, headers={"Accept-Encoding": "identity"})
    with urlopen(request, timeout=20) as response:
        assert urlsplit(response.url).hostname == "storage.googleapis.com", "Unexpected origin"
        assert response.headers.get("Content-Encoding") in (None, "identity"), "Unexpected encoding"
        assert response.headers.get("x-goog-generation") == str(generation), "Unexpected generation"
        wire = response.read(wire_length + 1)
    assert len(wire) == wire_length, f"{name}: compressed length mismatch"
    assert hashlib.sha256(wire).hexdigest() == wire_hash, f"{name}: Mozilla LFS SHA-256 mismatch"
    fixture = Path("app/src/androidTest/assets", name)
    expanded_length = fixture.stat().st_size
    with gzip.GzipFile(fileobj=io.BytesIO(wire)) as zipped:
        expanded = zipped.read(expanded_length + 1)
    assert len(expanded) == expanded_length, f"{name}: decompressed length mismatch"
    with fixture.open("rb") as file:
        expected = hashlib.file_digest(file, "sha256").hexdigest()
    assert hashlib.sha256(expanded).hexdigest() == expected, f"{name}: decompressed fixture SHA-256 mismatch"
    if args.fixture_dir:
        args.fixture_dir.mkdir(parents=True, exist_ok=True)
        (args.fixture_dir / f"{role}.wire").write_bytes(wire)
    print(f"{name}: generation {generation}; {wire_length:,} compressed bytes matched Mozilla LFS; {expanded_length:,} expanded bytes matched test fixture", flush=True)
