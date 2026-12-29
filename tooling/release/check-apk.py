"""Check the package and manifest of the Collieglot production APK."""

import json
import os
from pathlib import Path, PurePosixPath
import re
import subprocess
import sys
import unicodedata
from xml.etree import ElementTree
from zipfile import ZipFile

ANDROID = "{http://schemas.android.com/apk/res/android}"
ROOT = Path(__file__).resolve().parents[2]
PACKAGE = "org.collieglot.translator"
COLLIE_PACKAGE = "im.collie.app"
TRAILBLAZER_PACKAGE = "im.collie.app.trailblazer"
PROVIDER_ACTIONS = [
    "org.collie.translation.ipc.v1.action.TRANSLATE",
    "org.collie.translation.ipc.v2.action.TRANSLATE",
]
REQUIRED_PERMISSIONS = {
    "android.permission.INTERNET",
    "android.permission.CAMERA",
    "android.permission.FOREGROUND_SERVICE",
    "android.permission.POST_NOTIFICATIONS",
}
ALLOWED_PERMISSIONS = REQUIRED_PERMISSIONS | {
    "android.permission.RECORD_AUDIO",
    "android.permission.WRITE_EXTERNAL_STORAGE",
    "android.permission.READ_EXTERNAL_STORAGE",
    "android.permission.MANAGE_EXTERNAL_STORAGE",
    "android.permission.FOREGROUND_SERVICE_SPECIAL_USE",
    "android.permission.FOREGROUND_SERVICE_DATA_SYNC",
    "android.permission.FOREGROUND_SERVICE_MEDIA_PROJECTION",
    "android.permission.SYSTEM_ALERT_WINDOW",
    "android.permission.RECEIVE_BOOT_COMPLETED",
    "android.permission.FLASHLIGHT",
    "android.permission.WAKE_LOCK",
    PACKAGE + ".DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION",
}
REQUIRED_ACTIVITIES = {
    "dev.davidv.translator.MainActivity": "true",
    "dev.davidv.translator.ProcessTextActivity": "true",
    "dev.davidv.translator.BubbleActivity": "false",
    "dev.davidv.translator.browser.BrowserActivity": "false",
    "dev.davidv.translator.ipc.ProviderAccessActivity": "false",
    "dev.davidv.translator.ipc.ProviderOnboardingActivity": "true",
    "dev.davidv.translator.privacy.HardenedActivity": "false",
    "dev.davidv.translator.privacy.ImportActivity": "false",
    "dev.davidv.translator.ui.ModelSetupActivity": "false",
    "dev.davidv.translator.TranslatorTtsDataActivity": "true",
    "dev.davidv.translator.TranslatorTtsSettingsRelayActivity": "true",
    "dev.davidv.translator.screenTranslate.ScreenCaptureRequestActivity": "false",
}
REQUIRED_SERVICES = {
    "dev.davidv.translator.ipc.TranslationProviderService": "true",
    "dev.davidv.translator.screenTranslate.ScreenTranslateService": "false",
    "dev.davidv.translator.DownloadService": "false",
    "dev.davidv.translator.models.ModelDownloadService": "false",
    "dev.davidv.translator.DocumentTranslationService": "false",
    "dev.davidv.translator.TranslationApiService": "false",
    "dev.davidv.translator.QuickTranslateTileService": "true",
    "dev.davidv.translator.screenTranslate.LiveScreenTileService": "true",
    "dev.davidv.translator.TranslatorTtsService": "true",
    "dev.davidv.translator.accessibilityOverlay.TranslatorAccessibilityService": "true",
    "dev.davidv.translator.assistantOverlay.TranslatorVoiceInteractionService": "true",
    "dev.davidv.translator.assistantOverlay.TranslatorVoiceInteractionSessionService": "true",
    "dev.davidv.translator.assistantOverlay.TranslatorRecognitionService": "true",
}
OPTIONAL_ONLY_FEATURES = {
    "android.hardware.microphone",
}
ALLOWED_EXPORTED_COMPONENTS = {
    "activity": {name for name, exported in REQUIRED_ACTIVITIES.items() if exported == "true"},
    "activity-alias": {"dev.davidv.translator.MainActivityBrowser"},
    "service": {name for name, exported in REQUIRED_SERVICES.items() if exported == "true"},
    "receiver": {
        "dev.davidv.translator.BootReceiver",
        "androidx.profileinstaller.ProfileInstallReceiver",
    },
    "provider": set(),
}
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


def is_component_exported(node):
    exported = node.get(ANDROID + "exported")
    if exported is not None:
        return exported.lower() == "true"
    return node.find("intent-filter") is not None


def expected_production_version(root=ROOT, abi="arm64-v8a"):
    gradle = (root / "app/build.gradle.kts").read_text(encoding="utf-8")
    name_match = re.search(
        r'versionName\s*=\s*if\s*\(\s*collieglotProduction\s*\)\s*"([^"]+)"\s*else\b',
        gradle,
    )
    need(name_match is not None, "Missing collieglotProduction versionName in app/build.gradle.kts")
    code_match = re.search(
        r'versionCode\s*=\s*if\s*\(\s*collieglotProduction\s*\)\s*(\d+)\s*else\b',
        gradle,
    )
    need(code_match is not None, "Missing collieglotProduction versionCode in app/build.gradle.kts")
    abi_match = re.search(rf'"{re.escape(abi)}"\s+to\s+(\d+)', gradle)
    need(abi_match is not None, f"Missing {abi} ABI offset in app/build.gradle.kts")
    version_code = str(int(code_match.group(1)) * 10 + int(abi_match.group(1)))
    return name_match.group(1), version_code


def check_manifest(manifest, root=ROOT):
    expected_version_name, expected_version_code = expected_production_version(root)
    need(manifest.get("package") == PACKAGE, "Unexpected package")
    need(manifest.get(ANDROID + "versionName") == expected_version_name, "Unexpected version name")
    version_code = manifest.get(ANDROID + "versionCode")
    need(version_code == expected_version_code, "Unexpected version code")
    changelog = root / f"fastlane/metadata/android/en-US/changelogs/{version_code}.txt"
    need(changelog.is_file(), f"Missing F-Droid changelog: {changelog.relative_to(root)}")
    changelog_text = changelog.read_text(encoding="utf-8").strip()
    need(
        0 < len(changelog_text) <= 500
        and not any(unicodedata.category(c) == "Cc" and c not in "\n\r\t" for c in changelog_text),
        f"Invalid F-Droid changelog: {changelog.relative_to(root)}",
    )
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
    need(REQUIRED_PERMISSIONS <= permissions, f"Missing required permissions: {REQUIRED_PERMISSIONS - permissions}")
    need(permissions <= ALLOWED_PERMISSIONS, f"Unexpected permissions: {permissions - ALLOWED_PERMISSIONS}")

    for node in manifest.findall("uses-feature"):
        feature_name = node.get(ANDROID + "name")
        if feature_name in OPTIONAL_ONLY_FEATURES:
            required = node.get(ANDROID + "required")
            need(
                required is not None and required.lower() == "false",
                f"Feature {feature_name} must be declared android:required=\"false\"",
            )

    queries = manifest.find("queries")
    need(queries is not None, "Queries element missing")
    queried_packages = {
        node.get(ANDROID + "name") for node in queries.findall("package")
    }
    queried_actions = {
        action.get(ANDROID + "name")
        for intent in queries.findall("intent")
        for action in intent.findall("action")
    }
    need(COLLIE_PACKAGE in queried_packages, "Collie package query missing")
    need(TRAILBLAZER_PACKAGE in queried_packages, "TrailBlazer package query missing")
    need(
        {"android.media.action.IMAGE_CAPTURE", "android.speech.action.RECOGNIZE_SPEECH"} <= queried_actions,
        "Missing upstream intent queries",
    )

    app = manifest.find("application")
    need(app is not None, "Application element missing")
    need(app.get(ANDROID + "name") == "dev.davidv.translator.HardenedTranslatorApplication",
         "Unexpected application class")
    need(app.get(ANDROID + "allowBackup") == "false", "Backup is enabled")
    need(app.get(ANDROID + "usesCleartextTraffic") == "false", "Cleartext traffic is enabled")

    services = {
        node.get(ANDROID + "name"): node
        for node in app.findall("service")
    }
    need("dev.davidv.translator.AidlTranslationService" not in services,
         "Legacy unauthenticated AIDL service must remain removed")
    for name, exported in REQUIRED_SERVICES.items():
        node = services.get(name)
        need(node is not None and node.get(ANDROID + "exported") == exported,
             f"Unexpected state for service {name}")
    provider_service = services["dev.davidv.translator.ipc.TranslationProviderService"]
    need(
        [node.get(ANDROID + "name") for node in provider_service.findall("intent-filter/action")] == PROVIDER_ACTIONS,
        "Unexpected translation service action",
    )

    activities = {
        node.get(ANDROID + "name"): node.get(ANDROID + "exported")
        for node in app.findall("activity")
    }
    for name, exported in REQUIRED_ACTIVITIES.items():
        need(activities.get(name) == exported, f"Unexpected state for activity {name}: {activities.get(name)}")
    need("dev.davidv.translator.ui.components.AppCropActivity" in activities, "AppCropActivity missing")
    need("dev.davidv.translator.ui.components.DocAlignActivity" in activities, "DocAlignActivity missing")

    aliases = {
        node.get(ANDROID + "name"): node
        for node in app.findall("activity-alias")
    }
    browser_alias = aliases.get("dev.davidv.translator.MainActivityBrowser")
    need(browser_alias is not None and browser_alias.get(ANDROID + "enabled") == "false",
         "MainActivityBrowser alias must stay disabled by default")

    for tag, allowed in ALLOWED_EXPORTED_COMPONENTS.items():
        exported_names = {
            node.get(ANDROID + "name") or "<unnamed>"
            for node in app.findall(tag)
            if is_component_exported(node)
        }
        unexpected = exported_names - allowed
        need(not unexpected, f"Unexpected exported {tag} components: {sorted(unexpected)}")


def check_speech_policy(policy_data, catalog_data):
    expected = {}
    for pack_id, pack in catalog_data.get("packs", {}).items():
        if pack.get("feature") != "asr" and not pack_id.startswith("support-asr"):
            continue
        files = pack.get("files", [])
        need(len(files) == 1, f"Expected single file in speech pack {pack_id}")
        item = files[0]
        expected[pack_id] = (item["role"], item["installPath"], item["url"], item["sizeBytes"])
    need(bool(expected), "Catalog index contains no speech entries")
    speech = policy_data.get("speech")
    need(isinstance(speech, list), "Packaged policy is missing pinned speech assets")
    actual = {
        item["id"]: (item["role"], item["installPath"], item["url"], item["wire"]["length"])
        for item in speech
    }
    need(
        len(speech) == len(expected) and actual == expected,
        "Packaged policy speech entries must exactly cover every speech asset from index_v7.json",
    )


def check(apk):
    sdk = Path(os.environ["ANDROID_HOME"])
    analyzer = sdk / "cmdline-tools/latest/bin/apkanalyzer"
    aapt = sdk / "build-tools/35.0.0/aapt2"
    manifest = ElementTree.fromstring(
        subprocess.check_output([analyzer, "manifest", "print", apk])
    )
    badging = subprocess.check_output([aapt, "dump", "badging", apk], text=True).splitlines()
    need("application-label:'Collieglot'" in badging, "Unexpected application label")
    check_manifest(manifest)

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
        policy_data = json.loads(policy)
        packs = policy_data["packs"]
        need(len(packs) == len(expected_routes) and {(pack["source"], pack["target"]) for pack in packs} == expected_routes,
             "Packaged policy must cover every direction from the pinned catalog")
        catalog_data = json.loads(archive.read("assets/index_v7.json"))
        check_speech_policy(policy_data, catalog_data)
        need("assets/third-party-notices.txt.gzip" in archive.namelist(), "Third-party notices missing")


if __name__ == "__main__":
    check(Path(sys.argv[1]))
