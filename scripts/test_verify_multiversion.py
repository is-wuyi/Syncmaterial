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

    def test_start_before_pass_in_order_is_accepted(self):
        self.assertEqual([], self.problems(self.tag("START") + self.tag("PASS")))

    def test_pass_before_start_is_rejected(self):
        self.assertIn(self.CLASS + " PASS before START",
                      self.problems(self.tag("PASS") + self.tag("START")))

    def test_pass_before_start_across_other_test_tags_is_rejected(self):
        other = "SYNCMATERIAL_CLIENT_TEST_START %s OtherClient\n" % self.MOD
        self.assertIn(self.CLASS + " PASS before START",
                      self.problems(other + self.tag("PASS") + self.tag("START")))

    def test_pass_before_start_across_rotation_is_rejected(self):
        self.rotate("2026-11-13-1.log.gz", self.LAUNCH + self.tag("PASS"))
        self.latest.write_text(self.tag("START"), encoding="utf-8")
        self.assertIn(self.CLASS + " PASS before START",
                      self.problems(GUARD.run_log_text(self.latest)))

    def test_duplicate_pass_is_rejected(self):
        self.assertIn(self.CLASS + " PASS=2",
                      self.problems(self.tag("START") + self.tag("PASS") + self.tag("PASS")))

    def test_duplicate_start_after_pass_is_rejected(self):
        self.assertIn(self.CLASS + " START=2",
                      self.problems(self.tag("PASS") + self.tag("START") + self.tag("START")))

    def test_missing_start_is_rejected_even_with_pass(self):
        self.assertIn(self.CLASS + " START=0", self.problems(self.tag("PASS")))

    def test_missing_pass_is_rejected_even_with_start(self):
        self.assertIn(self.CLASS + " PASS=0", self.problems(self.tag("START")))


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
                foundationtest { java.srcDirs = [file('src/foundationtest/java'), file('src/gametestcommon/java')] }
                optionaltest { java.srcDirs = [file('src/optionaltest/java'), file('src/gametestcommon/java')] }
            }
            [sourceSets.test, sourceSets.foundationtest, sourceSets.optionaltest].each { testSources ->
                stonecutter.tasks.configureSource(testSources)
            }
            loom.runs.create('foundationGameTest') { source sourceSets.foundationtest }
            loom.runs.create('foundationClientGameTest') { source sourceSets.foundationtest }
            Map<String, Boolean> optionalRuns = [
                optionalFoundationGameTest: false,
                optionalFoundationClientGameTest: true]
            optionalRuns.each { runName, client ->
                loom.runs.create(runName) { source sourceSets.optionaltest }
            }
        """

    def test_clean_source_set_contract_passes(self):
        self.assertEqual([], GUARD.test_layer_source_set_problems(self.complete_build()))

    def test_legacy_source_set_task_and_runs_are_rejected(self):
        cases = (
            ("            sourceSets.gametest.java.srcDirs = [file('src/gametest/java')]\n",
             "still declares the gametest source set"),
            ("            tasks.register('legacyTest', Test) {}\n",
             "still declares legacyTest"),
            ("            tasks.named('runGameTest') {}\n",
             "still references runGameTest"),
            ("            tasks.named('runClientGameTest') {}\n",
             "still references runClientGameTest"),
            ("            tasks.named('x') { dependsOn tasks.named('gametestClasses') }\n",
             "still references gametestClasses"),
            ("            tasks.named('x') { classpath += files('build/classes/java/gametest') }\n",
             "still references classes/java/gametest"),
        )
        for snippet, expected in cases:
            with self.subTest(expected=expected):
                problems = GUARD.test_layer_source_set_problems(self.complete_build() + snippet)
                self.assertIn(expected, problems)

    def test_optional_runs_must_be_exactly_foundation_server_and_client(self):
        build = self.complete_build() + """
            loom.runs.create('optionalGameTest') { source sourceSets.optionaltest }
        """
        problems = GUARD.test_layer_source_set_problems(build)
        self.assertTrue(any("optionalGameTest" in problem for problem in problems))
        build = self.complete_build().replace(
            "optionalFoundationGameTest: false,",
            "optionalFoundationGameTest: false, optionalGameTest: false,")
        self.assertTrue(any("optional runs must be exactly" in problem
                            for problem in GUARD.test_layer_source_set_problems(build)))

    def test_wrong_java_root_and_missing_stonecutter_configuration_fail(self):
        build = self.complete_build().replace("file('src/foundationtest/java')", "file('src/gametest/java')")
        problems = GUARD.test_layer_source_set_problems(build)
        self.assertTrue(any("foundationtest Java roots" in value for value in problems))
        build = self.complete_build().replace("stonecutter.tasks.configureSource(testSources)", "")
        self.assertTrue(any("configureSource missing" in value
                            for value in GUARD.test_layer_source_set_problems(build)))
        build = self.complete_build().replace("file('src/testcommon/java')", "rootProject.file('src/testcommon/java')")
        self.assertTrue(any("bypass" in value for value in GUARD.test_layer_source_set_problems(build)))

    def test_common_roots_are_node_local_java_roots(self):
        build = self.complete_build().replace("file('src/", "project.file('src/")
        self.assertEqual([], GUARD.test_layer_source_set_problems(build))
        self.assertNotIn("gametestcommonClasses", build)
        self.assertNotIn("testcommonClasses", build)

    def test_guard_passes_without_legacy_layers_and_old_database_exceptions(self):
        self.write("build.gradle", self.complete_build())
        guard = GUARD.Guard(self.root, {})
        guard.check_test_layer_guards()
        self.assertEqual(GUARD.PASS, guard.results["testlayers.source_sets"][0])
        self.assertEqual(GUARD.PASS, guard.results["testlayers.legacy_removed"][0])
        self.assertEqual(GUARD.PASS, guard.results["legacy.old_database"][0])
        self.assertEqual(GUARD.PASS, guard.results["guards.stale_allowlist"][0])

    def test_existing_legacy_layers_or_probe_files_fail(self):
        self.write("build.gradle", self.complete_build())
        (self.root / "src/legacytest/java/example").mkdir(parents=True)
        guard = GUARD.Guard(self.root, {})
        guard.check_test_layer_guards()
        self.assertEqual(GUARD.FAIL, guard.results["testlayers.legacy_removed"][0])
        self.assertIn("src/legacytest", guard.results["testlayers.legacy_removed"][1])
        (self.root / "src/legacytest").rename(self.root / "src/legacytest-broken")
        self.write("src/gametestcommon/java/net/syncmaterial/syncmaterial/gametest/common/BackendIsolationProbe.java",
                   "package example; class BackendIsolationProbe {}")
        guard = GUARD.Guard(self.root, {})
        guard.check_test_layer_guards()
        self.assertIn("BackendIsolationProbe.java", guard.results["testlayers.legacy_removed"][1])

    def test_legacy_token_in_build_fails_removed_contract(self):
        self.write("build.gradle", self.complete_build() + "\n            // runGameTest\n")
        guard = GUARD.Guard(self.root, {})
        guard.check_test_layer_guards()
        self.assertEqual(GUARD.FAIL, guard.results["testlayers.legacy_removed"][0])
        self.assertIn("runGameTest", guard.results["testlayers.legacy_removed"][1])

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
        self.assertIn(("shared/src/main/java/example/FoundationOpen.java",
                       "open:java.sql.DriverManager.getConnection"), actual - accepted)

    def test_deleted_old_database_allowlist_entry_is_stale_failure(self):
        self.write("build.gradle", self.complete_build())
        baseline = {"guards": {"allowlists": {"old_database": [{
            "source": "shared/src/main/java/example/RemovedFoundationStore.java",
            "target": "open:java.sql.DriverManager.getConnection",
        }]}}}
        guard = GUARD.Guard(self.root, baseline)
        guard.check_test_layer_guards()
        self.assertEqual(GUARD.FAIL, guard.results["guards.stale_allowlist"][0])
        self.assertIn("RemovedFoundationStore.java", guard.results["guards.stale_allowlist"][1])

    def test_unknown_or_malformed_allowlist_fails_closed(self):
        self.write("build.gradle", self.complete_build())
        guard = GUARD.Guard(self.root, {"guards": {"allowlists": {"static_facade": []}}})
        guard.check_test_layer_guards()
        self.assertEqual(GUARD.FAIL, guard.results["guards.stale_allowlist"][0])
        self.assertIn("unknown allowlist: static_facade", guard.results["guards.stale_allowlist"][1])
        guard = GUARD.Guard(self.root, {"guards": {"allowlists": {"old_database": "oops"}}})
        guard.check_test_layer_guards()
        self.assertEqual(GUARD.FAIL, guard.results["guards.stale_allowlist"][0])
        self.assertIn("must be a list", guard.results["guards.stale_allowlist"][1])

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

    def test_compiled_entries_use_own_output_and_missing_class_fails(self):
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
            self.assertIn("/build/classes/java/", path.as_posix())
            self.assertNotIn("/gametest/", path.as_posix())
            if label.startswith("foundationtest:"):
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_bytes(b"class")
        missing = [label for label, path in expected if not path.is_file()]
        self.assertEqual(["optionaltest:example.OptionalEntry"], missing)

    def test_entrypoint_outside_test_mod_roots_is_rejected(self):
        roots = [self.root / "src" / name / "java" for name in GUARD.TEST_SOURCE_SETS]
        self.write("src/test/java/example/FoundationEntry.java", """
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

    def test_server_count_contract_is_foundation_only(self):
        catalog = {"syncmaterial-foundation-test": {
            "methods": {"example.A": ["a", "b"], "example.B": ["c"]}}}
        self.assertEqual([], GUARD.server_source_count_problems(
            {"server_run_test_counts": {"foundation": 3}}, catalog))
        self.assertTrue(GUARD.server_source_count_problems(
            {"server_run_test_counts": {"foundation": 4}}, catalog))
        self.assertTrue(GUARD.server_source_count_problems({}, catalog))

    def test_baseline_targets_foundation_38_entries_and_keeps_no_legacy_test_machinery(self):
        baseline = json.loads((ROOT / "scripts/multiversion_baseline.json").read_text(encoding="utf-8"))
        self.assertEqual({"syncmaterial-foundation-test": 38, "syncmaterial-optional-test": 1},
                         baseline["client_entries_expected"])
        self.assertEqual({"foundation": 19}, baseline["server_run_test_counts"])
        self.assertNotIn("server_run_count_sources", baseline)
        self.assertEqual({"syncmaterial-foundation-test", "syncmaterial-optional-test"},
                         set(baseline["test_mods"]))
        self.assertEqual({"old_database"}, set(baseline["guards"]["allowlists"]))
        required = baseline["junit"]["required_classes"]["platform"]
        self.assertGreater(len(required), 40)
        self.assertFalse(any("server.legacy" in name for name in required))
        self.assertFalse(any(name.endswith(("SchematicDatabaseLifecycleTest", "WarehouseDatabaseTest",
                                            "ModNetworkHandlerHandshakeTest", "SchematicFolderWatcherTest",
                                            "SchematicUploadListenerTest", "PlacementsUtilTest",
                                            "LitematicaParserUnitTest", "MaterialStatisticsEngineTest"))
                             for name in required))
        self.assertIn("net.syncmaterial.syncmaterial.network.LegacyWireGoldenTest", required)
        self.assertNotIn("syncmaterial-test", baseline["client_entries_expected"])


class ClientRunTagOrderTest(unittest.TestCase):
    MOD = "syncmaterial-foundation-test"
    CLASS = "example.RequiredClient"
    OTHER = "example.OtherClient"
    NODE = "1.21.7"
    LABEL = "foundation-client"

    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.addCleanup(self.directory.cleanup)
        self.root = Path(self.directory.name)
        self.log = self.root / ".runs" / self.NODE / self.LABEL / "logs/latest.log"
        self.log.parent.mkdir(parents=True)

    def write_tags(self, *entries):
        lines = ["SYNCMATERIAL_CLIENT_TEST_%s %s %s" % (status, self.MOD, cls)
                 for status, cls in entries]
        self.log.write_text("\n".join(lines) + "\n", encoding="utf-8")

    def catalog(self, classes):
        return {self.MOD: {"client": [(cls, None) for cls in classes]}}

    def run_client(self, classes):
        guard = GUARD.Guard(self.root, {})
        guard.client_run(self.NODE, self.LABEL, self.MOD, self.catalog(classes))
        return guard.results["client.%s.%s" % (self.NODE, self.LABEL)]

    def test_exact_start_then_pass_evidence_passes(self):
        self.write_tags(("START", self.CLASS), ("PASS", self.CLASS))
        status, _ = self.run_client([self.CLASS])
        self.assertEqual(GUARD.PASS, status)

    def test_exact_counts_with_pass_before_start_fail(self):
        self.write_tags(("PASS", self.CLASS), ("START", self.CLASS))
        status, message = self.run_client([self.CLASS])
        self.assertEqual(GUARD.FAIL, status)
        self.assertIn(self.CLASS + " PASS before START", message)

    def test_missing_start_fails_even_when_exact_pass_is_present(self):
        self.write_tags(("PASS", self.CLASS))
        status, message = self.run_client([self.CLASS])
        self.assertEqual(GUARD.FAIL, status)
        self.assertIn(self.CLASS + " START=0", message)

    def test_metadata_exact_selection_is_still_required(self):
        self.write_tags(("START", self.CLASS), ("PASS", self.CLASS))
        status, message = self.run_client([self.CLASS, self.OTHER])
        self.assertEqual(GUARD.FAIL, status)
        self.assertIn(self.OTHER + " START=0", message)


if __name__ == "__main__":
    unittest.main()
