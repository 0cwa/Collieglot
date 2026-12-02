"""Check the package and manifest of the Collieglot production APK."""

import json
import os
from pathlib import Path, PurePosixPath
import subprocess
import sys
from xml.etree import ElementTree
from zipfile import ZipFile

ANDROID = "{http://schemas.android.com/apk/res/android}"
ROOT = Path(__file__).resolve().parents[2]
PACKAGE = "org.collieglot.translator"
TRAILBLAZER_PACKAGE = "im.collie.app.trailblazer"
PROVIDER_ACTIONS = [
    "org.collie.translation.ipc.v1.action.TRANSLATE",
    "org.collie.translation.ipc.v2.action.TRANSLATE",
]
PRODUCTION_ASSETS = {
    "assets/Readability.js",
    "assets/adblock-cosmetic.js",
    "assets/index_v7.json",
    "assets/reader-mode.js",
    "assets/translator.js",
    "assets/model-policy.json",
    "assets/third-party-notices.txt.gzip",
    "assets/dexopt/baseline.prof",
    "assets/dexopt/baseline.profm",
}


def need(condition, message):
    if not condition:
        raise SystemExit(message)


def check(apk):
    sdk = Path(os.environ["ANDROID_HOME"])
    analyzer = sdk / "cmdline-tools/latest/bin/apkanalyzer"
    aapt = sdk / "build-tools/35.0.0/aapt2"
    manifest = ElementTree.fromstring(
        subprocess.check_output([analyzer, "manifest", "print", apk])
    )
    badging = subprocess.check_output([aapt, "dump", "badging", apk], text=True).splitlines()
    need(manifest.get("package") == PACKAGE, "Unexpected package")
    need(manifest.get(ANDROID + "versionName") == "0.2.0", "Unexpected version name")
    need(manifest.get(ANDROID + "versionCode") == "32", "Unexpected version code")
    need("application-label:'Collieglot'" in badging, "Unexpected application label")
    sdk_levels = manifest.find("uses-sdk")
    need(
        sdk_levels is not None
        and sdk_levels.get(ANDROID + "minSdkVersion") == "23"
        and sdk_levels.get(ANDROID + "targetSdkVersion") == "36",
        "Unexpected SDK levels",
    )
    permissions = {
        node.get(ANDROID + "name") for node in manifest if node.tag.startswith("uses-permission")
    }
    need(
        permissions == {"android.permission.INTERNET", PACKAGE + ".DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION"},
        "Unexpected permissions",
    )
    queries = manifest.find("queries")
    need(
        queries is not None
        and [(node.tag, node.get(ANDROID + "name")) for node in queries] == [("package", TRAILBLAZER_PACKAGE)],
        "Unexpected package visibility",
    )

    app = manifest.find("application")
    need(app is not None and app.get(ANDROID + "allowBackup") == "false", "Backup is enabled")
    need(app.get(ANDROID + "usesCleartextTraffic") == "false", "Cleartext traffic is enabled")
    excluded = {"activity-alias", "provider", "receiver"}
    need(all(node.tag not in excluded for node in app), "Unexpected app components")
    services = app.findall("service")
    need(
        [(node.get(ANDROID + "name"), node.get(ANDROID + "exported")) for node in services]
        == [("dev.davidv.translator.ipc.TranslationProviderService", "true")],
        "Unexpected service set",
    )
    need(
        [node.get(ANDROID + "name") for node in services[0].findall("intent-filter/action")] == PROVIDER_ACTIONS,
        "Unexpected translation service action",
    )
    activities = {
        node.get(ANDROID + "name"): node.get(ANDROID + "exported")
        for node in app.findall("activity")
    }
    need(activities == {
        "dev.davidv.translator.ipc.ProviderAccessActivity": "false",
        "dev.davidv.translator.ipc.ProviderOnboardingActivity": "true",
        "dev.davidv.translator.privacy.HardenedActivity": "true",
        "dev.davidv.translator.privacy.ImportActivity": "true",
        "dev.davidv.translator.ui.ModelSetupActivity": "false",
    }, "Unexpected activity set")

    with ZipFile(apk) as archive:
        asset_paths = {name for name in archive.namelist() if name.startswith("assets/") and not name.endswith("/")}
        need(asset_paths <= PRODUCTION_ASSETS, "Unexpected packaged assets; translation models must be downloaded")
        libraries = [PurePosixPath(path) for path in archive.namelist() if path.startswith("lib/") and path.endswith(".so")]
        need({path.parts[1] for path in libraries} == {"arm64-v8a"}, "Unexpected native ABI")
        need("libbindings.so" in {path.name for path in libraries}, "Translation library missing")
        need("libmodel_converter.so" not in {path.name for path in libraries}, "Legacy converter present")
        need("assets/model-policy.json" in asset_paths, "Approved model policy missing")
        policy = archive.read("assets/model-policy.json")
        need(policy == (ROOT / "app/src/hardened/assets/model-policy.json").read_bytes(),
             "Packaged policy differs from the reviewed policy")
        discovery = json.loads((ROOT / "tooling/models/translation-index.json").read_bytes())
        expected_routes = {
            tuple("zh-Hant" if entry[key] == "zh_hant" else entry[key] for key in ("from", "to"))
            for entry in discovery["packs"].values()
        }
        packs = json.loads(policy)["packs"]
        need(len(packs) == len(expected_routes) and {(pack["source"], pack["target"]) for pack in packs} == expected_routes,
             "Packaged policy must cover every direction from the pinned catalog")
        need("assets/third-party-notices.txt.gzip" in archive.namelist(), "Third-party notices missing")


if __name__ == "__main__":
    check(Path(sys.argv[1]))
