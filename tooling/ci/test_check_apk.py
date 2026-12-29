"""Unit tests for tooling/release/check-apk.py manifest checks."""

import importlib.util
from pathlib import Path
import tempfile
import unittest
from xml.etree import ElementTree

ROOT = Path(__file__).resolve().parents[2]
SPEC = importlib.util.spec_from_file_location("check_apk", ROOT / "tooling/release/check-apk.py")
check_apk = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(check_apk)

ANDROID = check_apk.ANDROID


def make_valid_manifest(version_name=None, version_code=None):
    default_name, default_code = check_apk.expected_production_version(ROOT)
    manifest = ElementTree.Element(
        "manifest",
        {
            "package": check_apk.PACKAGE,
            ANDROID + "versionName": version_name or default_name,
            ANDROID + "versionCode": version_code or default_code,
        },
    )
    ElementTree.SubElement(
        manifest,
        "uses-sdk",
        {ANDROID + "minSdkVersion": "23", ANDROID + "targetSdkVersion": "36"},
    )
    ElementTree.SubElement(
        manifest,
        "uses-feature",
        {ANDROID + "name": "android.hardware.camera", ANDROID + "required": "false"},
    )
    for perm in sorted(check_apk.REQUIRED_PERMISSIONS):
        ElementTree.SubElement(manifest, "uses-permission", {ANDROID + "name": perm})

    queries = ElementTree.SubElement(manifest, "queries")
    ElementTree.SubElement(queries, "package", {ANDROID + "name": check_apk.COLLIE_PACKAGE})
    ElementTree.SubElement(queries, "package", {ANDROID + "name": check_apk.TRAILBLAZER_PACKAGE})
    for action in ("android.media.action.IMAGE_CAPTURE", "android.speech.action.RECOGNIZE_SPEECH"):
        intent = ElementTree.SubElement(queries, "intent")
        ElementTree.SubElement(intent, "action", {ANDROID + "name": action})

    app = ElementTree.SubElement(
        manifest,
        "application",
        {
            ANDROID + "name": "dev.davidv.translator.HardenedTranslatorApplication",
            ANDROID + "allowBackup": "false",
            ANDROID + "usesCleartextTraffic": "false",
        },
    )
    for name, exported in check_apk.REQUIRED_ACTIVITIES.items():
        ElementTree.SubElement(app, "activity", {ANDROID + "name": name, ANDROID + "exported": exported})
    ElementTree.SubElement(app, "activity", {ANDROID + "name": "dev.davidv.translator.ui.components.AppCropActivity"})
    ElementTree.SubElement(app, "activity", {ANDROID + "name": "dev.davidv.translator.ui.components.DocAlignActivity"})
    ElementTree.SubElement(
        app,
        "activity-alias",
        {
            ANDROID + "name": "dev.davidv.translator.MainActivityBrowser",
            ANDROID + "exported": "true",
            ANDROID + "enabled": "false",
        },
    )
    for name, exported in check_apk.REQUIRED_SERVICES.items():
        node = ElementTree.SubElement(app, "service", {ANDROID + "name": name, ANDROID + "exported": exported})
        if name == "dev.davidv.translator.ipc.TranslationProviderService":
            for action in check_apk.PROVIDER_ACTIONS:
                filt = ElementTree.SubElement(node, "intent-filter")
                ElementTree.SubElement(filt, "action", {ANDROID + "name": action})
    ElementTree.SubElement(
        app,
        "receiver",
        {ANDROID + "name": "dev.davidv.translator.BootReceiver", ANDROID + "exported": "true"},
    )
    ElementTree.SubElement(
        app,
        "receiver",
        {ANDROID + "name": "dev.davidv.translator.TapToTranslateDismissReceiver", ANDROID + "exported": "false"},
    )
    ElementTree.SubElement(
        app,
        "provider",
        {ANDROID + "name": "androidx.core.content.FileProvider", ANDROID + "exported": "false"},
    )
    return manifest


class CheckApkManifestTest(unittest.TestCase):
    def test_valid_manifest_passes(self):
        check_apk.check_manifest(make_valid_manifest())

    def test_derives_expected_version_from_gradle_and_rejects_mismatches(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            gradle = root / "app/build.gradle.kts"
            gradle.parent.mkdir(parents=True)
            gradle.write_text(
                'val abiCodes = mapOf("armeabi-v7a" to 1, "arm64-v8a" to 2)\n'
                'versionCode = if (collieglotProduction) 9 else 40\n'
                'versionName = if (collieglotProduction) "1.2.3-4" else "1.2.3"\n',
                encoding="utf-8",
            )
            changelog = root / "fastlane/metadata/android/en-US/changelogs/92.txt"
            changelog.parent.mkdir(parents=True)
            changelog.write_text("Collieglot 1.2.3-4 changelog.\n", encoding="utf-8")

            self.assertEqual(check_apk.expected_production_version(root), ("1.2.3-4", "92"))
            check_apk.check_manifest(make_valid_manifest("1.2.3-4", "92"), root=root)

            with self.assertRaisesRegex(SystemExit, "Unexpected version name"):
                check_apk.check_manifest(make_valid_manifest("1.2.3-5", "92"), root=root)

            with self.assertRaisesRegex(SystemExit, "Unexpected version code"):
                check_apk.check_manifest(make_valid_manifest("1.2.3-4", "91"), root=root)

    def test_bubble_activity_must_not_be_exported(self):
        manifest = make_valid_manifest()
        app = manifest.find("application")
        for node in app.findall("activity"):
            if node.get(ANDROID + "name") == "dev.davidv.translator.BubbleActivity":
                node.set(ANDROID + "exported", "true")
        with self.assertRaisesRegex(SystemExit, "BubbleActivity"):
            check_apk.check_manifest(manifest)

    def test_model_download_service_must_not_be_exported(self):
        manifest = make_valid_manifest()
        app = manifest.find("application")
        for node in app.findall("service"):
            if node.get(ANDROID + "name") == "dev.davidv.translator.models.ModelDownloadService":
                node.set(ANDROID + "exported", "true")
        with self.assertRaisesRegex(SystemExit, "ModelDownloadService"):
            check_apk.check_manifest(manifest)

    def test_record_audio_permission_allowed(self):
        manifest = make_valid_manifest()
        ElementTree.SubElement(
            manifest,
            "uses-permission",
            {ANDROID + "name": "android.permission.RECORD_AUDIO"},
        )
        check_apk.check_manifest(manifest)

    def test_optional_microphone_feature_allowed(self):
        manifest = make_valid_manifest()
        ElementTree.SubElement(
            manifest,
            "uses-feature",
            {ANDROID + "name": "android.hardware.microphone", ANDROID + "required": "false"},
        )
        check_apk.check_manifest(manifest)

    def test_required_microphone_feature_rejected(self):
        for attrs in (
            {ANDROID + "name": "android.hardware.microphone", ANDROID + "required": "true"},
            {ANDROID + "name": "android.hardware.microphone"},
        ):
            with self.subTest(attrs=attrs):
                manifest = make_valid_manifest()
                ElementTree.SubElement(manifest, "uses-feature", attrs)
                with self.assertRaisesRegex(SystemExit, "android.hardware.microphone"):
                    check_apk.check_manifest(manifest)

    def test_speech_policy_coverage(self):
        import json

        policy = json.loads((ROOT / "app/src/hardened/assets/model-policy.json").read_text())
        catalog = json.loads((ROOT / "app/src/main/assets/index_v7.json").read_text())
        check_apk.check_speech_policy(policy, catalog)

        missing_speech = dict(policy)
        missing_speech.pop("speech")
        with self.assertRaisesRegex(SystemExit, "missing pinned speech"):
            check_apk.check_speech_policy(missing_speech, catalog)

        truncated = dict(policy, speech=policy["speech"][:-1])
        with self.assertRaisesRegex(SystemExit, "speech entries"):
            check_apk.check_speech_policy(truncated, catalog)

    def test_missing_collie_or_trailblazer_query_rejected(self):
        for missing_pkg, expected_msg in (
            (check_apk.COLLIE_PACKAGE, "Collie package query missing"),
            (check_apk.TRAILBLAZER_PACKAGE, "TrailBlazer package query missing"),
        ):
            with self.subTest(missing_pkg=missing_pkg):
                manifest = make_valid_manifest()
                queries = manifest.find("queries")
                for node in list(queries.findall("package")):
                    if node.get(ANDROID + "name") == missing_pkg:
                        queries.remove(node)
                with self.assertRaisesRegex(SystemExit, expected_msg):
                    check_apk.check_manifest(manifest)

    def test_unlisted_exported_components_rejected(self):
        for tag in ("activity", "activity-alias", "service", "receiver", "provider"):
            with self.subTest(tag=tag):
                manifest = make_valid_manifest()
                app = manifest.find("application")
                ElementTree.SubElement(
                    app,
                    tag,
                    {ANDROID + "name": f"dev.davidv.translator.Unexpected{tag.title()}", ANDROID + "exported": "true"},
                )
                with self.assertRaisesRegex(SystemExit, f"Unexpected exported {tag} components"):
                    check_apk.check_manifest(manifest)

    def test_implicitly_exported_component_rejected(self):
        manifest = make_valid_manifest()
        app = manifest.find("application")
        node = ElementTree.SubElement(
            app,
            "activity",
            {ANDROID + "name": "dev.davidv.translator.ImplicitExportActivity"},
        )
        filt = ElementTree.SubElement(node, "intent-filter")
        ElementTree.SubElement(filt, "action", {ANDROID + "name": "android.intent.action.VIEW"})
        with self.assertRaisesRegex(SystemExit, "Unexpected exported activity components"):
            check_apk.check_manifest(manifest)


if __name__ == "__main__":
    unittest.main()
