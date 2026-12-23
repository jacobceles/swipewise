"""Offline regression tests: python3 -m unittest discover -s tool -p 'test_*.py'."""

import contextlib
import io
import json
import subprocess
import sys
import tempfile
import unittest
import zipfile
from pathlib import Path
from xml.etree import ElementTree
from unittest.mock import patch

import os
import prepare_github_release as prepare
import verify_release_apk as gate

_orig_exists = os.path.exists


class PrepareReleaseTest(unittest.TestCase):
    def test_only_published_production_version_is_accepted(self):
        release = {
            "releaseLifecycleState": "RELEASE_LIFECYCLE_STATE_PUBLISHED",
            "activeArtifacts": [{"versionCode": 24}],
        }
        prepare.require_production({"releases": [release]}, 24)
        for data in ({}, {"releases": [release | {"activeArtifacts": []}]},
                     {"releases": [release | {"activeArtifacts": [{"versionCode": 23}]}]},
                     {"releases": [release | {"releaseLifecycleState": "DRAFT"}]}):
            with self.subTest(data=data), self.assertRaises(ValueError):
                prepare.require_production(data, 24)

    def test_universal_requires_exactly_one_pinned_signer(self):
        artifact = {"certificateSha256Hash": prepare.PLAY_CERT_SHA256,
                    "generatedUniversalApk": {"downloadId": "example"}}
        self.assertEqual(prepare.select_universal({"generatedApks": [artifact]}), artifact)
        for artifacts in ([], [artifact, artifact], [artifact | {"certificateSha256Hash": "wrong"}],
                          [artifact | {"generatedUniversalApk": {}}]):
            with self.subTest(artifacts=artifacts), self.assertRaises(ValueError):
                prepare.select_universal({"generatedApks": artifacts})

    def test_apk_identity_and_actual_signer_are_checked(self):
        badging = f"package: name='{prepare.PACKAGE}' versionCode='24' versionName='1.0.14'"
        signer = f"Signer #1 certificate SHA-256 digest: {prepare.PLAY_CERT_SHA256}"
        prepare.verify_identity(badging, signer, "1.0.14", 24)
        for text, cert in ((badging.replace(prepare.PACKAGE, 'wrong'), signer),
                           (badging.replace("'24'", "'23'"), signer),
                           (badging.replace('1.0.14', '1.0.13'), signer),
                           (badging, signer.replace(prepare.PLAY_CERT_SHA256, 'bad')),
                           (badging, signer + "\nSigner #2 certificate SHA-256 digest: bad")):
            with self.subTest(text=text, cert=cert), self.assertRaises(ValueError):
                prepare.verify_identity(text, cert, "1.0.14", 24)

    def test_detects_injected_play_licensing(self):
        with tempfile.TemporaryDirectory() as directory:
            apk = Path(directory) / "app.apk"
            for dex, expected in ((b"normal app", False), (b"com/pairip/licensecheck/LicenseClient", True)):
                with zipfile.ZipFile(apk, "w") as archive:
                    archive.writestr("classes2.dex", dex)
                self.assertEqual(prepare.has_play_licensing(apk), expected)

    def test_find_build_tools_picks_newest_version_under_sdk_root(self):
        with tempfile.TemporaryDirectory() as directory:
            for version in ("33.0.2", "34.0.0"):
                (Path(directory) / "build-tools" / version).mkdir(parents=True)
            with patch.dict(os.environ, {"ANDROID_HOME": directory}):
                self.assertEqual(prepare.find_build_tools(), Path(directory) / "build-tools" / "34.0.0")


class NotesOnlyPublicationTest(unittest.TestCase):
    def setUp(self):
        self.calls = []
        self.releases = {"releases": []}
        self.provider_error = None

    def run_command(self, *args):
        self.calls.append(args)
        if args[:2] == ("git", "rev-parse"):
            return "a" * 40
        if args[:2] == ("git", "show"):
            if args[2].endswith(":pubspec.yaml"):
                return "version: 1.0.22+32\n"
            if args[2].endswith(":release-notes.json"):
                return json.dumps([{"language": "en-US", "text": "Synthetic release"}])
        if args[:4] == ("gplay", "tracks", "releases", "list"):
            if self.provider_error:
                raise self.provider_error
            return json.dumps(self.releases)
        if args[:2] in (("git", "tag"), ("git", "push"), ("gh", "release")):
            return ""
        raise AssertionError(f"Unexpected command: {args}")

    def invoke(self, publish=True):
        with tempfile.TemporaryDirectory() as directory:
            argv = ["prepare_github_release.py", "--no-apk", "--output",
                    str(Path(directory) / "release")]
            if publish:
                argv.append("--publish")
            with patch.object(sys, "argv", argv), \
                    patch.object(prepare, "run", side_effect=self.run_command), \
                    contextlib.redirect_stdout(io.StringIO()):
                result = prepare.main()
            self.notes = (Path(directory) / "release/RELEASE_NOTES.md").read_text()
            return result

    def assert_no_publication(self):
        self.assertFalse(any(
            call[:2] in (("git", "tag"), ("git", "push"), ("gh", "release"))
            for call in self.calls
        ), self.calls)

    def test_notes_only_publish_refuses_missing_wrong_or_draft_production(self):
        cases = [{}, {"releases": []}]
        for state, code in [("RELEASE_LIFECYCLE_STATE_PUBLISHED", 31), ("DRAFT", 32)]:
            cases.append({"releases": [{
                "releaseLifecycleState": state,
                "activeArtifacts": [{"versionCode": code}],
            }]})
        for releases in cases:
            with self.subTest(releases=releases):
                self.calls.clear()
                self.releases = releases
                with self.assertRaisesRegex(ValueError, "active published production"):
                    self.invoke()
                self.assert_no_publication()

    def test_notes_only_publish_refuses_provider_failure_before_side_effects(self):
        self.provider_error = subprocess.CalledProcessError(1, ["gplay"])
        with self.assertRaises(subprocess.CalledProcessError):
            self.invoke()
        self.assert_no_publication()

    def test_notes_only_publish_checks_production_before_tag_or_push(self):
        self.releases = {"releases": [{
            "releaseLifecycleState": "RELEASE_LIFECYCLE_STATE_PUBLISHED",
            "activeArtifacts": [{"versionCode": 32}],
        }]}
        self.assertEqual(self.invoke(), 0)
        checks = [i for i, call in enumerate(self.calls) if call[0] == "gplay"]
        self.assertEqual(len(checks), 1)
        writes = [i for i, call in enumerate(self.calls)
                  if call[:2] in (("git", "tag"), ("git", "push"), ("gh", "release"))]
        self.assertEqual(len(writes), 3)
        self.assertTrue(all(checks[0] < i for i in writes))

    def test_refuses_mismatched_version_code_and_output_inside_checkout(self):
        root = Path(prepare.__file__).resolve().parents[1]
        outputs = []
        self.addCleanup(lambda: [__import__("shutil").rmtree(o, ignore_errors=True) for o in outputs])
        for extra in (["--version-code", "99"],
                      ["--output", str(root / "release-output-inside-checkout")]):
            with self.subTest(extra=extra):
                outputs.append(root / "release-output-inside-checkout")
                argv = ["prepare_github_release.py", "--no-apk", *extra]
                if "--output" not in extra:
                    argv += ["--output", str(Path(tempfile.gettempdir()) / "swipewise-test-never-created")]
                with patch.object(sys, "argv", argv), \
                        patch.object(prepare, "run", side_effect=self.run_command), \
                        self.assertRaises(ValueError):
                    prepare.main()
                self.assert_no_publication()
        self.assertFalse(outputs[0].exists())

    def test_notes_only_preview_needs_no_provider_or_publication(self):
        self.assertEqual(self.invoke(publish=False), 0)
        # The release title already names the version.
        self.assertTrue(self.notes.startswith("Synthetic release\n"), self.notes)
        self.assertFalse(any(call[0] == "gplay" for call in self.calls))
        self.assert_no_publication()


class PlayApkScanUsesSourceRefTest(unittest.TestCase):
    def test_scan_gets_credential_files_from_source_ref_not_working_tree(self):
        calls = []

        def run_command(*args):
            calls.append(args)
            if args[:2] == ("git", "rev-parse"):
                return "b" * 40
            if args[:2] == ("git", "show"):
                path = args[2].split(":", 1)[1]
                return {"pubspec.yaml": "version: 1.0.22+32\n",
                        "release-notes.json": json.dumps([{"language": "en-US", "text": "x"}]),
                        "keys.free.json": "REF-KEYS",
                        "android/app/google-services.json": "REF-GS"}[path]
            if args[0] == "gplay" and args[1] == "generated-apks" and args[2] == "download":
                out = Path(args[args.index("--output") + 1])
                (out / "dl.apk").write_bytes(b"x")
                return json.dumps({"path": str(out / "dl.apk"), "downloaded": True})
            if args[0] == "gplay":
                return "{}"
            if args[0] == sys.executable:
                return "scan ok"
            return ""

        with tempfile.TemporaryDirectory() as directory:
            tools = Path(directory) / "bt"
            tools.mkdir()
            for name in ("aapt", "apksigner"):
                (tools / name).write_text("")
            argv = ["prepare_github_release.py", "--build-tools", str(tools),
                    "--output", str(Path(directory) / "release")]
            seen = {}

            def capture(*args):
                if args and args[0] == sys.executable:
                    keys, gs = Path(args[2]), Path(args[args.index("--google-services") + 1])
                    seen["keys"], seen["gs"] = keys.read_text(), gs.read_text()
                    seen["args"] = args
                return run_command(*args)

            with patch.object(sys, "argv", argv), \
                    patch.object(prepare, "run", side_effect=capture), \
                    patch.object(prepare, "require_production"), \
                    patch.object(prepare, "select_universal",
                                 return_value={"generatedUniversalApk": {"downloadId": "d"}}), \
                    patch.object(prepare, "verify_identity"), \
                    patch.object(prepare, "has_play_licensing", return_value=False), \
                    contextlib.redirect_stdout(io.StringIO()):
                self.assertEqual(prepare.main(), 0)
            notes = (Path(directory) / "release/RELEASE_NOTES.md").read_text()
        self.assertTrue(notes.startswith("x\n"), notes)
        self.assertEqual(seen["keys"], "REF-KEYS")
        self.assertEqual(seen["gs"], "REF-GS")
        self.assertNotIn("keys.free.json", seen["args"])


class DefaultOutputTest(unittest.TestCase):
    def test_download_is_accepted_when_the_temp_folder_is_a_symlink(self):
        # macOS: /var/folders/... is really /private/var/folders/...
        class Accepted(Exception):
            pass

        def run_command(*args):
            if args[:2] == ("git", "rev-parse"):
                return "b" * 40
            if args[:2] == ("git", "show"):
                return ("version: 1.0.22+32\n" if args[2].endswith("pubspec.yaml")
                        else json.dumps([{"language": "en-US", "text": "x"}]))
            if args[:3] == ("gplay", "generated-apks", "download"):
                apk = Path(args[args.index("--output") + 1]) / "dl.apk"
                apk.write_bytes(b"x")
                return json.dumps({"path": str(apk), "downloaded": True})
            if args[0] == "gplay":
                return "{}"
            raise Accepted(args[0])

        with tempfile.TemporaryDirectory() as directory:
            tools, real, link = (Path(directory) / n for n in ("bt", "real", "link"))
            tools.mkdir()
            real.mkdir()
            link.symlink_to(real)
            for name in ("aapt", "apksigner"):
                (tools / name).write_text("")
            argv = ["prepare_github_release.py", "--build-tools", str(tools)]
            with patch.object(sys, "argv", argv), \
                    patch.object(prepare, "run", side_effect=run_command), \
                    patch.object(prepare.tempfile, "mkdtemp", return_value=str(link)), \
                    patch.object(prepare, "require_production"), \
                    patch.object(prepare, "select_universal",
                                 return_value={"generatedUniversalApk": {"downloadId": "d"}}), \
                    contextlib.redirect_stdout(io.StringIO()), \
                    self.assertRaises(Accepted) as reached:
                prepare.main()
        self.assertIn("apksigner", str(reached.exception))


class ReleaseGateTest(unittest.TestCase):
    def run_gate(self, directory, overrides=None, blobs=None, input_only=False, declared=()):
        keys = Path(directory) / "keys.json"
        keys.write_text(json.dumps({"PLACES_PROXY_URL": "https://example.com/places",
                                    "R2_BASE_URL": "https://example.com", **(overrides or {})}))
        apk = Path(directory) / "downloaded.apk"
        with zipfile.ZipFile(apk, "w") as archive:
            for index, blob in enumerate(blobs or ["\n".join(gate.MUST_BE_PRESENT.values()).encode()]):
                archive.writestr(f"lib/{index}.so", blob)
        argv = ["verify_release_apk.py", str(keys), "--apk", str(apk)]
        if input_only:
            argv.append("--input-only")
        with patch.object(sys, "argv", argv), patch.object(gate, "google_services_keys", return_value=set(declared)), \
                patch.object(gate, "EXPECTED_KEYSET_SHA256", gate.keyset_digest(set())), \
                patch.object(gate.os.path, "exists", side_effect=lambda p: p != "keys.pro.json" and _orig_exists(p)), \
                contextlib.redirect_stdout(io.StringIO()):
            return gate.main()

    def test_external_apk_path_is_scanned(self):
        with tempfile.TemporaryDirectory() as directory:
            self.assertEqual(self.run_gate(directory), 0)
            for needle in ("FIApiAUTH", "AIza" + "x" * 35):
                blobs = [("\n".join(gate.MUST_BE_PRESENT.values()) + needle).encode()]
                self.assertEqual(self.run_gate(directory, blobs=blobs), 1)

    def test_empty_binary_fails_presence_checks(self):
        with tempfile.TemporaryDirectory() as directory:
            self.assertNotEqual(self.run_gate(directory, blobs=[b"empty"]), 0)

    def test_rejects_debug_tokens_pro_override_and_credentials(self):
        with tempfile.TemporaryDirectory() as directory:
            for key in ("SOPHTRON_USER_ID", "SOPHTRON_ACCESS_KEY", "SOPHTRON_CUSTOMER_SALT",
                        "GOOGLE_PLACES_KEY", "APP_CHECK_DEBUG_TOKEN", "SWIPEWISE_PRO"):
                with self.subTest(key=key):
                    self.assertEqual(self.run_gate(directory, {key: "true"}, input_only=True), 1)
            self.assertEqual(self.run_gate(directory, {"SWIPEWISE_PRO": "false"}, input_only=True), 0)

    def test_missing_required_config_fails(self):
        with tempfile.TemporaryDirectory() as directory:
            for key in gate.REQUIRED_KEYS:
                with self.subTest(key=key):
                    self.assertEqual(self.run_gate(directory, {key: ""}, input_only=True), 1)

    def test_changed_firebase_key_set_fails_even_when_the_apk_is_clean(self):
        with tempfile.TemporaryDirectory() as directory:
            self.assertEqual(self.run_gate(directory, input_only=True, declared={"AIza" + "y" * 35}), 1)
            self.assertEqual(self.run_gate(directory, input_only=True), 0)

    def test_utf16_strings_are_scanned(self):
        with tempfile.TemporaryDirectory() as directory:
            text = "\n".join(gate.MUST_BE_PRESENT.values())
            self.assertEqual(self.run_gate(directory, blobs=[text.encode('utf-16-le')]), 0)
            self.assertEqual(self.run_gate(directory, blobs=[(text + 'FIApiAUTH').encode('utf-16-le')]), 1)


class AndroidBackup(unittest.TestCase):
    """The privacy policy says the wallet stays on the phone unless backed up."""

    NS = "{http://schemas.android.com/apk/res/android}"
    MAIN = Path(__file__).resolve().parents[1] / "android/app/src/main"

    def test_android_copies_none_of_the_app_data(self):
        app = ElementTree.parse(self.MAIN / "AndroidManifest.xml").find("application")
        self.assertEqual(app.get(self.NS + "allowBackup"), "false")
        self.assertEqual(
            app.get(self.NS + "dataExtractionRules"), "@xml/data_extraction_rules"
        )
        rules = ElementTree.parse(self.MAIN / "res/xml/data_extraction_rules.xml")
        areas = {"root", "file", "database", "sharedpref", "external"}
        areas |= {f"device_{a}" for a in areas - {"external"}}
        for mode in ("cloud-backup", "device-transfer"):
            with self.subTest(mode):
                section = rules.find(mode)
                self.assertEqual({e.tag for e in section}, {"exclude"})
                self.assertEqual(
                    {e.get("domain") for e in section if e.get("path") == "."}, areas
                )


if __name__ == "__main__":
    unittest.main()
