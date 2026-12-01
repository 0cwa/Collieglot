"""Check the package and manifest of the first Collieglot production APK."""

import os
from pathlib import Path, PurePosixPath
import subprocess
import sys
from xml.etree import ElementTree
from zipfile import ZipFile

ANDROID = "{http://schemas.android.com/apk/res/android}"
PACKAGE = "org.collieglot.translator"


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
    need(manifest.get(ANDROID + "versionName") == "0.1.0", "Unexpected version name")
    need(manifest.get(ANDROID + "versionCode") == "12", "Unexpected version code")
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
    need(permissions == {PACKAGE + ".DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION"}, "Unexpected permissions")
    need(manifest.find("queries") is None, "Package queries are present")

    app = manifest.find("application")
    need(app is not None and app.get(ANDROID + "allowBackup") == "false", "Backup is enabled")
    excluded = {"activity-alias", "provider", "receiver", "service"}
    need(all(node.tag not in excluded for node in app), "Unexpected app components")
    activities = {
        node.get(ANDROID + "name"): node.get(ANDROID + "exported")
        for node in app.findall("activity")
    }
    need(activities == {
        "dev.davidv.translator.privacy.HardenedActivity": "true",
        "dev.davidv.translator.privacy.ImportActivity": "true",
        "dev.davidv.translator.ui.ModelSetupActivity": "false",
    }, "Unexpected activity set")

    with ZipFile(apk) as archive:
        libraries = [PurePosixPath(path) for path in archive.namelist() if path.startswith("lib/") and path.endswith(".so")]
        need({path.parts[1] for path in libraries} == {"arm64-v8a"}, "Unexpected native ABI")
        need("libbindings.so" in {path.name for path in libraries}, "Translation library missing")
        need("libmodel_converter.so" not in {path.name for path in libraries}, "Legacy converter present")
        need("assets/model-policy.json" in archive.namelist(), "Approved model policy missing")
        need("assets/third-party-notices.txt.gzip" in archive.namelist(), "Third-party notices missing")


if __name__ == "__main__":
    check(Path(sys.argv[1]))
