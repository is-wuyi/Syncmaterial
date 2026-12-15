#!/usr/bin/env python3
"""Regression tests for the multiversion acceptance evidence gate."""

import gzip
import importlib.util
import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch


ROOT = Path(__file__).resolve().parents[1]
SPEC = importlib.util.spec_from_file_location("verify_multiversion", ROOT / "scripts/verify_multiversion.py")
GUARD = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(GUARD)


class RegressionClassGateTest(unittest.TestCase):
    def setUp(self):
        self.baseline = {"junit": {
            "platform_min_tests": 1,
            "required_classes": {"platform": ["Required"]},
            "required_class_min_tests": {"platform": {"Required": 2}},
        }}
        self.summary = {"tests": 100, "skipped": 0, "failures": 0, "errors": 0,
                        "classes": set(), "class_tests": {}}

    def test_high_total_cannot_replace_missing_required_class(self):
        problems = GUARD.junit_issues(self.summary, self.baseline, "platform_min_tests")
        self.assertTrue(any("classes missing" in value for value in problems))

    def test_partial_required_class_cannot_pass(self):
        self.summary.update(classes={"Required"}, class_tests={"Required": 1})
        self.assertTrue(any("counts below minimum" in value
                            for value in GUARD.junit_issues(self.summary, self.baseline, "platform_min_tests")))

    def test_complete_class_passes(self):
        self.summary.update(classes={"Required"}, class_tests={"Required": 2})
        self.assertEqual([], GUARD.junit_issues(self.summary, self.baseline, "platform_min_tests"))

    def test_skipped_regressions_never_pass(self):
        self.summary.update(classes={"Required"}, class_tests={"Required": 2}, skipped=1)
        self.assertTrue(GUARD.junit_issues(self.summary, self.baseline, "platform_min_tests"))

    def test_xml_counts_actual_testcases_per_class(self):
        with tempfile.TemporaryDirectory() as directory:
            Path(directory, "TEST-Required.xml").write_text(
                '<testsuite tests="2" failures="0" errors="0" skipped="0">'
                '<testcase classname="Required" name="one" />'
                '<testcase classname="Required" name="two" />'
                '</testsuite>', encoding="utf-8")
            summary = GUARD.junit_summary(Path(directory))
        self.assertEqual(2, summary["class_tests"]["Required"])
        self.assertEqual({"Required"}, summary["classes"])

    def test_zero_test_xml_does_not_claim_class_executed(self):
        with tempfile.TemporaryDirectory() as directory:
            Path(directory, "TEST-Required.xml").write_text(
                '<testsuite name="Required" tests="0" failures="0" errors="0" skipped="0" />', encoding="utf-8")
            summary = GUARD.junit_summary(Path(directory))
        self.assertNotIn("Required", summary["classes"])
        self.assertTrue(GUARD.junit_issues(summary, self.baseline, "platform_min_tests"))


class RunLogGateTest(unittest.TestCase):
    MOD = "syncmaterial-optional-test"
    CLASS = "RequiredClient"
    LAUNCH = "[23:59:00] [main/INFO] (FabricLoader/GameProvider) Loading Minecraft 1.21.7 with Fabric Loader\n"

    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.addCleanup(self.directory.cleanup)
        self.logs = Path(self.directory.name)
        self.latest = self.logs / "latest.log"

    def tag(self, status):
        return "SYNCMATERIAL_CLIENT_TEST_%s %s %s\n" % (status, self.MOD, self.CLASS)

    def rotate(self, name, text):
        (self.logs / name).write_bytes(gzip.compress(text.encode("utf-8")))

    def problems(self, text):
        problems = []
        GUARD.validate_tags(problems, self.MOD, [self.CLASS], GUARD.client_tags(text))
        return problems

    def test_midnight_rotation_preserves_start_and_pass(self):
        self.rotate("2026-11-13-1.log.gz", self.LAUNCH + self.tag("START"))
        self.latest.write_text(self.tag("PASS"), encoding="utf-8")
        self.assertEqual([], self.problems(GUARD.run_log_text(self.latest)))

    def test_rotation_indices_are_numeric_not_lexicographic(self):
        self.rotate("2026-11-13-2.log.gz", self.LAUNCH + self.tag("START"))
        self.rotate("2026-11-13-10.log.gz", self.LAUNCH + self.tag("START"))
        self.latest.write_text(self.tag("PASS"), encoding="utf-8")
        self.assertEqual([], self.problems(GUARD.run_log_text(self.latest)))

    def test_latest_launch_never_borrows_an_old_start(self):
        self.rotate("2026-11-13-1.log.gz", self.LAUNCH + self.tag("START") + self.tag("PASS"))
        self.latest.write_text(self.LAUNCH + self.tag("PASS"), encoding="utf-8")
        self.assertIn(self.CLASS + " START=0", self.problems(GUARD.run_log_text(self.latest)))

    def test_duplicate_start_in_one_launch_still_fails(self):
        self.rotate("2026-11-13-1.log.gz", self.LAUNCH + self.tag("START"))
        self.latest.write_text(self.tag("START") + self.tag("PASS"), encoding="utf-8")
        self.assertIn(self.CLASS + " START=2", self.problems(GUARD.run_log_text(self.latest)))

    def test_rotated_fail_tag_is_not_hidden_by_latest_pass(self):
        self.rotate("2026-11-13-1.log.gz", self.LAUNCH + self.tag("START") + self.tag("FAIL"))
        self.latest.write_text(self.tag("PASS"), encoding="utf-8")
        self.assertTrue(any(tag[0] == "FAIL" for tag in GUARD.client_tags(GUARD.run_log_text(self.latest))))

    def test_debug_log_never_supplies_missing_start(self):
        (self.logs / "debug.log").write_text(self.LAUNCH + self.tag("START"), encoding="utf-8")
        self.latest.write_text(self.tag("PASS"), encoding="utf-8")
        self.assertIn(self.CLASS + " START=0", self.problems(GUARD.run_log_text(self.latest)))

    def test_missing_latest_never_uses_old_archive_as_completed_run(self):
        self.rotate("2026-11-13-1.log.gz", self.LAUNCH + self.tag("START") + self.tag("PASS"))
        self.assertEqual("", GUARD.run_log_text(self.latest))

    def test_corrupt_rotation_is_not_silently_skipped(self):
        (self.logs / "2026-11-13-1.log.gz").write_bytes(b"not a gzip log")
        self.latest.write_text(self.LAUNCH + self.tag("START") + self.tag("PASS"), encoding="utf-8")
        with self.assertRaises(OSError):
            GUARD.run_log_text(self.latest)

    def test_expanded_rotation_limit_fails_instead_of_truncating_evidence(self):
        self.rotate("2026-11-13-1.log.gz", self.LAUNCH + self.tag("START"))
        self.latest.write_text(self.tag("PASS"), encoding="utf-8")
        with patch.object(GUARD, "MAX_RUN_LOG_BYTES", 32):
            with self.assertRaisesRegex(OSError, "evidence limit"):
                GUARD.run_log_text(self.latest)

    def test_server_summary_keeps_rotated_failure(self):
        self.rotate("2026-11-13-1.log.gz", self.LAUNCH + "1 required tests failed :(\n")
        self.latest.write_text("========= 19 GAME TESTS COMPLETE IN 2s\nAll 19 required tests passed :)\n",
                               encoding="utf-8")
        self.assertIn("1 required tests failed :(", GUARD.run_log_text(self.latest))


class StaticFindingGateTest(unittest.TestCase):
    def test_new_findings_fail_even_below_global_count_limit(self):
        baseline = {"spotbugs": {"accepted_findings": {"26.2": [
            {"type": "OLD", "class": "OldClass", "count": 2}
        ]}}}
        rows = GUARD.Counter({("OLD", "OldClass"): 1, ("NEW", "NewClass"): 1})
        self.assertEqual([{"type": "NEW", "class": "NewClass", "count": 1}],
                         GUARD.new_spotbugs_findings(rows, baseline, "26.2"))

    def test_additional_same_class_findings_are_regressions(self):
        baseline = {"spotbugs": {"accepted_findings": {"26.2": [
            {"type": "OLD", "class": "OldClass", "count": 1}
        ]}}}
        rows = GUARD.Counter({("OLD", "OldClass"): 2})
        self.assertEqual(1, GUARD.new_spotbugs_findings(rows, baseline, "26.2")[0]["count"])

    def test_removed_baseline_findings_do_not_fail(self):
        baseline = {"spotbugs": {"accepted_findings": {"shared": []}}}
        self.assertEqual([], GUARD.new_spotbugs_findings(GUARD.Counter(), baseline, "shared"))


class LanguageResourceGateTest(unittest.TestCase):
    EN = {
        "greeting": "Hello %s",
        "count": "%d items",
        "prose": "Progress 100% complete",
        "coords": "%1$s [%2$d,%3$d]",
    }

    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.addCleanup(self.directory.cleanup)
        self.root = Path(self.directory.name)
        self.lang = self.root / "lang"
        self.lang.mkdir()
        self.locales = ["de_de", "en_us"]
        self.contract = {
            "directory": "lang",
            "reference": "en_us",
            "locales": list(self.locales),
            "expected_keys": sorted(self.EN),
            "placeholders": {
                "greeting": {"s": 1},
                "count": {"d": 1},
                "coords": {"s": 1, "d": 2},
            },
        }
        self.write("en_us", self.EN)
        self.write("de_de", self.EN)

    def write(self, locale, data):
        path = self.lang / (locale + ".json")
        path.write_text(json.dumps(data, ensure_ascii=False, indent=2), encoding="utf-8")

    def write_raw(self, locale, raw):
        (self.lang / (locale + ".json")).write_bytes(raw)

    def problems(self):
        return GUARD.language_resource_problems(self.root, self.contract)

    def test_real_contract_covers_all_eight_locales_and_declared_keys(self):
        baseline = json.loads((ROOT / "scripts/multiversion_baseline.json").read_text(encoding="utf-8"))
        contract = baseline["language_resources"]
        self.assertEqual(8, len(contract["locales"]))
        reference, problems = GUARD.read_language_json(ROOT / contract["directory"] / "en_us.json")
        self.assertEqual([], problems)
        self.assertEqual(set(reference), set(contract["expected_keys"]))
        self.assertEqual([], GUARD.language_resource_problems(ROOT, contract))

    def test_clean_fixture_passes(self):
        self.assertEqual([], self.problems())

    def test_bom_is_rejected(self):
        self.write_raw("de_de", b"\xef\xbb\xbf" + json.dumps(self.EN).encode("utf-8"))
        self.assertTrue(any("byte-order mark" in problem for problem in self.problems()))

    def test_duplicate_json_key_is_rejected(self):
        raw = json.dumps(self.EN)
        self.write_raw("de_de", (raw[:-1] + ', "greeting": "Hello %s"}').encode("utf-8"))
        self.assertTrue(any("duplicate keys" in problem for problem in self.problems()))

    def test_invalid_json_is_rejected(self):
        self.write_raw("de_de", b"{not json")
        self.assertTrue(any("invalid JSON" in problem for problem in self.problems()))

    def test_missing_language_file_is_rejected(self):
        (self.lang / "de_de.json").unlink()
        self.assertTrue(any("missing language files" in problem for problem in self.problems()))

    def test_unexpected_language_file_is_rejected(self):
        self.write("fr_fr", self.EN)
        self.assertTrue(any("unexpected language files" in problem for problem in self.problems()))

    def test_missing_key_is_rejected(self):
        data = dict(self.EN)
        data.pop("greeting")
        self.write("de_de", data)
        self.assertTrue(any("missing keys" in problem for problem in self.problems()))

    def test_extra_key_is_rejected(self):
        data = dict(self.EN)
        data["surplus"] = "unexpected"
        self.write("de_de", data)
        self.assertTrue(any("unexpected keys" in problem for problem in self.problems()))

    def test_placeholder_type_mismatch_is_rejected(self):
        data = dict(self.EN)
        data["count"] = "%s items"
        self.write("de_de", data)
        self.assertTrue(any("placeholder mismatch for 'count'" in problem
                            for problem in self.problems()))

    def test_placeholder_count_mismatch_is_rejected(self):
        data = dict(self.EN)
        data["greeting"] = "Hello %s %s"
        self.write("de_de", data)
        self.assertTrue(any("placeholder mismatch for 'greeting'" in problem
                            for problem in self.problems()))

    def test_contract_catches_reference_and_locale_drift_together(self):
        for locale in self.locales:
            data = dict(self.EN)
            data["greeting"] = "Hello"
            self.write(locale, data)
        self.assertTrue(any("placeholder mismatch for 'greeting'" in problem
                            for problem in self.problems()))

    def test_prose_percent_is_not_a_placeholder(self):
        for text in ("100%", "50%% complete", "Progress 100% complete",
                     "100% sure", "50%off", "%n"):
            self.assertEqual({}, dict(GUARD.language_placeholder_counts(text)))
        self.assertEqual({"s": 1, "d": 2},
                         dict(GUARD.language_placeholder_counts("%1$s %2$d %02d")))


class WP10ATestLayerGuardTest(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.addCleanup(self.directory.cleanup)
        self.root = Path(self.directory.name)

    def write(self, relative, text=""):
        path = self.root / relative
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(text, encoding="utf-8")
        return path

    def complete_build(self):
        return """
            sourceSets {
                test { java.srcDirs = [file('src/test/java'), file('src/testcommon/java')] }
                legacytest { java.srcDirs = [file('src/legacytest/java'), file('src/testcommon/java')] }
                foundationtest { java.srcDirs = [file('src/foundationtest/java'), file('src/gametestcommon/java')] }
                optionaltest { java.srcDirs = [file('src/optionaltest/java'), file('src/gametestcommon/java')] }
            }
            sourceSets.gametest.java.srcDirs = [file('src/gametest/java'), file('src/gametestcommon/java')]
            [sourceSets.test, sourceSets.legacytest, sourceSets.gametest,
             sourceSets.foundationtest, sourceSets.optionaltest].each { testSources ->
                stonecutter.tasks.configureSource(testSources)
            }
            tasks.register('legacyTest', Test) {
                testClassesDirs = sourceSets.legacytest.output.classesDirs
                classpath = sourceSets.legacytest.runtimeClasspath
            }
            loom.runs.create('foundationGameTest') { source sourceSets.foundationtest }
            loom.runs.create('foundationClientGameTest') { source sourceSets.foundationtest }
            loom.runs.create('optionalGameTest') { source sourceSets.optionaltest }
            loom.runs.create('optionalFoundationGameTest') { source sourceSets.optionaltest }
            loom.runs.create('optionalClientGameTest') { source sourceSets.optionaltest }
            loom.runs.create('optionalFoundationClientGameTest') { source sourceSets.optionaltest }
        """

    def test_clean_source_set_contract_passes(self):
        self.assertEqual([], GUARD.test_layer_source_set_problems(self.complete_build()))

    def test_foundation_or_optional_gametest_dependency_is_rejected(self):
        build = self.complete_build() + """
            tasks.named('runFoundationGameTest') {
                dependsOn tasks.named('gametestClasses')
                classpath += sourceSets.gametest.output.classesDirs
                classpath += files('build/classes/java/gametest')
            }
        """
        problems = GUARD.test_layer_source_set_problems(build)
        self.assertTrue(any("gametestClasses" in problem for problem in problems))
        self.assertTrue(any("gametest class output" in problem for problem in problems))
        self.assertTrue(any("class output" in problem for problem in problems))

    def test_foundation_and_common_reject_legacy_test_and_production_imports(self):
        self.write("src/legacytest/java/example/LegacyFixture.java", "package example; public class LegacyFixture {}")
        self.write("src/foundationtest/java/example/FoundationEntry.java", """
            package example;
            import example.LegacyFixture;
            import net.syncmaterial.syncmaterial.server.SchematicDatabase;
            public class FoundationEntry {}
        """)
        self.write("src/gametestcommon/java/example/CommonFixture.java", """
            package example;
            import net.syncmaterial.syncmaterial.network.ModNetworkHandler;
            public class CommonFixture {}
        """)
        problems = GUARD.test_import_boundary_problems(self.root)
        self.assertEqual(3, len(problems))
        self.assertTrue(any("LegacyFixture" in problem for problem in problems))
        self.assertTrue(any("SchematicDatabase" in problem for problem in problems))
        self.assertTrue(any("ModNetworkHandler" in problem for problem in problems))

    def test_foundation_production_rejects_new_legacy_reverse_dependency(self):
        self.write("shared/src/main/java/example/FoundationService.java", """
            package example;
            import net.syncmaterial.syncmaterial.server.legacy.LegacyServerContext;
            public class FoundationService {}
        """)
        self.assertEqual(GUARD.Counter({
            ("shared/src/main/java/example/FoundationService.java",
             "net.syncmaterial.syncmaterial.server.legacy.LegacyServerContext"): 1
        }), GUARD.foundation_legacy_dependencies(self.root))

    def test_legacy_container_bridge_is_owned_by_legacy(self):
        self.write("src/main/java/net/syncmaterial/syncmaterial/adapter/minecraft/LegacyContainerEvents.java", """
            package net.syncmaterial.syncmaterial.adapter.minecraft;
            import net.syncmaterial.syncmaterial.server.legacy.LegacyServerRegistry;
            public class LegacyContainerEvents {
                void changed() { LegacyServerRegistry.get(null); }
            }
        """)
        self.assertEqual(GUARD.Counter(), GUARD.foundation_legacy_dependencies(self.root))

    def test_foundation_cannot_call_the_legacy_container_bridge(self):
        source = "src/main/java/net/syncmaterial/syncmaterial/adapter/minecraft/FoundationBridgeConsumer.java"
        self.write(source, """
            package net.syncmaterial.syncmaterial.adapter.minecraft;
            public class FoundationBridgeConsumer {
                void changed() { LegacyContainerEvents.containerChanged(null, null); }
            }
        """)
        self.assertEqual(GUARD.Counter({
            (source, "net.syncmaterial.syncmaterial.adapter.minecraft.LegacyContainerEvents"): 1
        }), GUARD.foundation_legacy_dependencies(self.root))

    def test_static_facade_allowlist_does_not_cover_new_caller(self):
        target = "call:net.syncmaterial.syncmaterial.SyncMaterial.getSharedDatabase"
        for name in ("FoundationNetworkAdapter", "OtherFoundationAdapter"):
            self.write("src/main/java/example/%s.java" % name, """
                package example;
                import net.syncmaterial.syncmaterial.SyncMaterial;
                public class %s { void call() { SyncMaterial.getSharedDatabase(); } }
            """ % name)
        actual = GUARD.static_facade_findings(self.root)
        expected = GUARD.Counter({("src/main/java/example/FoundationNetworkAdapter.java", target): 1})
        self.assertEqual(GUARD.Counter({("src/main/java/example/OtherFoundationAdapter.java", target): 1}),
                         actual - expected)
        self.assertEqual(GUARD.Counter(), expected - actual)

    def test_old_jdbc_is_rejected_but_backup_copy_and_foundation_store_are_exempt(self):
        self.write("shared/src/main/java/example/FoundationOpen.java", """
            package example;
            public class FoundationOpen {
                void open() throws Exception {
                    java.sql.DriverManager.getConnection("jdbc:sqlite:syncmaterial.db");
                }
            }
        """)
        backup = "shared/src/main/java/net/syncmaterial/syncmaterial/server/runtime/LegacyDatabaseBackup.java"
        self.write(backup, """
            package net.syncmaterial.syncmaterial.server.runtime;
            import java.nio.file.Files;
            public class LegacyDatabaseBackup {
                void copy() throws Exception { Files.copy(Path.of("syncmaterial.db"), Path.of("backup")); }
            }
        """)
        store = "shared/src/main/java/net/syncmaterial/syncmaterial/server/storage/SqliteProjectStore.java"
        self.write(store, """
            package net.syncmaterial.syncmaterial.server.storage;
            public class SqliteProjectStore {
                void open() throws Exception { java.sql.DriverManager.getConnection("jdbc:sqlite:" + path); }
            }
        """)
        actual = GUARD.old_database_findings(self.root)
        baseline = json.loads((ROOT / "scripts/multiversion_baseline.json").read_text(encoding="utf-8"))
        accepted, problems = GUARD.configured_allowlist(baseline["guards"]["allowlists"], "old_database")
        self.assertEqual([], problems)
        self.assertNotIn(backup, {source for source, _ in actual})
        self.assertNotIn(store, {source for source, _ in actual - accepted})
        self.assertIn(("shared/src/main/java/example/FoundationOpen.java", "open:java.sql.DriverManager.getConnection"),
                      actual - accepted)

    def test_deleted_allowlist_entry_is_stale_failure(self):
        self.write("build.gradle", self.complete_build())
        baseline = {"guards": {"allowlists": {"static_facade": [{
            "source": "example.RemovedFoundationAdapter",
            "target": "net.syncmaterial.syncmaterial.network.ModNetworkHandler",
        }]}}}
        guard = GUARD.Guard(self.root, baseline)
        guard.check_test_layer_guards()
        self.assertEqual(GUARD.FAIL, guard.results["guards.stale_allowlist"][0])
        self.assertIn("RemovedFoundationAdapter", guard.results["guards.stale_allowlist"][1])

    def test_entrypoint_in_legacy_source_root_is_rejected(self):
        roots = [self.root / "src" / name / "java" for name in GUARD.TEST_SOURCE_SETS]
        self.write("src/legacytest/java/example/FoundationEntry.java", """
            package example;
            import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
            public class FoundationEntry implements FabricClientGameTest {
                public void runTest() { int selected = 1; }
            }
        """)
        metadata = {"id": "syncmaterial-foundation-test", "languageAdapters": {},
                    "entrypoints": {"fabric-client-gametest": ["example.FoundationEntry"]}}
        problems, _, _, _ = GUARD.validate_test_metadata(
            self.root, [], roots, "syncmaterial-foundation-test", metadata,
            [self.root / "src/foundationtest/java", self.root / "src/gametestcommon/java"])
        self.assertTrue(any("outside the test mod source root" in problem for problem in problems))

    def test_compiled_entries_use_own_or_common_output_and_missing_class_fails(self):
        foundation = "example.FoundationEntry"
        optional = "example.OptionalEntry"
        self.write("src/foundationtest/java/example/FoundationEntry.java", "package example; public class FoundationEntry {}")
        self.write("src/optionaltest/java/example/OptionalEntry.java", "package example; public class OptionalEntry {}")
        roots = [self.root / "src" / name / "java" for name in GUARD.TEST_SOURCE_SETS]
        catalog = {
            "syncmaterial-foundation-test": {"server": [(foundation, None)], "client": [],
                                             "data": {"languageAdapters": {}}},
            "syncmaterial-optional-test": {"server": [(optional, None)], "client": [],
                                           "data": {"languageAdapters": {}}},
        }
        expected = GUARD.test_mod_class_outputs(self.root, "1.21.8", catalog, roots)
        self.assertEqual(2, len(expected))
        for label, path in expected:
            self.assertNotIn("/build/classes/java/gametest/", path.as_posix())
            if label.startswith("foundationtest:"):
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_bytes(b"class")
        missing = [label for label, path in expected if not path.is_file()]
        self.assertEqual(["optionaltest:example.OptionalEntry"], missing)

    def test_empty_filter_is_failure_even_with_completed_summary(self):
        log = self.write("latest.log", """
            Will run tests matching syncmaterial-foundation-test:missing_* (0 tests)
            Running test environment 'minecraft:default' batch 0 (1 tests)...
            ========= 1 GAME TESTS COMPLETE IN 1s
            All 1 required tests passed :)
        """)
        guard = GUARD.Guard(self.root, {})
        catalog = {"syncmaterial-foundation-test": {"methods": {"example.Entry": ["foundation_real"]}}}
        guard.server_run("1.21.8", "foundation", "syncmaterial-foundation-test", log,
                         "syncmaterial-foundation-test:missing_*", catalog)
        result = guard.results["server.1.21.8.foundation"]
        self.assertEqual(GUARD.FAIL, result[0])
        self.assertIn("filtered selection is zero", result[1])

    def test_empty_legacy_test_cannot_hide_behind_primary_test_count(self):
        primary = {"tests": 100, "skipped": 0, "failures": 0, "errors": 0,
                   "classes": {"Required"}, "class_tests": GUARD.Counter({"Required": 100})}
        legacy = {"tests": 0, "skipped": 0, "failures": 0, "errors": 0,
                  "classes": set(), "class_tests": GUARD.Counter()}
        _, issues = GUARD.merge_platform_junit(primary, legacy)
        self.assertIn("legacyTest selected zero tests", issues)

    def test_merged_junit_still_enforces_required_classes_and_minimums(self):
        primary = {"tests": 100, "skipped": 0, "failures": 0, "errors": 0,
                   "classes": {"Other"}, "class_tests": GUARD.Counter({"Other": 100})}
        legacy = {"tests": 1, "skipped": 0, "failures": 0, "errors": 0,
                  "classes": {"Legacy"}, "class_tests": GUARD.Counter({"Legacy": 1})}
        summary, issues = GUARD.merge_platform_junit(primary, legacy)
        baseline = {"junit": {"platform_min_tests": 101,
                              "required_classes": {"platform": ["Required"]},
                              "required_class_min_tests": {"platform": {}}}}
        issues.extend(GUARD.junit_issues(summary, baseline, "platform_min_tests"))
        self.assertTrue(any("required regression classes missing" in issue for issue in issues))

    def test_foundation_run_rejects_database_wal_shm_and_log_open(self):
        for suffix in ("", "-wal", "-shm"):
            with self.subTest(suffix=suffix):
                run = self.root / ".runs/1.21.8/foundation-server"
                run.mkdir(parents=True, exist_ok=True)
                (run / ("syncmaterial.db" + suffix)).write_bytes(b"db")
                problems = GUARD.foundation_run_database_problems(self.root, "1.21.8", ["foundation-server"])
                self.assertTrue(any("syncmaterial.db" + suffix in problem for problem in problems))
                (run / ("syncmaterial.db" + suffix)).unlink()
        self.write(".runs/1.21.8/foundation-client/logs/latest.log",
                   "数据库初始化完成: /tmp/foundation-client/syncmaterial.db\n")
        problems = GUARD.foundation_run_database_problems(self.root, "1.21.8", ["foundation-client"])
        self.assertTrue(any("run log" in problem for problem in problems))

    def test_legacy_run_outputs_and_ordering_are_not_false_reverse_dependencies(self):
        build = self.complete_build() + """
            tasks.named('runGameTest') {
                dependsOn tasks.named('gametestClasses')
                classpath += sourceSets.gametest.output
            }
            tasks.named('runFoundationGameTest') { mustRunAfter tasks.named('runGameTest') }
            tasks.named('runOptionalGameTest') {
                classpath = classpath.filter { candidate -> candidate != sourceSets.gametest.output.resourcesDir }
            }
        """
        self.assertEqual([], GUARD.test_layer_source_set_problems(build))

    def test_wrong_java_root_and_missing_stonecutter_configuration_fail(self):
        build = self.complete_build().replace("file('src/foundationtest/java')", "file('src/gametest/java')")
        problems = GUARD.test_layer_source_set_problems(build)
        self.assertTrue(any("foundationtest Java roots" in value for value in problems))
        build = self.complete_build().replace("stonecutter.tasks.configureSource(testSources)", "")
        self.assertTrue(any("configureSource missing" in value
                            for value in GUARD.test_layer_source_set_problems(build)))
        build = self.complete_build().replace("file('src/testcommon/java')", "rootProject.file('src/testcommon/java')")
        self.assertTrue(any("bypass" in value for value in GUARD.test_layer_source_set_problems(build)))

    def test_common_is_a_node_local_java_root_not_a_source_set(self):
        build = self.complete_build().replace("file('src/", "project.file('src/")
        self.assertEqual([], GUARD.test_layer_source_set_problems(build))
        self.assertNotIn("gametestcommonClasses", build)
        self.assertNotIn("testcommonClasses", build)

    def test_inline_static_wildcard_and_qualified_import_boundaries(self):
        old = "net.syncmaterial.syncmaterial.server.SchematicDatabase"
        registry = "net.syncmaterial.syncmaterial.server.legacy.LegacyServerRegistry"
        self.assertEqual([old, registry + ".get"], GUARD.java_imports(
            "package example; import %s; import static %s.get;" % (old, registry)))
        self.write("src/gametest/java/example/LegacyFixture.java", "package example; class LegacyFixture {}")
        for text in ("import example.*;", "import static %s.get;" % registry,
                     "class Entry { Object db = new %s(); }" % old):
            with self.subTest(text=text):
                self.write("src/foundationtest/java/example/Entry.java", "package example; " + text)
                self.assertTrue(GUARD.test_import_boundary_problems(self.root))

    def test_comments_and_literals_do_not_create_fake_imports_or_facades(self):
        self.write("src/foundationtest/java/example/Entry.java", """
            package example;
            // import net.syncmaterial.syncmaterial.server.SchematicDatabase;
            /* SyncMaterial.getSharedDatabase(); */
            class Entry { String sample = "import legacy.Example; SyncMaterial.getSharedDatabase();"; }
        """)
        self.assertEqual([], GUARD.test_import_boundary_problems(self.root))
        self.assertEqual(GUARD.Counter(), GUARD.static_facade_findings(self.root))

    def probe_fixture(self):
        return """
            package net.syncmaterial.syncmaterial.gametest.common;
            import net.syncmaterial.syncmaterial.server.legacy.LegacyServerContext;
            import net.syncmaterial.syncmaterial.server.legacy.LegacyServerRegistry;
            public class BackendIsolationProbe {
                public static void assertLegacyBackendAbsent(Object server) {
                    if (LegacyServerRegistry.get(server) != null) throw new AssertionError();
                    LegacyServerContext owner = LegacyServerRegistry.onlyOpenContext();
                    if (owner != null && owner.database() != null) throw new AssertionError();
                }
            }
        """

    def optional_probe_fixture(self):
        return """
            package net.syncmaterial.syncmaterial.gametest.optional;
            import net.syncmaterial.syncmaterial.server.legacy.LegacyServerContext;
            import net.syncmaterial.syncmaterial.server.legacy.LegacyServerRegistry;
            final class OptionalLegacyBackendProbe {
                static LegacyServerContext assertActive(Object server) {
                    LegacyServerContext owner = LegacyServerRegistry.get(server);
                    if (owner == null || LegacyServerRegistry.onlyOpenContext() != owner) {
                        throw new AssertionError("legacy context must be current");
                    }
                    return owner;
                }
            }
        """

    def probe_allowlist(self):
        baseline = json.loads((ROOT / "scripts/multiversion_baseline.json").read_text(encoding="utf-8"))
        return {"import_boundary": baseline["guards"]["allowlists"]["import_boundary"]}

    def test_exact_negative_probe_exception_passes_and_remains_live(self):
        self.write("build.gradle", self.complete_build())
        self.write(GUARD.PROBE_PATH, self.probe_fixture())
        self.write(GUARD.OPTIONAL_PROBE_PATH, self.optional_probe_fixture())
        guard = GUARD.Guard(self.root, {"guards": {"allowlists": self.probe_allowlist()}})
        guard.check_test_layer_guards()
        self.assertEqual(GUARD.PASS, guard.results["testlayers.import_boundary"][0])
        self.assertEqual(GUARD.PASS, guard.results["guards.stale_allowlist"][0])

    def test_probe_exception_cannot_spread_to_other_file_or_method(self):
        self.write(GUARD.PROBE_PATH, self.probe_fixture())
        self.write("src/gametestcommon/java/example/OtherProbe.java", self.probe_fixture())
        self.assertTrue(GUARD.test_import_boundary_problems(self.root, self.probe_allowlist()))
        (self.root / "src/gametestcommon/java/example/OtherProbe.java").unlink()
        text = self.probe_fixture().replace("public class BackendIsolationProbe {", """
            public class BackendIsolationProbe {
                public static LegacyServerContext extra(Object server) { return LegacyServerRegistry.get(server); }
        """)
        self.write(GUARD.PROBE_PATH, text)
        problems = GUARD.test_import_boundary_problems(self.root, self.probe_allowlist())
        self.assertTrue(any("outside assertLegacyBackendAbsent" in value for value in problems))

    def test_probe_exception_never_authorizes_legacy_install(self):
        text = self.probe_fixture().replace("LegacyServerContext owner =", "LegacyServerRegistry.install(null); LegacyServerContext owner =")
        self.write(GUARD.PROBE_PATH, text)
        self.assertTrue(any("probe writes legacy state" in value for value in
                            GUARD.test_import_boundary_problems(self.root, self.probe_allowlist())))

    def test_deleted_probe_exception_is_stale(self):
        self.write("build.gradle", self.complete_build())
        guard = GUARD.Guard(self.root, {"guards": {"allowlists": self.probe_allowlist()}})
        guard.check_test_layer_guards()
        self.assertEqual(GUARD.FAIL, guard.results["guards.stale_allowlist"][0])
        self.assertIn("BackendIsolationProbe.java", guard.results["guards.stale_allowlist"][1])

    def test_optional_probe_is_the_only_optional_legacy_exception(self):
        self.write(GUARD.OPTIONAL_PROBE_PATH, self.optional_probe_fixture())
        path = "src/optionaltest/java/example/OtherOptionalLegacy.java"
        self.write(path, """
            package example;
            import net.syncmaterial.syncmaterial.server.legacy.LegacyServerRegistry;
            class OtherOptionalLegacy { Object owner() { return LegacyServerRegistry.onlyOpenContext(); } }
        """)
        problems = GUARD.test_import_boundary_problems(self.root, self.probe_allowlist())
        self.assertTrue(any(path in problem for problem in problems), problems)

    def test_optional_probe_exception_cannot_cover_copied_or_platform_file(self):
        self.write(GUARD.OPTIONAL_PROBE_PATH, self.optional_probe_fixture())
        copied = "src/optionaltest/java/example/CopiedProbe.java"
        self.write(copied, self.optional_probe_fixture())
        platform = "src/test/java/example/PlatformProbeCopy.java"
        self.write(platform, self.optional_probe_fixture())
        problems = GUARD.test_import_boundary_problems(self.root, self.probe_allowlist())
        self.assertTrue(any(copied in problem for problem in problems), problems)
        self.assertTrue(any(platform in problem for problem in problems), problems)

    def test_optional_probe_state_write_is_rejected(self):
        text = self.optional_probe_fixture().replace(
            "LegacyServerContext owner = LegacyServerRegistry.get(server);",
            "LegacyServerRegistry.install(null); LegacyServerContext owner = LegacyServerRegistry.get(server);")
        self.write(GUARD.OPTIONAL_PROBE_PATH, text)
        self.assertTrue(any("probe writes legacy state" in value for value in
                            GUARD.test_import_boundary_problems(self.root, self.probe_allowlist())))

    def test_optional_probe_reference_outside_approved_method_fails(self):
        text = self.optional_probe_fixture().replace(
            "final class OptionalLegacyBackendProbe {",
            """
            final class OptionalLegacyBackendProbe {
                static LegacyServerContext extra(Object server) { return LegacyServerRegistry.get(server); }
            """)
        self.write(GUARD.OPTIONAL_PROBE_PATH, text)
        problems = GUARD.test_import_boundary_problems(self.root, self.probe_allowlist())
        self.assertTrue(any("outside assertActive" in value for value in problems), problems)

    def test_optional_probe_exception_requires_exact_method_and_target(self):
        base = {"source": GUARD.OPTIONAL_PROBE_PATH,
                "target": "net.syncmaterial.syncmaterial.server.legacy.LegacyServerRegistry",
                "method": "assertActive"}
        for change in ({"method": "assertUnknown"},
                       {"target": "net.syncmaterial.syncmaterial.server.SchematicDatabase"},
                       {"source": "src/optionaltest/java/example/Other.java"},
                       {"method": "assertLegacyBackendAbsent"}):
            entry = dict(base)
            entry.update(change)
            with self.subTest(change=change):
                accepted, problems = GUARD.configured_allowlist({"import_boundary": [entry]}, "import_boundary")
                self.assertEqual(GUARD.Counter(), accepted)
                self.assertTrue(problems)

    def test_baseline_keeps_migrated_platform_minimums(self):
        baseline = json.loads((ROOT / "scripts/multiversion_baseline.json").read_text(encoding="utf-8"))
        junit = baseline["junit"]
        required = set(junit["required_classes"]["platform"])
        minimums = junit["required_class_min_tests"]["platform"]
        expected = {
            "net.syncmaterial.syncmaterial.LitematicaParserUnitTest": 8,
            "net.syncmaterial.syncmaterial.MaterialStatisticsEngineTest": 4,
            "net.syncmaterial.syncmaterial.PlacementsUtilTest": 5,
            "net.syncmaterial.syncmaterial.DefaultLitematicaParserLifecycleTest": 2,
            "net.syncmaterial.syncmaterial.engine.DefaultMaterialStatisticsEngineLifecycleTest": 6,
        }
        for name, count in expected.items():
            self.assertIn(name, required)
            self.assertEqual(count, minimums[name])

    def test_baseline_import_boundary_has_only_approved_probes(self):
        baseline = json.loads((ROOT / "scripts/multiversion_baseline.json").read_text(encoding="utf-8"))
        rows = baseline["guards"]["allowlists"]["import_boundary"]
        self.assertEqual(4, len(rows))
        for row in rows:
            self.assertIn(row["source"], (GUARD.PROBE_PATH, GUARD.OPTIONAL_PROBE_PATH))
            self.assertIn(row["target"], GUARD.PROBE_SYMBOLS)

    def test_new_static_facade_definition_static_import_and_method_reference_fail(self):
        self.write("src/main/java/example/NewFacade.java", """
            package example;
            import net.syncmaterial.syncmaterial.server.SchematicDatabase;
            class NewFacade { public static SchematicDatabase database() { return null; } }
        """)
        self.write("src/foundationtest/java/example/Entry.java", """
            package example;
            import static net.syncmaterial.syncmaterial.SyncMaterial.getSharedDatabase;
            class Entry { Object db = getSharedDatabase(); Object supplier = SyncMaterial::getSharedDatabase; }
        """)
        findings = GUARD.static_facade_findings(self.root)
        self.assertIn(("src/main/java/example/NewFacade.java", "define:example.NewFacade.database"), findings)
        self.assertTrue(any(target.startswith("call:") for _, target in findings))

    def test_adding_same_facade_or_jdbc_in_existing_file_is_not_allowlisted(self):
        path = "src/main/java/example/FoundationOpen.java"
        self.write(path, "package example; class FoundationOpen { void open() { DriverManager.getConnection(a); DriverManager.getConnection(b); } }")
        accepted, problems = GUARD.configured_allowlist({"old_database": [{
            "source": path, "target": "open:java.sql.DriverManager.getConnection", "count": 1,
        }]}, "old_database")
        self.assertEqual([], problems)
        self.assertEqual(1, sum((GUARD.old_database_findings(self.root) - accepted).values()))

    def test_malformed_duplicate_or_wildcard_allowlists_fail_closed(self):
        row = {"source": "src/main/java/example/Old.java", "target": "define:example.Old.get", "count": 1}
        for rows in ([row, row], [dict(row, source="src/**")], [dict(row, count=0)], ["deleted"]):
            with self.subTest(rows=rows):
                _, problems = GUARD.configured_allowlist({"static_facade": rows}, "static_facade")
                self.assertTrue(problems)

    def test_counterfeit_backup_filename_does_not_exempt_jdbc(self):
        path = "shared/src/main/java/net/syncmaterial/syncmaterial/server/runtime/LegacyDatabaseBackup.java"
        self.write(path, "package example; class LegacyDatabaseBackup { void open() { DriverManager.getConnection(\"jdbc:sqlite:syncmaterial.db\"); } }")
        self.assertIn((path, "open:java.sql.DriverManager.getConnection"), GUARD.old_database_findings(self.root))

    def test_common_adapter_must_exist_in_each_test_mod_output(self):
        catalog = {
            "syncmaterial-foundation-test": {"server": [], "client": [("example.FoundationEntry", None)],
                                             "data": {"languageAdapters": {"report": "example.ReportAdapter"}}},
            "syncmaterial-optional-test": {"server": [], "client": [("example.OptionalEntry", None)],
                                           "data": {"languageAdapters": {"report": "example.ReportAdapter"}}},
        }
        guard = GUARD.Guard(self.root, {})
        guard.catalog = catalog
        expected = GUARD.test_mod_class_outputs(self.root, "1.21.8", catalog, guard.test_roots)
        self.assertEqual(4, len(expected))
        for _, path in expected:
            path.parent.mkdir(parents=True, exist_ok=True)
            if "ReportAdapter" not in path.name:
                path.write_bytes(b"\xca\xfe\xba\xbe\x00\x00\x00\x41")
        self.write("versions/1.21.8/build/classes/java/gametest/example/ReportAdapter.class", "old output")
        guard.check_test_class_outputs("1.21.8")
        self.assertEqual(GUARD.FAIL, guard.results["testlayers.class_outputs.1.21.8"][0])
        self.assertIn("ReportAdapter", guard.results["testlayers.class_outputs.1.21.8"][1])
        guard.results.clear()
        for _, path in expected:
            path.write_bytes(b"\xca\xfe\xba\xbe\x00\x00\x00\x41")
        guard.check_test_class_outputs("1.21.8")
        self.assertEqual(GUARD.PASS, guard.results["testlayers.class_outputs.1.21.8"][0])

    def test_empty_filter_string_is_failure_not_unfiltered_success(self):
        log = self.write("latest.log", "========= 19 GAME TESTS COMPLETE IN 1s\nAll 19 required tests passed :)\n")
        guard = GUARD.Guard(self.root, {})
        guard.server_run("1.21.8", "foundation", "syncmaterial-foundation-test", log, "", {})
        self.assertEqual(GUARD.FAIL, guard.results["server.1.21.8.foundation"][0])
        self.assertIn("empty", guard.results["server.1.21.8.foundation"][1])

    def test_missing_or_empty_legacy_xml_is_a_failed_unit_task(self):
        self.write("versions/1.21.8/build/test-results/test/TEST-Primary.xml",
                   '<testsuite tests="1"><testcase classname="Primary" name="one" /></testsuite>')
        guard = GUARD.Guard(self.root, {"junit": {"platform_min_tests": 1}})
        guard.catalog = {}
        guard.check_unit("1.21.8")
        self.assertEqual(GUARD.FAIL, guard.results["selection.junit_suites.1.21.8"][0])
        self.write("versions/1.21.8/build/test-results/legacyTest/TEST-Legacy.xml", '<testsuite tests="0" />')
        guard.results.clear()
        guard.check_unit("1.21.8")
        self.assertEqual(GUARD.FAIL, guard.results["unit.1.21.8"][0])
        self.assertIn("legacyTest selected zero tests", guard.results["unit.1.21.8"][1])

    def test_merged_suites_reject_duplicate_classes_and_inflated_xml_counts(self):
        self.write("results/TEST-Bad.xml", '<testsuite tests="999"><testcase classname="Same" name="one" /></testsuite>')
        summary = GUARD.junit_summary(self.root / "results")
        self.assertEqual(1, summary["tests"])
        self.assertTrue(GUARD.junit_issues(summary, {"junit": {"platform_min_tests": 1}}, "platform_min_tests"))
        _, issues = GUARD.merge_platform_junit(summary, summary)
        self.assertTrue(any("duplicated across test/legacyTest" in issue for issue in issues))

    def test_nested_foundation_database_artifact_and_rotated_open_fail(self):
        self.write(".runs/1.21.8/optional-foundation-server/world/data/syncmaterial.db-wal", "old WAL")
        self.assertTrue(GUARD.foundation_run_database_problems(self.root, "1.21.8", ["optional-foundation-server"]))
        log = self.write(".runs/1.21.8/foundation-server/logs/latest.log", "completed\n")
        (log.parent / "2026-12-12-1.log.gz").write_bytes(gzip.compress(
            b"jdbc:sqlite:/run/foundation-server/syncmaterial.db\n"))
        self.assertTrue(any("run log" in problem for problem in
                            GUARD.foundation_run_database_problems(self.root, "1.21.8", ["foundation-server"])))

    def test_legacy_40_source_methods_plus_vanilla_explains_41_runtime(self):
        baseline = json.loads((ROOT / "scripts/multiversion_baseline.json").read_text(encoding="utf-8"))
        source = baseline["server_run_count_sources"]["legacy"]
        self.assertEqual(40, source["registered_methods"])
        self.assertEqual(["minecraft:always_pass"], source["additional_test_ids"])
        self.assertIn("data/minecraft/test_instance/always_pass.json", source["source"])
        catalog = {"syncmaterial-test": {"methods": {"example.Legacy": ["test_%d" % index for index in range(40)]}}}
        self.assertEqual([], GUARD.server_source_count_problems(baseline, catalog))
        baseline["server_run_test_counts"]["legacy"] = 40
        self.assertTrue(GUARD.server_source_count_problems(baseline, catalog))

    def test_legacy_40_runtime_cannot_replace_41_baseline(self):
        baseline = json.loads((ROOT / "scripts/multiversion_baseline.json").read_text(encoding="utf-8"))
        log = self.write("latest.log", "========= 40 GAME TESTS COMPLETE IN 1s\nAll 40 required tests passed :)\n")
        guard = GUARD.Guard(self.root, baseline)
        guard.server_run("1.21.8", "legacy", "syncmaterial-test", log, None, {})
        self.assertEqual(GUARD.FAIL, guard.results["server.1.21.8.legacy"][0])
        self.assertIn("baseline 41", guard.results["server.1.21.8.legacy"][1])

    def test_foundation_reverse_dependencies_cannot_be_allowlisted(self):
        accepted, problems = GUARD.configured_allowlist({"foundation_production": [{
            "source": "src/main/java/example/FoundationService.java",
            "target": "net.syncmaterial.syncmaterial.server.legacy.LegacyServerContext",
        }]}, "foundation_production")
        self.assertEqual(GUARD.Counter(), accepted)
        self.assertTrue(problems)

    def test_same_package_legacy_production_reference_needs_no_import_to_fail(self):
        package = "net.syncmaterial.syncmaterial.network"
        self.write("src/main/java/net/syncmaterial/syncmaterial/network/LegacyExample.java",
                   "package %s; class LegacyExample {}" % package)
        self.write("src/main/java/net/syncmaterial/syncmaterial/network/FoundationExample.java",
                   "package %s; class FoundationExample { LegacyExample legacy; }" % package)
        self.assertTrue(GUARD.foundation_legacy_dependencies(self.root))

    def test_platform_test_sources_are_checked_for_legacy_imports(self):
        path = "src/test/java/example/LegacyParserTest.java"
        self.write(path, """
            package example;
            import net.syncmaterial.syncmaterial.engine.impl.DefaultLitematicaParser;
            class LegacyParserTest {}
        """)
        problems = GUARD.test_import_boundary_problems(self.root)
        self.assertTrue(any(path in problem and "DefaultLitematicaParser" in problem
                            for problem in problems), problems)
        # 公共测试层仍可正常引用非 legacy 类。
        self.write("src/test/java/example/CleanTest.java", """
            package example;
            import org.junit.jupiter.api.Test;
            class CleanTest { @Test void ok() {} }
        """)
        self.assertFalse(any("CleanTest" in problem for problem in
                             GUARD.test_import_boundary_problems(self.root)))

    def test_platform_test_sources_cannot_reuse_legacy_test_helpers(self):
        path = "src/test/java/example/LegacyHelperTest.java"
        self.write("src/gametest/java/example/LegacyFixture.java", "package example; public class LegacyFixture {}")
        self.write(path, """
            package example;
            import example.LegacyFixture;
            class LegacyHelperTest { LegacyFixture fixture; }
        """)
        problems = GUARD.test_import_boundary_problems(self.root)
        self.assertTrue(any(path in problem and "LegacyFixture" in problem for problem in problems), problems)

    def test_legacytest_may_reference_legacy_production(self):
        path = "src/legacytest/java/example/AllowedLegacyTest.java"
        self.write(path, """
            package example;
            import net.syncmaterial.syncmaterial.server.SchematicDatabase;
            class AllowedLegacyTest { SchematicDatabase database; }
        """)
        self.assertFalse(any(path in problem for problem in GUARD.test_import_boundary_problems(self.root)))

    def test_probe_allowlist_cannot_authorize_platform_test_reference(self):
        self.write("src/test/java/example/ProbeCopy.java", """
            package example;
            import net.syncmaterial.syncmaterial.server.legacy.LegacyServerRegistry;
            class ProbeCopy { Object owner() { return LegacyServerRegistry.onlyOpenContext(); } }
        """)
        problems = GUARD.test_import_boundary_problems(self.root, self.probe_allowlist())
        self.assertTrue(any("ProbeCopy" in problem for problem in problems), problems)

    def test_backup_copy_exception_never_authorizes_datasource_connection(self):
        path = "shared/src/main/java/net/syncmaterial/syncmaterial/server/runtime/LegacyDatabaseBackup.java"
        self.write(path, "package example; class LegacyDatabaseBackup { void open() { source.getConnection(); } }")
        self.assertIn((path, "backup must only copy files, not open JDBC"), GUARD.old_database_findings(self.root))

    def test_baseline_keeps_41_and_only_raises_foundation_client_entries(self):
        baseline = json.loads((ROOT / "scripts/multiversion_baseline.json").read_text(encoding="utf-8"))
        self.assertEqual(41, baseline["server_run_test_counts"]["legacy"])
        self.assertEqual(19, baseline["server_run_test_counts"]["foundation"])
        self.assertEqual(20, baseline["client_entries_expected"]["syncmaterial-foundation-test"])
        self.assertEqual(19, baseline["test_mods"]["syncmaterial-foundation-test"]["server_methods_min"])
        self.assertEqual(797, baseline["junit"]["platform_min_tests"])
        self.assertEqual(532, baseline["junit"]["shared_min_tests"])


if __name__ == "__main__":
    unittest.main()
