#!/usr/bin/env python3
"""Read-only guard for the multi-version SyncMaterial tree.

It never runs Gradle/Minecraft and never writes to the repository.  It checks:
  * versions/versions.json vs settings/stonecutter registration (dynamic or literal);
  * per-node gradle.properties and absence of copied business sources;
  * shared module: Java 21, no MC/Fabric/MaLiLib references, no Stonecutter conditions;
  * production entrypoints/mixin classes exist;
  * every GameTest/client class is registered, entries are non-empty and server
    filters cannot silently select zero tests;
  * platform/shared JUnit XML and SpotBugs XML;
  * language resources: the baseline locale/key/placeholder contract, no BOM or
    duplicate JSON keys, no missing/extra locale keys, and format placeholders
    keep their argument count and conversion type;
  * prod jars: Minecraft/Java declaration, class major, shared nested once,
    SQLite nested once, recursive closure without duplicate classes (multi-release
    entries compared by logical class path), no test/fixture classes;
  * server GameTest completion and client START/PASS/FAIL reporting tags
    (substring match, so logger prefixes are fine).

Exit codes: 0 pass, 1 failure, 2 usage/config error, 3 evidence not complete yet
(no failure).  --strict makes 3 -> 1, --allow-missing makes 3 -> 0.

CI matrix examples (one node per job is safe; other nodes are not required):
  python3 -I scripts/verify_multiversion.py --root . --scope static
  python3 -I scripts/verify_multiversion.py --root . --scope shared
  python3 -I scripts/verify_multiversion.py --root . --node 1.21.7 --scope unit
  python3 -I scripts/verify_multiversion.py --root . --node 1.21.7 --scope package
  python3 -I scripts/verify_multiversion.py --root . --node 1.21.7 --scope spotbugs
  python3 -I scripts/verify_multiversion.py --root . --node 1.21.7 --scope server
  python3 -I scripts/verify_multiversion.py --root . --node 1.21.7 --scope client
  python3 -I scripts/verify_multiversion.py --root . --node 1.21.7 --scope optional
  python3 -I scripts/verify_multiversion.py --root . --scope all
"""

from __future__ import annotations

import argparse
import fnmatch
import gzip
import io
import json
import os
import re
import sys
import zipfile
import xml.etree.ElementTree as ET
from collections import Counter, defaultdict
from pathlib import Path

SCOPES = ("static", "shared", "unit", "server", "client", "optional",
          "optional-server", "optional-client", "package", "spotbugs")
PASS, WARN, UNAVAILABLE, FAIL = "PASS", "WARN", "UNAVAILABLE", "FAIL"
RANK = {PASS: 0, WARN: 1, UNAVAILABLE: 2, FAIL: 3}
VER = r"\d+\.\d+(?:\.\d+)?"
LANG_BOMS = (b"\xef\xbb\xbf", b"\xff\xfe", b"\xfe\xff", b"\x00\x00\xfe\xff")
# Locale files use String.format; only s/d/f count as argument placeholders.
# Accepting every Java conversion would turn prose such as "50%off" into a token.
LANG_FLAGS = "-+0"
LANG_CONVERSIONS = frozenset("sdf")
FORBIDDEN_TEXT = ("net.minecraft", "net.fabricmc", "fi.dy.masa")
FORBIDDEN_BYTES = (b"net/minecraft", b"net/fabricmc", b"fi/dy/masa")
MAX_RUN_LOG_BYTES = 64 * 1024 * 1024
TEST_SOURCE_SETS = ("gametest", "foundationtest", "optionaltest", "test", "legacytest")
TEST_JAVA_ROOTS = (*TEST_SOURCE_SETS, "gametestcommon", "testcommon")
TEST_MOD_SOURCE_SETS = {
    "syncmaterial-test": "gametest",
    "syncmaterial-foundation-test": "foundationtest",
    "syncmaterial-optional-test": "optionaltest",
}
LEGACY_PRODUCTION_CLASSES = frozenset({
    "net.syncmaterial.syncmaterial.adapter.minecraft.LegacyContainerEvents",
    "net.syncmaterial.syncmaterial.server.SchematicDatabase",
    "net.syncmaterial.syncmaterial.server.CollaborationManager",
    "net.syncmaterial.syncmaterial.server.StagingAreaManager",
    "net.syncmaterial.syncmaterial.server.DatabaseQueryService",
    "net.syncmaterial.syncmaterial.server.OwnerManager",
    "net.syncmaterial.syncmaterial.server.SchematicFolderWatcher",
    "net.syncmaterial.syncmaterial.server.SchematicUploadListener",
    "net.syncmaterial.syncmaterial.server.PlacementsUtil",
    "net.syncmaterial.syncmaterial.network.ModNetworkHandler",
    "net.syncmaterial.syncmaterial.network.Phase4Handler",
    "net.syncmaterial.syncmaterial.engine.impl.DefaultLitematicaParser",
    "net.syncmaterial.syncmaterial.engine.DefaultMaterialStatisticsEngine",
})
LEGACY_PRODUCTION_PREFIXES = (
    "net.syncmaterial.syncmaterial.server.legacy.",
    "net.syncmaterial.syncmaterial.network.Legacy",
)
LEGACY_FACADE_OWNER = "net.syncmaterial.syncmaterial.SyncMaterial"
LEGACY_FACADE_METHODS = frozenset({
    "getStatisticsEngine", "getServerStagingAreaManager", "getSharedDatabase",
    "getSharedQueryService", "getSharedCollaborationManager", "getSharedParser",
})
PROBE_PATH = "src/gametestcommon/java/net/syncmaterial/syncmaterial/gametest/common/BackendIsolationProbe.java"
PROBE_METHOD = "assertLegacyBackendAbsent"
PROBE_SYMBOLS = frozenset({
    "net.syncmaterial.syncmaterial.server.legacy.LegacyServerContext",
    "net.syncmaterial.syncmaterial.server.legacy.LegacyServerRegistry",
})
OPTIONAL_PROBE_PATH = ("src/optionaltest/java/net/syncmaterial/syncmaterial/"
                       "gametest/optional/OptionalLegacyBackendProbe.java")
OPTIONAL_PROBE_METHOD = "assertActive"
# Exact negative-probe exceptions: file -> (primary method, approved reading methods, symbols).
# No other file, symbol or method may use these entries; legacytest and optional legacy
# assertions outside the approved probe must fail instead of receiving a blanket exemption.
IMPORT_BOUNDARY_PROBES = {
    PROBE_PATH: (PROBE_METHOD, frozenset({PROBE_METHOD}), PROBE_SYMBOLS),
    OPTIONAL_PROBE_PATH: (OPTIONAL_PROBE_METHOD, frozenset({OPTIONAL_PROBE_METHOD, "assertQueryable"}),
                          PROBE_SYMBOLS),
}
JAVA_LEXEMES = re.compile(
    r'"""[\s\S]*?"""|"(?:\\.|[^"\\])*"|\'(?:\\.|[^\'\\])*\'|//[^\n]*|/\*[\s\S]*?\*/')
ARGS = None


class Guard:
    def __init__(self, root, baseline):
        self.root = root
        self.baseline = baseline
        self.results = {}
        self.catalog = None
        self.catalog_incomplete = []
        self.mod_version = prop(root / "gradle.properties", "mod_version")
        self.test_roots = [root / "src" / name / "java" for name in TEST_JAVA_ROOTS]
        self.test_roots.append(root / "shared/src/test/java")
        self.main_roots = [root / "src/main/java", root / "shared/src/main/java"]
        self.manifest_problems = []
        self.versions = self.read_manifest()

    # ---------------------------------------------------------------- results
    def add(self, check, status, message):
        old = self.results.get(check)
        if old is None or RANK[status] > RANK[old[0]]:
            self.results[check] = (status, message)

    def finish(self):
        rows = sorted((k, v[0], v[1]) for k, v in self.results.items())
        counts = Counter(status for _, status, _ in rows)
        if counts[FAIL]:
            code = 1
        elif counts[UNAVAILABLE]:
            code = 1 if ARGS.strict else (0 if ARGS.allow_missing else 3)
        else:
            code = 0
        if ARGS.json:
            print(json.dumps({"root": str(self.root), "nodes": getattr(self, "nodes", []),
                              "scopes": ARGS.scopes, "summary": dict(counts, exit_code=code),
                              "results": [{"check": c, "status": s, "message": m}
                                          for c, s, m in rows]}, ensure_ascii=False, indent=2))
        else:
            for check, status, message in rows:
                print("[%s] %-52s %s" % (status, check, message))
            print("\nSummary: %d pass, %d warn, %d unavailable, %d fail -> exit %d"
                  % (counts[PASS], counts[WARN], counts[UNAVAILABLE], counts[FAIL], code))
            if counts[UNAVAILABLE]:
                print("UNAVAILABLE is not a pass: evidence is incomplete.")
        return code

    # --------------------------------------------------------------- manifest
    def read_manifest(self):
        path = self.root / "versions/versions.json"
        try:
            values = json.loads(path.read_text(encoding="utf-8"))["minecraft"]
        except Exception as exc:
            self.manifest_problems.append("cannot read versions/versions.json: %s" % exc)
            return list(self.baseline.get("expected_versions", []))
        expected = self.baseline.get("expected_versions", [])
        if not isinstance(values, list) or not values or not all(isinstance(v, str) for v in values):
            self.manifest_problems.append("minecraft must be a non-empty string list")
            return list(expected)
        if len(set(values)) != len(values):
            self.manifest_problems.append("duplicate versions: %s" % values)
        if any(not re.fullmatch(VER, v) for v in values):
            self.manifest_problems.append("invalid version strings: %s" % values)
        if expected and set(values) != set(expected):
            self.manifest_problems.append("manifest %s != baseline expected %s" % (values, expected))
        return values

    # ------------------------------------------------------------- static code
    def check_static(self):
        self.nodes = list(self.versions)
        problems = list(self.manifest_problems)
        settings = read(self.root / "settings.gradle")
        stone = read(self.root / "stonecutter.gradle")
        if not re.search(r"include\s*\(?\s*['\"]shared['\"]", settings):
            problems.append("settings.gradle does not include shared")
        if "dev.kikugie.stonecutter" not in settings:
            problems.append("settings.gradle does not apply Stonecutter")
        problems.extend(registration_problems(settings, "versions", self.versions))
        problems.extend(registration_problems(stone, "nodes", self.versions))
        loom = parse_props(self.root / "gradle.properties").get("loom_version")
        if not loom:
            problems.append("root gradle.properties has no loom_version")
        elif not all('version "${loom_version}"' in read(path)
                     for path in (self.root / "build.gradle", self.root / "shared/build.gradle")):
            problems.append("Loom plugin version is not read from root loom_version in both build files")
        for v in re.findall(r"vcsVersion\s*=\s*['\"](" + VER + r")['\"]", settings):
            if v not in self.versions:
                problems.append("vcsVersion %s is not in versions.json" % v)
        java_expected = self.baseline.get("java_versions", {})
        for node in self.versions:
            path = self.root / "versions" / node / "gradle.properties"
            props = parse_props(path)
            if not props:
                problems.append("missing/empty versions/%s/gradle.properties" % node)
                continue
            for key in ("minecraft_version", "minecraft_mapping", "minecraft_dependency",
                        "java_version", "fabric_api_version", "malilib_version",
                        "malilib_dependency", "litematica_version", "litematica_dependency",
                        "syncmatica_version", "syncmatica_dependency"):
                if not props.get(key):
                    problems.append("%s: missing %s" % (node, key))
            if props.get("minecraft_version") != node:
                problems.append("%s: minecraft_version=%r" % (node, props.get("minecraft_version")))
            if props.get("minecraft_dependency") != node:
                problems.append("%s: minecraft_dependency must be exactly %r" % (node, node))
            if node in java_expected and props.get("java_version") != str(java_expected[node]):
                problems.append("%s: java_version=%r, expected %s"
                                % (node, props.get("java_version"), java_expected[node]))
            problems.extend(node_copy_problems(self.root, node))
        known = set(self.versions)
        nodes_dir = self.root / "versions"
        if nodes_dir.is_dir():
            for child in nodes_dir.iterdir():
                if child.is_dir() and child.name not in known and (child / "gradle.properties").is_file():
                    problems.append("versions/%s is not registered in versions.json" % child.name)
        self.add("versions", FAIL if problems else PASS,
                 "; ".join(problems[:12]) if problems else "manifest, settings/stonecutter, node properties and source layout agree")

        shared_problems = shared_source_problems(self.root)
        self.add("shared.sources", FAIL if shared_problems else PASS,
                 "; ".join(shared_problems[:12]) if shared_problems else
                 "shared is Java 21 with no MC/Fabric/MaLiLib references or Stonecutter conditions")

        main_problems = main_metadata_problems(self.root, self.main_roots)
        self.add("main.entrypoints_mixins", FAIL if main_problems else PASS,
                 "; ".join(main_problems[:12]) if main_problems else
                 "production entrypoints and every mixin class exist and are registered")

        self.check_test_layer_guards()
        self.load_catalog("static")
        self.check_registration_and_filters()
        self.check_optional_config()
        self.check_language_resources()

    def check_test_layer_guards(self):
        build = read(self.root / "build.gradle")
        problems = test_layer_source_set_problems(build)
        self.add("testlayers.source_sets", FAIL if problems else PASS,
                 "; ".join(problems[:12]) if problems else
                 "test roots and Foundation/optional runs are isolated from legacy gametest outputs")

        allowlists = self.baseline.get("guards", {}).get("allowlists", {})
        contracts = {
            "import_boundary": test_import_boundary_findings(self.root),
            "foundation_production": foundation_legacy_dependencies(self.root),
            "static_facade": static_facade_findings(self.root),
            "old_database": old_database_findings(self.root),
        }
        stale = []
        for name, actual in contracts.items():
            expected, config_problems = configured_allowlist(allowlists, name)
            added = sorted((actual - expected).items())
            check = "testlayers.import_boundary" if name == "import_boundary" else "legacy." + name
            details = ["%s -> %s (+%d)" % (source, target, count)
                       for (source, target), count in added]
            self.add(check, FAIL if details or config_problems else PASS,
                     "; ".join((config_problems + details)[:12]) if details or config_problems else
                     "no new %s dependencies" % name)
            stale.extend("%s: %s -> %s (stale %d)" % (name, source, target, count)
                         for (source, target), count in sorted((expected - actual).items()))
            stale.extend(config_problems)
        unknown = sorted(set(allowlists) - set(contracts)) if isinstance(allowlists, dict) else []
        if not isinstance(allowlists, dict):
            stale.append("guards.allowlists must be an object")
        stale.extend("unknown allowlist: %s" % name for name in unknown)
        self.add("guards.stale_allowlist", FAIL if stale else PASS,
                 "; ".join(stale[:12]) if stale else "all exact legacy exception entries are still live")

    def check_language_resources(self):
        contract = self.baseline.get("language_resources")
        problems = language_resource_problems(self.root, contract)
        if problems:
            self.add("lang.contract", FAIL, "; ".join(problems[:12]))
        else:
            self.add("lang.contract", PASS,
                     "%d locales, %d keys and placeholder contract match"
                     % (len(contract["locales"]), len(contract["expected_keys"])))

    # ------------------------------------------------------------- shared scope
    def check_shared(self):
        problems = shared_source_problems(self.root)
        self.add("shared.sources", FAIL if problems else PASS,
                 "; ".join(problems[:12]) if problems else "shared isolation rules hold")
        junit = junit_summary(self.root / "shared/build/test-results/test")
        if junit is None:
            self.add("shared.junit", UNAVAILABLE, "shared JUnit XML not available")
        else:
            issues = junit_issues(junit, self.baseline, "shared_min_tests")
            self.add("shared.junit", FAIL if issues else PASS,
                     "; ".join(issues) if issues else "%d tests, 0 skipped/failed/errors" % junit["tests"])
        count = spotbugs_count(self.root / "shared/build/reports/spotbugs/main.xml")
        limit = int(self.baseline.get("spotbugs", {}).get("shared_max", 0))
        if count is None:
            self.add("shared.spotbugs", UNAVAILABLE, "shared SpotBugs XML not available")
        else:
            self.add("shared.spotbugs", FAIL if count > limit else PASS,
                     "shared SpotBugs %d (max %d)" % (count, limit))
        rows = spotbugs_instances(self.root / "shared/build/reports/spotbugs/main.xml")
        if rows is not None:
            new_rows = new_spotbugs_findings(rows, self.baseline, "shared")
            self.add("shared.spotbugs.regressions", FAIL if new_rows else PASS,
                     "new findings: %s" % new_rows[:12] if new_rows else "no new shared SpotBugs findings")
        self.check_shared_jar()

    def check_shared_jar(self):
        candidates = [p for p in (self.root / "shared/build/libs").glob("shared-*.jar")
                      if not p.name.endswith("-sources.jar")]
        expected = "shared-%s.jar" % self.mod_version if self.mod_version else None
        if expected is None or not (self.root / "shared/build/libs" / expected).is_file():
            self.add("shared.jar", UNAVAILABLE,
                     "shared jar not built as %s (found %s)" % (expected, [p.name for p in candidates]))
            return
        try:
            zf = zipfile.ZipFile(str(self.root / "shared/build/libs" / expected))
        except Exception as exc:
            self.add("shared.jar", FAIL, "cannot open shared jar: %s" % exc)
            return
        classes = [n for n in zf.namelist() if n.endswith(".class")]
        problems = []
        for name in classes:
            data = zf.read(name)
            if any(marker in data for marker in FORBIDDEN_BYTES):
                problems.append("platform reference in %s" % name)
            if class_major(data) != 65:
                problems.append("non-Java-21 bytecode in %s" % name)
        leaked = sorted(set(classes) & expected_class_paths(self.root, shared_only=True))
        if leaked:
            problems.append("test classes leaked: %s" % leaked[:8])
        if any(not n.startswith("net/syncmaterial/") for n in classes):
            problems.append("shared jar contains non-business packages")
        self.add("shared.jar", FAIL if problems else PASS,
                 "; ".join(problems[:10]) if problems else
                 "%d shared classes, Java 21, no platform/test classes" % len(classes))

    # ------------------------------------------------------------------ test mods
    def load_catalog(self, scope):
        if self.catalog is not None:
            return self.catalog
        catalog = {}
        for mod_id, cfg in self.baseline.get("test_mods", {}).items():
            path = self.root / cfg.get("resources", "")
            check = "metadata.%s" % mod_id
            if not path.is_file():
                self.add(check, UNAVAILABLE, "test metadata not landed: %s" % cfg.get("resources"))
                self.catalog_incomplete.append(mod_id)
                continue
            try:
                data = json.loads(read(path))
            except Exception as exc:
                self.add(check, FAIL, "invalid fabric.mod.json: %s" % exc)
                self.catalog_incomplete.append(mod_id)
                continue
            entry_roots = [self.root / value for value in cfg.get("entry_roots", [])]
            problems, server, client, methods = validate_test_metadata(
                self.root, self.main_roots, self.test_roots, mod_id, data, entry_roots)
            root_problems = [value for value in problems if any(marker in value for marker in (
                "source root", "source roots", "class source missing", "duplicated across test", "adapter source"))]
            if root_problems:
                self.add("testlayers.source_sets", FAIL, "%s: %s" % (mod_id, "; ".join(root_problems[:8])))
            min_server = int(cfg.get("server_methods_min", 1))
            min_client = int(cfg.get("client_entries_min", 1))
            expected_client = self.baseline.get("client_entries_expected", {}).get(mod_id)
            if sum(len(v) for v in methods.values()) < min_server:
                problems.append("server methods < baseline minimum %d" % min_server)
            if len(client) < min_client:
                problems.append("client entries < baseline minimum %d" % min_client)
            if expected_client is not None and len(client) != int(expected_client):
                problems.append("client entries %d != baseline expected %d" % (len(client), int(expected_client)))
            if problems:
                self.add(check, FAIL, "; ".join(problems[:12]))
                self.catalog_incomplete.append(mod_id)
            else:
                self.add(check, PASS, "%d server classes/%d methods, %d client classes, adapters=%s"
                         % (len(server), sum(len(v) for v in methods.values()), len(client),
                            sorted(data.get("languageAdapters", {}).keys())))
            catalog[mod_id] = {"data": data, "server": server, "client": client,
                               "methods": methods, "path": path}
        self.catalog = catalog
        return catalog

    def check_registration_and_filters(self):
        catalog = self.catalog or {}
        actual_server, actual_client = scan_actual_tests(self.root, self.test_roots)
        registered_server, registered_client, owner = set(), set(), defaultdict(list)
        for mod_id, info in catalog.items():
            for entry in info["server"]:
                registered_server.add(entry[0])
                owner[entry[0]].append(mod_id)
            for entry in info["client"]:
                registered_client.add(entry[0])
                owner[entry[0]].append(mod_id)
        problems = ["registered in multiple metadata files: %s" % sorted(k for k, v in owner.items() if len(v) > 1)]
        problems = [p for p in problems if not p.endswith("[]")]
        problems += ["unregistered server tests: %s" % sorted(set(actual_server) - registered_server)]
        problems += ["unregistered client tests: %s" % sorted(set(actual_client) - registered_client)]
        problems += ["registered server classes without @GameTest: %s" % sorted(registered_server - set(actual_server))]
        problems += ["registered client classes without FabricClientGameTest: %s" % sorted(registered_client - set(actual_client))]
        problems = [p for p in problems if not p.endswith("[]")]
        if self.catalog_incomplete:
            self.add("metadata.registration", UNAVAILABLE,
                     "cannot fully verify registration; missing metadata %s; %s"
                     % (self.catalog_incomplete, "; ".join(problems[:8])))
        else:
            self.add("metadata.registration", FAIL if problems else PASS,
                     "; ".join(problems[:10]) if problems else
                     "all %d server and %d client test classes registered exactly once"
                     % (len(actual_server), len(actual_client)))

        counts_problems = server_source_count_problems(self.baseline, catalog)
        self.add("selection.server_counts", FAIL if counts_problems else PASS,
                 "; ".join(counts_problems) if counts_problems else
                 "legacy runtime count is 40 registered methods + minecraft:always_pass = 41")
        filter_problems = []
        build = code_text(read(self.root / "build.gradle"), keep_strings=True)
        declared_filters = re.findall(r"\bproperty\s*\(?\s*['\"]fabric-api\.gametest\.filter['\"]\s*,\s*"
                                      r"['\"]([^'\"]*)['\"]", build)
        if any(not value.strip() for value in declared_filters):
            filter_problems.append("build.gradle contains an empty GameTest filter")
        for mod_id, pattern in self.baseline.get("server_filters", {}).items():
            if not isinstance(pattern, str) or not pattern.strip():
                filter_problems.append("%s has an empty/invalid server filter" % mod_id)
                continue
            if pattern not in declared_filters:
                filter_problems.append("build.gradle lacks filter property %r" % pattern)
                continue
            info = catalog.get(mod_id)
            if info is None:
                self.add("metadata.filters", UNAVAILABLE,
                         "cannot verify %s selection until metadata exists" % mod_id)
                return
            ids = [gametest_id(mod_id, fqcn, method)
                   for fqcn, methods in info["methods"].items() for method in methods]
            matches = [i for i in ids if fnmatch.fnmatchcase(i, pattern)]
            if not matches:
                filter_problems.append("%s matches 0/%d tests" % (pattern, len(ids)))
            elif len(matches) != len(ids):
                filter_problems.append("%s selects %d/%d tests" % (pattern, len(matches), len(ids)))
        self.add("metadata.filters", FAIL if filter_problems else PASS,
                 "; ".join(filter_problems) if filter_problems else "server filters select every registered @GameTest method")

    def check_optional_config(self):
        build = read(self.root / "build.gradle")
        stone = read(self.root / "stonecutter.gradle")
        problems = []
        for name in ("optionalGameTest", "optionalFoundationGameTest",
                     "optionalClientGameTest", "optionalFoundationClientGameTest"):
            run_name = "run" + name[0].upper() + name[1:]
            if name not in build:
                problems.append("optional run config missing: %s" % name)
            if run_name not in stone:
                problems.append("optional aggregate task missing: %s" % run_name)
        if "fabric.debug.disableModIds" not in build:
            problems.append("optional runs do not disable optional mods")
        for token in ("malilib", "litematica", "syncmatica"):
            if token not in build:
                problems.append("optional classpath exclusion lacks %s" % token)
        if "syncmaterial-optional-test" not in build:
            problems.append("optional test mod is not registered")
        if "spotbugsOptionaltest" not in build:
            problems.append("spotbugsOptionaltest is not disabled")
        if "src/optionaltest/resources" not in build:
            problems.append("optionaltest resources sourceSet missing")
        self.add("metadata.optional.config", FAIL if problems else PASS,
                 "; ".join(problems) if problems else "four optional runs and classpath exclusions are configured")

    # ------------------------------------------------------------------- unit
    def check_unit(self, node):
        self.check_test_class_outputs(node)
        base = self.root / "versions" / node / "build/test-results"
        primary = junit_summary(base / "test")
        legacy = junit_summary(base / "legacyTest")
        check = "selection.junit_suites.%s" % node
        if primary is None or legacy is None:
            missing = [name for name, summary in (("test", primary), ("legacyTest", legacy))
                       if summary is None]
            has_evidence = primary is not None or legacy is not None or any(
                (base / name).is_dir() for name in ("test", "legacyTest"))
            status = FAIL if has_evidence else UNAVAILABLE
            self.add(check, status, "missing/empty JUnit task results: %s" % ", ".join(missing))
            self.add("unit.%s" % node, status, "complete test + legacyTest JUnit XML not available")
            return
        summary, issues = merge_platform_junit(primary, legacy)
        issues.extend(junit_issues(summary, self.baseline, "platform_min_tests"))
        overlap = summary["classes"] & source_fqcns(self.root / "shared/src/test/java")
        if overlap:
            issues.append("platform results duplicate shared tests: %s" % sorted(overlap)[:8])
        message = ("; ".join(issues) if issues else
                   "%d tests (test=%d legacyTest=%d), 0 skipped/failed/errors"
                   % (summary["tests"], primary["tests"], legacy["tests"]))
        self.add(check, FAIL if issues else PASS, message)
        self.add("unit.%s" % node, FAIL if issues else PASS, message)

    def check_test_class_outputs(self, node):
        catalog = self.load_catalog("unit")
        expected = test_mod_class_outputs(self.root, node, catalog, self.test_roots)
        missing = []
        for label, path in expected:
            try:
                with path.open("rb") as stream:
                    header = stream.read(8)
                if class_major(header) is None or len(header) < 8:
                    missing.append(label + " (invalid class file)")
            except OSError:
                missing.append(label)
        output_dirs = [self.root / "versions" / node / "build/classes/java" / name
                       for name in ("foundationtest", "optionaltest")]
        if not expected:
            self.add("testlayers.class_outputs.%s" % node, UNAVAILABLE,
                     "Foundation/optional entry metadata is unavailable")
        elif not any(directory.is_dir() for directory in output_dirs):
            self.add("testlayers.class_outputs.%s" % node, UNAVAILABLE,
                     "Foundation/optional compiled source set outputs are not available")
        else:
            self.add("testlayers.class_outputs.%s" % node, FAIL if missing else PASS,
                     "missing/invalid compiled entry classes: %s" % missing[:12] if missing else
                     "%d Foundation/optional entries and common adapters exist in their own outputs"
                     % len(expected))

    # ---------------------------------------------------------------- server
    def check_server(self, node):
        self.check_test_class_outputs(node)
        catalog = self.load_catalog("server")
        self.server_run(node, "legacy", "syncmaterial-test",
                        self.root / ".runs" / node / "legacy-server/logs/latest.log", None, catalog)
        self.server_run(node, "foundation", "syncmaterial-foundation-test",
                        self.root / ".runs" / node / "foundation-server/logs/latest.log",
                        self.baseline.get("server_filters", {}).get("syncmaterial-foundation-test"), catalog)
        self.check_foundation_run_database(node, ("foundation-server",))

    def check_foundation_run_database(self, node, labels):
        problems = foundation_run_database_problems(self.root, node, labels)
        self.add("legacy.old_database.%s" % node, FAIL if problems else PASS,
                 "; ".join(problems[:12]) if problems else
                 "no syncmaterial.db(-wal/-shm) in: %s" % ", ".join(labels))

    def server_run(self, node, label, mod_id, log, pattern, catalog, scope="server"):
        check = "%s.%s.%s" % (scope, node, label)
        if mod_id != "syncmaterial-test" and (not isinstance(pattern, str) or not pattern.strip()):
            self.add(check, FAIL, "Foundation/optional server run has an empty or missing GameTest filter")
            return
        if not log.is_file():
            self.add(check, UNAVAILABLE, "server GameTest log not available/empty: %s"
                     % log.relative_to(self.root))
            return
        try:
            text = run_log_text(log)
        except (OSError, EOFError) as error:
            self.add(check, FAIL, "cannot read complete server run log: %s" % error)
            return
        if not text.strip():
            self.add(check, UNAVAILABLE, "server GameTest log is empty")
            return
        problems = []
        if "found no tests" in text.lower():
            problems.append("selection found no tests")
        if re.search(r"\d+\s+required tests failed\s*:\(", text):
            problems.append("required tests failed")
        if re.search(r"\d+\s+optional tests failed", text):
            problems.append("optional tests failed")
        complete = re.findall(r"=========\s*(\d+)\s+GAME TESTS COMPLETE IN\b", text)
        passed = re.findall(r"All\s+(\d+)\s+required tests passed\s*:\)", text)
        if not complete or not passed:
            self.add(check, FAIL if problems else UNAVAILABLE,
                     "; ".join(problems) if problems else "no completed GameTest summary yet")
            return
        count, ok_count = int(complete[-1]), int(passed[-1])
        batch = re.findall(r"Running test environment .*?\((\d+)\s+tests?\)", text)
        if count <= 0 or count != ok_count:
            problems.append("completed=%d passed=%d" % (count, ok_count))
        if batch and int(batch[-1]) != count:
            problems.append("batch=%s completed=%d" % (batch[-1], count))
        expected = self.baseline.get("server_run_test_counts", {}).get(label)
        if expected is not None and count != int(expected):
            problems.append("completed=%d != baseline %d" % (count, int(expected)))
        if pattern:
            selection = re.findall(r"Will run tests matching\s+(\S+)\s+\((\d+)\s+tests?\)", text)
            if not selection:
                problems.append("missing filtered selection line")
            else:
                seen, selected = selection[-1][0], int(selection[-1][1])
                info = catalog.get(mod_id)
                expected_count = (count_filter_matches(info, mod_id, pattern) if info else None)
                if seen != pattern:
                    problems.append("selection pattern %r != %r" % (seen, pattern))
                if selected <= 0:
                    problems.append("filtered selection is zero")
                if expected_count is not None and selected != expected_count:
                    problems.append("selected=%d metadata=%d" % (selected, expected_count))
                if expected_count is not None and count != expected_count:
                    problems.append("completed=%d metadata=%d" % (count, expected_count))
        self.add(check, FAIL if problems else PASS,
                 "; ".join(problems) if problems else "%d/%d required tests passed" % (ok_count, count))

    # ---------------------------------------------------------------- client
    def check_client(self, node):
        self.check_test_class_outputs(node)
        catalog = self.load_catalog("client")
        self.client_run(node, "legacy-client", "syncmaterial-test", catalog)
        self.client_run(node, "foundation-client", "syncmaterial-foundation-test", catalog)
        self.check_foundation_run_database(node, ("foundation-client",))

    def client_run(self, node, label, mod_id, catalog, scope="client"):
        check = "%s.%s.%s" % (scope, node, label)
        log = self.root / ".runs" / node / label / "logs/latest.log"
        if not log.is_file():
            self.add(check, UNAVAILABLE, "client GameTest log not available/empty: %s"
                     % log.relative_to(self.root))
            return
        try:
            text = run_log_text(log)
        except (OSError, EOFError) as error:
            self.add(check, FAIL, "cannot read complete client run log: %s" % error)
            return
        if not text.strip():
            self.add(check, UNAVAILABLE, "client GameTest log is empty")
            return
        info = catalog.get(mod_id)
        if info is None:
            self.add(check, UNAVAILABLE, "metadata for %s is not available" % mod_id)
            return
        tags = client_tags(text)
        problems = []
        if any(t[0] == "FAIL" for t in tags):
            problems.append("FAIL tags: %s" % ["%s/%s" % (t[1], t[2]) for t in tags if t[0] == "FAIL"][:8])
        validate_tags(problems, mod_id, [e[0] for e in info["client"]], tags)
        tagged_mods = sorted({t[1] for t in tags} - {mod_id})
        for other in tagged_mods:
            other_info = catalog.get(other)
            if other_info is None:
                continue
            validate_tags(problems, other, [e[0] for e in other_info["client"]], tags)
        if not tags:
            problems.append("no SYNCMATERIAL_CLIENT_TEST_START/PASS/FAIL tags; cannot prove execution")
        self.add(check, FAIL if problems else PASS,
                 "; ".join(problems[:10]) if problems else
                 "%d client tests START+PASS exactly once" % len(info["client"]))

    # -------------------------------------------------------------- optional
    def check_optional(self, node, environment="all"):
        self.check_test_class_outputs(node)
        labels = []
        if environment in ("all", "server"):
            labels.append("optional-foundation-server")
        if environment in ("all", "client"):
            labels.append("optional-foundation-client")
        self.check_foundation_run_database(node, labels)
        catalog = self.load_catalog("optional")
        mod_id = "syncmaterial-optional-test"
        if mod_id not in catalog:
            self.add("optional.%s" % node, UNAVAILABLE,
                     "optional test metadata/classes not landed")
            return
        pattern = self.baseline.get("server_filters", {}).get(mod_id)
        if environment in ("all", "server"):
            self.server_run(node, "optional-legacy-server", mod_id,
                            self.root / ".runs" / node / "optional-legacy-server/logs/latest.log",
                            pattern, catalog, "optional")
            self.server_run(node, "optional-foundation-server", mod_id,
                            self.root / ".runs" / node / "optional-foundation-server/logs/latest.log",
                            pattern, catalog, "optional")
        if environment in ("all", "client"):
            self.client_run(node, "optional-legacy-client", mod_id, catalog, "optional")
            self.client_run(node, "optional-foundation-client", mod_id, catalog, "optional")

    # --------------------------------------------------------------- package
    def check_package(self, node):
        check = "package.%s" % node
        libs = self.root / "versions" / node / "build/libs"
        expected = libs / ("SyncMaterial-%s-%s.jar" % (node, self.mod_version))
        jars = sorted(p for p in libs.glob("SyncMaterial-*.jar")
                      if not p.name.endswith(("-sources.jar", "-javadoc.jar")))
        if not expected.is_file():
            if jars:
                self.add(check, FAIL, "expected %s, found %s" % (expected.name, [p.name for p in jars]))
            else:
                self.add(check, UNAVAILABLE, "prod jar not built: %s" % expected.name)
            return
        if [p.name for p in jars] != [expected.name]:
            self.add(check, FAIL, "unexpected extra production jars: %s" % [p.name for p in jars if p != expected])
            return
        try:
            outer = zipfile.ZipFile(str(expected))
            meta = json.loads(outer.read("fabric.mod.json").decode("utf-8"))
        except Exception as exc:
            self.add(check, FAIL, "cannot read prod jar metadata: %s" % exc)
            return
        problems, pending = [], False
        top = {n for n in outer.namelist() if n.endswith(".class")}
        if meta.get("id") != "syncmaterial":
            problems.append("id=%r" % meta.get("id"))
        if meta.get("version") != "%s-%s" % (node, self.mod_version):
            problems.append("version=%r" % meta.get("version"))
        if version_values(meta.get("depends", {}).get("minecraft")) != [node]:
            problems.append("depends.minecraft=%r, expected [%r]"
                            % (meta.get("depends", {}).get("minecraft"), node))
        java_version = self.baseline.get("java_versions", {}).get(node)
        java_dep = version_values(meta.get("depends", {}).get("java"))
        if java_dep:
            if java_dep != [">=%s" % java_version]:
                problems.append("depends.java=%r, expected ['>=%s']" % (java_dep, java_version))
        else:
            pending = True
        major_expected = int(java_version) + 44 if java_version is not None else None
        wrong_major = sorted({class_major(outer.read(n)) for n in top} - {major_expected})
        if wrong_major:
            problems.append("top-level class majors %s != expected %s" % (wrong_major, major_expected))

        declared = [j.get("file") if isinstance(j, dict) else j for j in meta.get("jars", []) or []]
        actual = sorted(n for n in outer.namelist()
                        if n.startswith("META-INF/jars/") and n.endswith(".jar"))
        if set(declared) != set(actual):
            problems.append("fabric.mod.json jars %s != actual %s" % (declared, actual))
        shared = [n for n in actual if re.search(r"(^|/)shared-[^/]*\.jar$", n)]
        sqlite = [n for n in actual if re.search(r"(^|/)sqlite-jdbc-[^/]*\.jar$", n)]
        if len(shared) != 1:
            problems.append("shared nested %d times: %s" % (len(shared), shared))
        if len(sqlite) != 1:
            problems.append("sqlite nested %d times: %s" % (len(sqlite), sqlite))

        closure = walk_jars(outer, expected.name)
        providers = defaultdict(set)
        raw_dupes, test_paths, versioned = [], expected_class_paths(self.root), 0
        all_classes = set()
        for label, names, _ in closure:
            dup = [n for n, c in Counter(names).items() if c > 1]
            if dup:
                raw_dupes.append("%s: %s" % (label, dup[:4]))
            for name in names:
                if not name.endswith(".class"):
                    continue
                logical = logical_class(name)
                if logical is None or logical == "module-info.class":
                    continue
                all_classes.add(logical)
                providers[logical].add(label)
                if name.startswith("META-INF/versions/"):
                    versioned += 1
        dupes = sorted((k, sorted(v)) for k, v in providers.items() if len(v) > 1)
        if raw_dupes:
            problems.append("duplicate zip entries: %s" % raw_dupes[:4])
        if dupes:
            problems.append("duplicate classes across jars: %s"
                            % ["%s <- %s" % (k, v) for k, v in dupes[:8]])
        leaked = sorted(p for p in all_classes
                        if p in test_paths or is_test_class(p))
        if leaked:
            problems.append("test/fixture classes in prod: %s" % leaked[:8])
        shared_label = next((l for l, _, _ in closure
                             if re.search(r"!META-INF/jars/shared-[^!]*\.jar$", l)), None)
        if shared_label:
            shared_classes = next(names for l, names, _ in closure if l == shared_label)
            shared_classes = set(n for n in shared_classes if n.endswith(".class"))
            if top & shared_classes:
                problems.append("top-level duplicates shared classes: %s" % sorted(top & shared_classes)[:8])
        else:
            problems.append("nested shared jar not found in closure")
        problems.extend(binary_entry_problems(outer, meta, top))
        if problems:
            self.add(check, FAIL, "; ".join(problems[:10]))
        elif pending:
            self.add(check, UNAVAILABLE,
                     "%s ok, but final build has no depends.java yet (source template declares >=${java_version})"
                     % expected.name)
        else:
            self.add(check, PASS, "%s: minecraft=%s java>=%s major=%s, shared/sqlite once, %d MR entries"
                     % (expected.name, node, java_version, major_expected, versioned))

    # -------------------------------------------------------------- spotbugs
    def check_spotbugs(self, node):
        count = spotbugs_count(self.root / "versions" / node / "build/reports/spotbugs/main.xml")
        limit = int(self.baseline.get("spotbugs", {}).get("platform_max", 0))
        if count is None:
            self.add("spotbugs.%s" % node, UNAVAILABLE, "SpotBugs XML not available")
        else:
            self.add("spotbugs.%s" % node, FAIL if count > limit else PASS,
                     "SpotBugs %d (max %d)" % (count, limit))
            rows = spotbugs_instances(self.root / "versions" / node / "build/reports/spotbugs/main.xml")
            new_rows = new_spotbugs_findings(rows, self.baseline, node)
            self.add("spotbugs.regressions.%s" % node, FAIL if new_rows else PASS,
                     "new findings: %s" % new_rows[:12] if new_rows else "no new platform SpotBugs findings")


# ------------------------------------------------------------------ helpers
def read(path):
    try:
        return Path(path).read_text(encoding="utf-8", errors="replace")
    except Exception:
        return ""


def run_log_text(latest):
    """Read the current run across midnight rollovers, never borrowing an older launch."""
    latest = Path(latest)
    if not latest.is_file():
        return ""
    rotations = []
    for path in latest.parent.iterdir():
        match = re.fullmatch(r"(\d{4}-\d{2}-\d{2})-(\d+)\.log\.gz", path.name)
        if match:
            rotations.append((match.group(1), int(match.group(2)), path))
    paths = [row[2] for row in sorted(rotations)] + [latest]
    chunks = []
    remaining = MAX_RUN_LOG_BYTES
    for path in paths:
        opener = gzip.open if path.suffix == ".gz" else open
        with opener(path, "rb") as stream:
            data = stream.read(remaining + 1)
        if len(data) > remaining:
            raise OSError("run logs exceed the %d-byte evidence limit" % MAX_RUN_LOG_BYTES)
        remaining -= len(data)
        chunks.append(data.decode("utf-8", errors="replace"))
    text = "\n".join(chunks)
    launches = list(re.finditer(r"(?m)^.*\(FabricLoader/GameProvider\) Loading Minecraft\b.*$", text))
    return text[launches[-1].start():] if launches else text


def parse_props(path):
    props = {}
    for line in read(path).splitlines():
        line = line.strip()
        if line and not line.startswith("#") and "=" in line:
            key, value = line.split("=", 1)
            props[key.strip()] = value.strip()
    return props


def prop(path, key):
    return parse_props(path).get(key)


def language_placeholder_counts(text):
    """Count Java-format argument placeholders without treating prose % as one."""
    counts = Counter()
    index = 0
    while index < len(text):
        if text[index] != "%":
            index += 1
            continue
        cursor = index + 1
        if cursor < len(text) and text[cursor] in "%n":
            index = cursor + 1
            continue
        match = re.match(r"\d+\$", text[cursor:])
        if match:
            cursor += match.end()
        while cursor < len(text) and text[cursor] in LANG_FLAGS:
            cursor += 1
        while cursor < len(text) and text[cursor].isdigit():
            cursor += 1
        if cursor < len(text) and text[cursor] == ".":
            precision = cursor + 1
            while precision < len(text) and text[precision].isdigit():
                precision += 1
            if precision > cursor + 1:
                cursor = precision
        if cursor < len(text) and text[cursor] in LANG_CONVERSIONS:
            counts[text[cursor]] += 1
            index = cursor + 1
        else:
            index += 1
    return counts


def read_language_json(path):
    """Read one locale file, reporting BOM, duplicate keys and invalid values."""
    path = Path(path)
    problems = []
    try:
        raw = path.read_bytes()
    except OSError as exc:
        return {}, [f"{path.name}: cannot read: {exc}"]
    if raw.startswith(LANG_BOMS):
        problems.append(f"{path.name}: byte-order mark is not allowed")
    try:
        text = raw.decode("utf-8-sig")
    except UnicodeDecodeError as exc:
        return {}, problems + [f"{path.name}: not valid UTF-8: {exc}"]
    duplicates = []

    def object_pairs(pairs):
        seen = set()
        for key, _value in pairs:
            if key in seen:
                duplicates.append(key)
            seen.add(key)
        return dict(pairs)

    try:
        data = json.loads(text, object_pairs_hook=object_pairs)
    except json.JSONDecodeError as exc:
        return {}, problems + [f"{path.name}: invalid JSON: {exc}"]
    if not isinstance(data, dict):
        return {}, problems + [f"{path.name}: root must be a JSON object"]
    if duplicates:
        problems.append(f"{path.name}: duplicate keys: {sorted(set(duplicates))}")
    bad_values = sorted(key for key, value in data.items() if not isinstance(value, str))
    if bad_values:
        problems.append(f"{path.name}: non-string values: {bad_values[:8]}")
    return data, problems


def language_resource_problems(root, contract):
    """Validate locale files against the baseline key set and placeholder contract."""
    root = Path(root)
    if not isinstance(contract, dict):
        return ["baseline language_resources is missing or not an object"]
    directory_name = contract.get("directory")
    reference = contract.get("reference")
    locales = contract.get("locales")
    expected_keys = contract.get("expected_keys")
    placeholders = contract.get("placeholders", {})
    problems = []
    if not isinstance(directory_name, str) or not directory_name:
        problems.append("language_resources.directory must be a non-empty string")
    if not isinstance(reference, str) or not reference:
        problems.append("language_resources.reference must be a non-empty string")
    if not isinstance(locales, list) or not locales or not all(
            isinstance(value, str) and value for value in locales):
        problems.append("language_resources.locales must be a non-empty string list")
    elif len(set(locales)) != len(locales):
        problems.append("language_resources.locales has duplicates")
    elif reference not in locales:
        problems.append("language_resources.reference is not in locales")
    if not isinstance(expected_keys, list) or not expected_keys or not all(
            isinstance(value, str) and value for value in expected_keys):
        problems.append("language_resources.expected_keys must be a non-empty string list")
    elif len(set(expected_keys)) != len(expected_keys):
        problems.append("language_resources.expected_keys has duplicates")
    if not isinstance(placeholders, dict):
        problems.append("language_resources.placeholders must be an object")
        placeholders = {}
    else:
        for key, counts in placeholders.items():
            if not isinstance(counts, dict) or not counts or not all(
                    isinstance(kind, str) and kind in LANG_CONVERSIONS
                    and isinstance(amount, int) and amount > 0
                    for kind, amount in counts.items()):
                problems.append(f"language_resources.placeholders[{key!r}] is invalid")
                break
        unknown = sorted(set(placeholders) - set(expected_keys)) \
            if isinstance(expected_keys, list) and all(
                isinstance(value, str) for value in expected_keys) else []
        if unknown:
            problems.append(f"language_resources.placeholders has unknown keys: {unknown[:8]}")
    if problems:
        return problems
    directory = root / directory_name
    if not directory.is_dir():
        return [f"language directory missing: {directory_name}"]
    expected = set(expected_keys)
    expected_names = {locale + ".json" for locale in locales}
    actual_names = {path.name for path in directory.glob("*.json") if path.is_file()}
    missing_names = sorted(expected_names - actual_names)
    unexpected_names = sorted(actual_names - expected_names)
    if missing_names:
        problems.append(f"missing language files: {missing_names}")
    if unexpected_names:
        problems.append(f"unexpected language files: {unexpected_names}")
    for locale in locales:
        path = directory / (locale + ".json")
        if not path.is_file():
            continue
        data, read_problems = read_language_json(path)
        problems.extend(read_problems)
        missing = sorted(expected - set(data))
        unexpected = sorted(set(data) - expected)
        if missing:
            problems.append(f"{path.name}: missing keys ({len(missing)}): {missing[:8]}")
        if unexpected:
            problems.append(f"{path.name}: unexpected keys ({len(unexpected)}): {unexpected[:8]}")
        for key in sorted(expected & set(data)):
            if not isinstance(data[key], str):
                continue
            actual = dict(language_placeholder_counts(data[key]))
            wanted = placeholders.get(key, {})
            if actual != wanted:
                problems.append(f"{path.name}: placeholder mismatch for {key!r}: "
                                f"expected {wanted} got {actual}")
    return problems


def registration_problems(text, keyword, versions):
    if not text:
        return ["missing %s" % keyword]
    if "versions.json" in text:
        return []
    literals = re.findall(r"['\"](" + VER + r")['\"]", text)
    match = re.search(keyword + r"\s*(?:\(([^)]*)\)|([^\n]+))", text)
    if match and "versions.json" in text[match.start():match.start() + 400]:
        return []
    if not literals:
        return ["cannot determine %s registration from versions.json or a literal list" % keyword]
    if set(literals) != set(versions):
        return ["%s literals %s != versions.json %s" % (keyword, literals, versions)]
    return []


def node_copy_problems(root, node):
    base = root / "versions" / node
    skip = {"build", "logs", "mods", "config", ".fabric", ".gradle", "run", "saves",
            "screenshots", "crash-reports", "world", "resourcepacks", "shaderpacks"}
    problems = []
    for dirpath, dirnames, filenames in os.walk(str(base)):
        rel = Path(dirpath).relative_to(base)
        if rel.parts and rel.parts[0] in skip:
            dirnames[:] = []
            continue
        dirnames[:] = [d for d in dirnames if d not in skip]
        if "src" in dirnames or "net" in dirnames:
            problems.append("business source directory under versions/%s/%s" % (node, rel))
        for name in filenames:
            if name.endswith((".java", ".kt", ".kts", ".groovy", ".scala")) or name == "build.gradle":
                problems.append("business source file versions/%s/%s" % (node, rel / name))
    return problems


def shared_source_problems(root):
    main = root / "shared/src/main/java"
    src = root / "shared/src"
    if not main.is_dir() or not list(main.rglob("*.java")):
        return ["shared/src/main/java is missing or empty"]
    problems = []
    for path in main.rglob("*.java"):
        text = read(path)
        for marker in FORBIDDEN_TEXT:
            if marker in text:
                problems.append("%s references %s" % (path.relative_to(root), marker))
                break
    for path in src.rglob("*.java"):
        text = read(path)
        for line in text.splitlines():
            if line.strip().startswith("import ") and re.search(
                    r"\b(net\.minecraft|net\.fabricmc|fi\.dy\.masa)\b", line):
                problems.append("%s imports a platform package" % path.relative_to(root))
        if "//?" in text or "/*?" in text or "stonecutter" in text.lower():
            problems.append("%s contains a Stonecutter condition" % path.relative_to(root))
    build = read(root / "shared/build.gradle")
    cleaned = "\n".join(line for line in build.splitlines()
                        if not line.strip().startswith("//") and "fabric-loom-companion" not in line)
    for token in ("net.fabricmc", "net.minecraft", "fi.dy.masa", "maven.modrinth",
                  "malilib", "litematica", "syncmatica", "minecraft"):
        if token in cleaned:
            problems.append("shared/build.gradle has forbidden token %s" % token)
    if not re.search(r"JavaLanguageVersion\.of\s*\(\s*21\s*\)", build) or "VERSION_21" not in build:
        problems.append("shared is not compiled for Java 21")
    for plugin in ("java-library", "jacoco", "com.github.spotbugs"):
        if plugin not in build:
            problems.append("shared/build.gradle lacks %s" % plugin)
    if "jacocoTestReport" not in build or "spotbugsMain" not in build or "xml.required = true" not in build:
        problems.append("shared JaCoCo/SpotBugs report is not enabled")
    return problems


def main_metadata_problems(root, main_roots):
    path = root / "src/main/resources/fabric.mod.json"
    if not path.is_file():
        return ["missing src/main/resources/fabric.mod.json"]
    try:
        meta = json.loads(read(path))
    except Exception as exc:
        return ["invalid fabric.mod.json: %s" % exc]
    problems = []
    if meta.get("id") != "syncmaterial":
        problems.append("id=%r, expected syncmaterial" % meta.get("id"))
    for key in ("main", "client"):
        values, err = entrypoints(meta, key)
        if err:
            problems.append(err)
        elif not values:
            problems.append("entrypoints.%s is empty" % key)
        for value, _ in values:
            if find_class(root, value, main_roots) is None:
                problems.append("entrypoint class missing: %s" % value)
    depends = meta.get("depends", {})
    if depends.get("java") != ">=${java_version}":
        problems.append("source fabric.mod.json depends.java=%r, expected '>=${java_version}'" % depends.get("java"))
    if "java_version" not in read(root / "build.gradle"):
        problems.append("root processResources does not expand java_version")
    configs = meta.get("mixins", [])
    if isinstance(configs, str):
        configs = [configs]
    if not configs:
        problems.append("no mixin config declared")
    registered = set()
    for config_name in configs:
        try:
            config = json.loads(read(root / "src/main/resources" / config_name))
        except Exception:
            problems.append("missing/invalid mixin config %s" % config_name)
            continue
        package = config.get("package", "")
        names = []
        for key in ("mixins", "client", "server"):
            values, err = string_list(config.get(key, []))
            if err:
                problems.append("%s.%s: %s" % (config_name, key, err))
            names.extend(values)
        for name in names:
            registered.add(name)
            rel = package.replace(".", "/") + "/" + name.replace(".", "/") + ".java"
            if not any((base / rel).is_file() for base in main_roots):
                problems.append("mixin class missing: %s.%s" % (package, name))
    mixin_dir = root / "src/main/java/net/syncmaterial/syncmaterial/mixin"
    if mixin_dir.is_dir():
        for source in mixin_dir.glob("*.java"):
            if re.search(r"@Mixin\b", read(source)) and source.stem not in registered:
                problems.append("mixin not registered: %s" % source.name)
    return problems


def entrypoints(meta, key):
    raw = meta.get("entrypoints", {}).get(key, [])
    if isinstance(raw, str):
        raw = [raw]
    if not isinstance(raw, list):
        return [], "%s entrypoints must be a list" % key
    result = []
    for item in raw:
        if isinstance(item, str) and item.strip():
            result.append((item.strip(), None))
        elif isinstance(item, dict) and isinstance(item.get("value"), str) and item["value"].strip():
            result.append((item["value"].strip(), item.get("adapter")))
        else:
            return [], "invalid %s entrypoint: %r" % (key, item)
    return result, None


def string_list(value):
    if isinstance(value, str):
        return [value], None
    if isinstance(value, list) and all(isinstance(v, str) for v in value):
        return list(value), None
    return [], "expected string or string list"


def validate_test_metadata(root, main_roots, test_roots, mod_id, meta, entry_roots=()):
    problems = []
    own = TEST_MOD_SOURCE_SETS.get(mod_id)
    allowed_roots = [root / "src" / own / "java", root / "src/gametestcommon/java"] if own else list(test_roots)
    if entry_roots and set(map(Path, entry_roots)) != set(allowed_roots):
        problems.append("baseline entry_roots differs from the corresponding test mod/common source roots")
    entry_roots = allowed_roots
    if meta.get("id") != mod_id:
        problems.append("id=%r, expected %r" % (meta.get("id"), mod_id))
    adapters = meta.get("languageAdapters", {})
    if not isinstance(adapters, dict):
        problems.append("languageAdapters is not an object")
        adapters = {}
    server, client = [], []
    for key in ("fabric-gametest", "fabric-client-gametest"):
        values, err = entrypoints(meta, key)
        if err:
            problems.append(err)
            continue
        if key == "fabric-gametest":
            server = values
        else:
            client = values
        seen = set()
        for value, adapter in values:
            if value in seen:
                problems.append("duplicate entry %s" % value)
            seen.add(value)
            sources = find_classes(root, value, test_roots)
            source = sources[0] if sources else None
            if source is None:
                problems.append("class source missing: %s" % value)
                continue
            if len(sources) > 1:
                problems.append("entry class is duplicated across test source sets: %s" % value)
            if entry_roots and not all(any(is_below(path, base) for base in entry_roots) for path in sources):
                problems.append("entry is outside the test mod source root or gametestcommon: %s (%s)"
                                % (value, source.relative_to(root)))
            if find_class(root, value, main_roots) is not None:
                problems.append("test entry is in main sources: %s" % value)
            if not re.search(r"\b(?:class|interface|enum|record)\s+" + re.escape(value.rsplit(".", 1)[-1])
                             + r"\b", code_text(read(source))):
                problems.append("entry class is not declared in its source file: %s" % value)
            if adapter is not None:
                target = adapters.get(adapter)
                if not isinstance(target, str):
                    problems.append("%s uses unknown adapter key %r" % (value, adapter))
                elif find_class(root, target, test_roots) is None:
                    problems.append("adapter target missing: %s" % target)
                else:
                    adapter_sources = find_classes(root, target, test_roots)
                    if len(adapter_sources) != 1:
                        problems.append("adapter source is duplicated: %s" % target)
                    if not all(any(is_below(path, base) for base in entry_roots) for path in adapter_sources):
                        problems.append("adapter is outside the test mod source root or gametestcommon: %s" % target)
                    text = read(adapter_sources[0])
                    if "LanguageAdapter" not in text or not all(
                            marker in text for marker in
                            ("SYNCMATERIAL_CLIENT_TEST_START", "SYNCMATERIAL_CLIENT_TEST_PASS",
                             "SYNCMATERIAL_CLIENT_TEST_FAIL")):
                        problems.append("adapter %s does not implement reporting LanguageAdapter" % target)
    methods = {}
    for value, _ in server:
        source = find_class(root, value, test_roots)
        if source:
            methods[value] = gametest_methods(read(source))
            if not methods[value]:
                problems.append("server entry has no @GameTest method: %s" % value)
    for value, _ in client:
        source = find_class(root, value, test_roots)
        if source:
            text = read(source)
            if not client_test(text):
                problems.append("client entry does not implement FabricClientGameTest: %s" % value)
            elif not method_body(text, "runTest"):
                problems.append("client entry has empty runTest: %s" % value)
    return problems, server, client, methods


def gametest_methods(text):
    pattern = re.compile(
        r"@\s*GameTest\b(?:\s*\((?:[^()]|\([^()]*\))*\))?\s*"
        r"(?:@\w+(?:\s*\((?:[^()]|\([^()]*\))*\))?\s*)*"
        r"public\s+(?:final\s+)?void\s+(\w+)\s*\(", re.S)
    return [m.group(1) for m in pattern.finditer(text)]


def client_test(text):
    match = re.search(r"\bclass\s+\w+\b([^{]*)\{", text)
    return bool(match and re.search(r"\b(?:implements|extends)\b[^{]*\bFabricClientGameTest\b",
                                    match.group(1)))


def method_body(text, name):
    match = re.search(r"\bvoid\s+" + name + r"\s*\([^)]*\)\s*(?:throws[^{]+)?\{", text)
    if not match:
        return False
    depth, index = 1, match.end()
    while index < len(text) and depth:
        if text[index] == "{":
            depth += 1
        elif text[index] == "}":
            depth -= 1
        elif not text[index].isspace():
            return True
        index += 1
    return False


def scan_actual_tests(root, test_roots):
    server, client = {}, {}
    for base in test_roots:
        if not base.is_dir():
            continue
        for path in base.rglob("*.java"):
            name = fqcn(path, base)
            if not name:
                continue
            text = read(path)
            methods = gametest_methods(text)
            if methods and not re.search(r"\babstract\s+class\b", text):
                server[name] = methods
            if client_test(text) and not re.search(r"\babstract\s+class\b", text):
                client[name] = methods
    return server, client


def fqcn(path, base):
    try:
        rel = path.relative_to(base)
    except ValueError:
        return None
    return ".".join(rel.with_suffix("").parts) if rel.suffix == ".java" else None


def source_fqcns(base):
    return {fqcn(p, base) for p in Path(base).rglob("*.java")} if Path(base).is_dir() else set()


def find_class(root, name, roots):
    rel = name.replace(".", "/") + ".java"
    for base in roots:
        if (base / rel).is_file():
            return base / rel
    return None


def find_classes(root, name, roots):
    rel = name.replace(".", "/") + ".java"
    return [base / rel for base in roots if (base / rel).is_file()]


def is_below(path, base):
    try:
        Path(path).relative_to(base)
        return True
    except ValueError:
        return False


def code_text(text, keep_strings=False):
    """Mask comments/literals without changing offsets (Java and this Groovy DSL)."""
    def mask(match):
        value = match.group()
        if keep_strings and not value.startswith(("//", "/*")):
            return value
        return re.sub(r"[^\n]", " ", value)
    return JAVA_LEXEMES.sub(mask, text)


def closing_brace(masked, opening):
    depth = 0
    for index in range(opening, len(masked)):
        if masked[index] == "{":
            depth += 1
        elif masked[index] == "}":
            depth -= 1
            if depth == 0:
                return index
    return None


def groovy_blocks(text, pattern):
    """Read balanced DSL bodies; do not mistake braces in comments/strings for code."""
    masked = code_text(text)
    # The header pattern can contain literal run names, so search comment-free text.
    searchable = code_text(text, keep_strings=True)
    result = []
    for match in re.finditer(pattern, searchable, re.S):
        opening = match.end() - 1
        if masked[opening] != "{":
            continue
        end = closing_brace(masked, opening)
        if end is not None:
            result.append((opening, end, searchable[opening + 1:end]))
    return result


def groovy_source_roots(build, name):
    blocks = groovy_blocks(build, r"\bsourceSets\s*\{")
    bodies = [body for _, _, block in blocks
              for _, _, body in groovy_blocks(block, r"\b" + re.escape(name) + r"\s*\{")]
    clean = code_text(build, keep_strings=True)
    # Direct assignment is also used for the Fabric-created gametest source set.
    bodies.extend(match.group(1) for match in re.finditer(
        r"\bsourceSets\." + re.escape(name) + r"\.java\.srcDirs?\s*(?:\+?=|\()\s*"
        r"(\[[^\]]*\]|[^\n;]+)", clean, re.S))
    return set(re.findall(r"['\"](src/[\w/]+/java)['\"]", "\n".join(bodies)))


def test_layer_source_set_problems(build):
    problems = []
    roots = {
        "gametest": {"src/gametest/java", "src/gametestcommon/java"},
        "foundationtest": {"src/foundationtest/java", "src/gametestcommon/java"},
        "optionaltest": {"src/optionaltest/java", "src/gametestcommon/java"},
        "test": {"src/test/java", "src/testcommon/java"},
        "legacytest": {"src/legacytest/java", "src/testcommon/java"},
    }
    for name, wanted in roots.items():
        actual = groovy_source_roots(build, name)
        if actual != wanted:
            problems.append("%s Java roots %s != %s" % (name, sorted(actual), sorted(wanted)))
    clean = code_text(build, keep_strings=True)
    if re.search(r"rootProject\.file\s*\(\s*['\"]src/(?:" + "|".join(TEST_JAVA_ROOTS)
                 + r")/java['\"]", clean):
        problems.append("test Java roots bypass node-local Stonecutter generation via rootProject.file")
    configured = set(re.findall(r"stonecutter\.tasks\.configureSource\s*\(\s*sourceSets\.(\w+)\s*\)", clean))
    for match in re.finditer(r"\[([^\[\]]+)\]\.each\s*\{\s*(\w+)\s*->([^{}]*)\}", clean, re.S):
        if re.search(r"stonecutter\.tasks\.configureSource\s*\(\s*" + re.escape(match.group(2))
                     + r"\s*\)", match.group(3)):
            configured.update(re.findall(r"\bsourceSets\.(\w+)\b", match.group(1)))
    missing_generation = sorted(set(TEST_SOURCE_SETS) - configured)
    if missing_generation:
        problems.append("Stonecutter configureSource missing: %s" % missing_generation)
    if not re.search(r"tasks\.register\s*\(\s*['\"]legacyTest['\"]\s*,\s*Test\s*\)", clean):
        problems.append("build.gradle lacks legacyTest Test task")

    for name in ("foundationGameTest", "foundationClientGameTest"):
        blocks = groovy_blocks(build, r"(?:loom\.runs\.create\s*\(\s*['\"]" + name
                               + r"['\"]\s*\)|\b" + name + r")\s*\{")
        if not blocks or not all(set(re.findall(r"\bsource\s*(?:\(\s*)?sourceSets\.(\w+)\b", body))
                                 == {"foundationtest"} for _, _, body in blocks):
            problems.append("%s must use sourceSets.foundationtest" % name)
    optional = groovy_blocks(build, r"loom\.runs\.create\s*\(\s*runName\s*\)\s*\{")
    if optional:
        if not all(set(re.findall(r"\bsource\s*(?:\(\s*)?sourceSets\.(\w+)\b", body))
                   == {"optionaltest"} for _, _, body in optional):
            problems.append("optional runs must use sourceSets.optionaltest")
    else:
        for name in ("optionalGameTest", "optionalFoundationGameTest", "optionalClientGameTest",
                     "optionalFoundationClientGameTest"):
            blocks = groovy_blocks(build, r"loom\.runs\.create\s*\(\s*['\"]" + name
                                   + r"['\"]\s*\)\s*\{")
            if not blocks or not all(set(re.findall(r"\bsource\s*(?:\(\s*)?sourceSets\.(\w+)\b", body))
                                     == {"optionaltest"} for _, _, body in blocks):
                problems.append("%s must use sourceSets.optionaltest" % name)

    # Legacy runs may retain their own outputs. Order-only runGameTest references,
    # configuration inheritance (dependencies, not compiled classes), and removing
    # legacy resources from an optional classpath are not reverse dependencies.
    legacy_ranges = [(start, end) for start, end, _ in groovy_blocks(
        build, r"tasks\.named\s*\(\s*['\"](?:runGameTest|runClientGameTest|gametestClasses)['\"]\s*\)\s*\{")]
    for match in re.finditer(r"\bgametestClasses\b", clean):
        if not any(start <= match.start() <= end for start, end in legacy_ranges):
            problems.append("Foundation/optional configuration depends on gametestClasses")
    for match in re.finditer(
            r"\bsourceSets\s*\.\s*gametest\s*\.\s*"
            r"(?:output(?!\s*\.\s*resourcesDir\b)|compileClasspath\b|runtimeClasspath\b)", clean):
        if not any(start <= match.start() <= end for start, end in legacy_ranges):
            problems.append("Foundation/optional configuration uses legacy gametest class output/classpath")
    for match in re.finditer(r"classes/java/gametest(?:/|['\"])", clean):
        if not any(start <= match.start() <= end for start, end in legacy_ranges):
            problems.append("Foundation/optional configuration uses a legacy gametest class output path")
    return list(dict.fromkeys(problems))


def java_imports(text):
    return [re.sub(r"\s+", "", match.group(1)) for match in re.finditer(
        r"\bimport\s+(?:static\s+)?([\w$]+(?:\s*\.\s*(?:[\w$]+|\*))*)\s*;", code_text(text))]


def symbol_matches(target, name):
    return target == name or target.startswith(name + ".") or (
        target.endswith(".*") and name.startswith(target[:-1]))


def legacy_production_import(target):
    return (any(symbol_matches(target, name) for name in LEGACY_PRODUCTION_CLASSES)
            or any(target.startswith(prefix) for prefix in LEGACY_PRODUCTION_PREFIXES))


def test_class_owners(root):
    owners = defaultdict(set)
    for source_set in TEST_JAVA_ROOTS:
        base = root / "src" / source_set / "java"
        for path in base.rglob("*.java"):
            name = fqcn(path, base)
            if name:
                owners[name].add(source_set)
    return owners


def legacy_test_import(target, owners):
    return any(source_sets & {"gametest", "legacytest"} and symbol_matches(target, name)
               for name, source_sets in owners.items())


def referenced_classes(text, names):
    """Resolve imports, static imports, FQCNs, and same-package references."""
    imports = java_imports(text)
    masked = code_text(text)
    package = re.search(r"\bpackage\s+([\w.]+)\s*;", masked)
    package = package.group(1) if package else ""
    result = set()
    for name in names:
        qualified = r"\s*\.\s*".join(map(re.escape, name.split(".")))
        simple = name.rsplit(".", 1)[-1]
        if (any(symbol_matches(target, name) for target in imports)
                or re.search(r"(?<![\w$.])" + qualified + r"\b", masked)
                or (name.rpartition(".")[0] == package
                    and re.search(r"(?<![\w$.])" + re.escape(simple) + r"\b", masked))):
            result.add(name)
    return result


def legacy_production_names(root):
    names = set(LEGACY_PRODUCTION_CLASSES)
    for base in (root / "src/main/java", root / "shared/src/main/java"):
        names.update(fqcn(path, base) for path in base.rglob("*.java")
                     if legacy_production_import(fqcn(path, base)))
    return names


def legacy_reference_targets(text, owners=None, production_names=()):
    names = set(LEGACY_PRODUCTION_CLASSES) | set(production_names)
    names.update("net.syncmaterial.syncmaterial.server.legacy." + name
                 for name in ("LegacyServerContext", "LegacyServerRegistry"))
    if owners:
        names.update(name for name, sets in owners.items() if sets & {"gametest", "legacytest"})
    result = referenced_classes(text, names)
    for target in java_imports(text):
        if legacy_production_import(target) or (owners and legacy_test_import(target, owners)):
            # Preserve unknown/wildcard imports as forbidden symbols, rather than silently dropping them.
            if not any(symbol_matches(target, name) for name in result):
                result.add(target)
    for match in re.finditer(r"\bnet\s*\.\s*syncmaterial\s*\.\s*syncmaterial"
                            r"(?:\s*\.\s*[\w$]+)+", code_text(text)):
        target = re.sub(r"\s+", "", match.group())
        if legacy_production_import(target) and not any(symbol_matches(target, name) for name in result):
            result.add(target)
    for method in LEGACY_FACADE_METHODS:
        if re.search(r"\bSyncMaterial\s*(?:\.\s*|::\s*)" + method + r"\b", code_text(text)) \
                or any(target == LEGACY_FACADE_OWNER + "." + method
                       or target == LEGACY_FACADE_OWNER + ".*" for target in java_imports(text)):
            result.add(LEGACY_FACADE_OWNER + "." + method)
    return result


def method_span(text, name):
    masked = code_text(text)
    match = re.search(r"\b" + re.escape(name) + r"\s*\([^;{}]*\)\s*(?:throws[^;{}]+)?\{", masked)
    if not match:
        return None
    end = closing_brace(masked, match.end() - 1)
    return (match.start(), end + 1) if end is not None else None


def declaration_span(text, name):
    """Method span including its declaration line, so a probe return type is not "outside"."""
    span = method_span(text, name)
    if span is None:
        return None
    return (text.rfind("\n", 0, span[0]) + 1, span[1])


def test_import_boundary_findings(root):
    findings = Counter()
    owners = test_class_owners(root)
    production_names = legacy_production_names(root)
    # The shared platform test layer (`test`) must not reference legacy production or
    # legacy-only test helpers; `legacytest` is the only source set allowed to do so.
    # The optional test mod may only reach legacy through its approved negative probe.
    for source_set in ("foundationtest", "gametestcommon", "testcommon", "test", "optionaltest"):
        base = root / "src" / source_set / "java"
        for path in base.rglob("*.java"):
            text = read(path)
            relative = path.relative_to(root).as_posix()
            for target in legacy_reference_targets(text, owners, production_names):
                findings[(relative, target)] = 1
            probe = IMPORT_BOUNDARY_PROBES.get(relative)
            if probe is not None:
                primary_method, probe_methods, probe_symbols = probe
                if method_span(text, primary_method) is None:
                    findings[(relative, "missing " + primary_method)] = 1
                    continue
                spans = [span for span in (declaration_span(text, method) for method in probe_methods)
                         if span is not None]
                outside_parts, cursor = [], 0
                for start, end in sorted(spans):
                    outside_parts.append(text[cursor:start])
                    cursor = end
                outside_parts.append(text[cursor:])
                outside = code_text("".join(outside_parts))
                outside = re.sub(r"\bimport\s+(?:static\s+)?[^;]+;", "", outside)
                for target in probe_symbols:
                    if (target in referenced_classes(outside, probe_symbols)
                            or re.search(r"\b" + re.escape(target.rsplit(".", 1)[-1]) + r"\b", outside)):
                        findings[(relative, "outside " + primary_method + ": " + target)] = 1
                # An approved probe may only observe the registry from its allowed methods;
                # it must not install/open legacy state or expose these symbols elsewhere.
                body = code_text("".join(text[start:end] for start, end in sorted(spans)))
                for owner, allowed in (("LegacyServerRegistry", {"get", "onlyOpenContext"}),
                                       ("LegacyServerContext", set())):
                    for match in re.finditer(r"\b" + owner + r"\s*(?:\.|::)\s*(\w+)\b", body):
                        if match.group(1) not in allowed:
                            findings[(relative, "probe writes legacy state: " + match.group())] = 1
    return findings


def test_import_boundary_problems(root, allowlists=None):
    findings = test_import_boundary_findings(root)
    accepted, _ = configured_allowlist(allowlists or {}, "import_boundary")
    return ["%s imports/references legacy test/production: %s" % (source, target)
            for source, target in sorted(findings - accepted)]


def foundation_production_sources(root):
    result = []
    shared = root / "shared/src/main/java"
    result.extend((path, shared) for path in shared.rglob("*.java"))
    main = root / "src/main/java"
    for path in main.rglob("*.java"):
        if legacy_production_import(fqcn(path, main)):
            continue
        relative = path.relative_to(main).as_posix()
        if ("foundation" in path.name.lower() or "/foundation/" in relative.lower()
                or any(part in relative for part in ("/server/runtime/", "/server/area/",
                                                    "/server/ingest/", "/adapter/"))):
            result.append((path, main))
    return result


def foundation_legacy_dependencies(root):
    names = legacy_production_names(root)
    return Counter({(path.relative_to(root).as_posix(), target): 1
                    for path, _ in foundation_production_sources(root)
                    for target in legacy_reference_targets(read(path), production_names=names)})


def all_java_sources(root):
    roots = [root / "src/main/java", root / "shared/src/main/java",
             *(root / "src" / name / "java" for name in TEST_JAVA_ROOTS),
             root / "shared/src/test/java"]
    return [(path, base) for base in roots for path in sorted(base.rglob("*.java"))]


def static_facade_findings(root):
    findings = Counter()
    legacy_types = {name.rsplit(".", 1)[-1] for name in LEGACY_PRODUCTION_CLASSES}
    legacy_types.update({"LegacyServerContext", "LegacyServerRegistry"})
    for path, base in all_java_sources(root):
        text = read(path)
        masked = code_text(text)
        relative = path.relative_to(root).as_posix()
        # Freeze public/hidden production static service accessors, including new names.
        if base in (root / "src/main/java", root / "shared/src/main/java"):
            for match in re.finditer(r"\bstatic\s+(?:<[^{};]+>\s*)?([\w.$<>\[\], ?]+?)\s+"
                                     r"(\w+)\s*\([^{};]*\)\s*(?:throws[^{};]+)?\{", masked):
                end = closing_brace(masked, match.end() - 1)
                if end is None:
                    continue
                body = masked[match.end():end]
                returned = set(re.findall(r"\b[\w$]+\b", match.group(1)))
                if returned & legacy_types or re.search(r"\bLegacyServerRegistry\s*\.\s*onlyOpenContext\b", body):
                    findings[(relative, "define:" + fqcn(path, base) + "." + match.group(2))] += 1
        for method in LEGACY_FACADE_METHODS:
            pattern = r"\bSyncMaterial\s*(?:\.\s*|::\s*)" + method + r"\b"
            count = len(re.findall(pattern, masked))
            static_import = LEGACY_FACADE_OWNER + "." + method in java_imports(text)
            if static_import or LEGACY_FACADE_OWNER + ".*" in java_imports(text):
                count += len(re.findall(r"(?<![\w$.])" + method + r"\s*\(", masked))
            if count:
                findings[(relative, "call:" + LEGACY_FACADE_OWNER + "." + method)] += count
    return findings


def old_database_findings(root):
    findings = Counter()
    for path, base in all_java_sources(root):
        text = read(path)
        masked = code_text(text)
        relative = path.relative_to(root).as_posix()
        backup = "shared/src/main/java/net/syncmaterial/syncmaterial/server/runtime/LegacyDatabaseBackup.java"
        if relative == backup and re.search(r"\bgetConnection\s*(?:\(|::)", masked):
            findings[(relative, "backup must only copy files, not open JDBC")] += 1
        if base in (root / "src/main/java", root / "shared/src/main/java") and relative != backup:
            filenames = re.findall(r"['\"][^'\"\n]*syncmaterial\.db(?:-wal|-shm)?[^'\"\n]*['\"]",
                                   code_text(text, keep_strings=True))
            if filenames:
                findings[(relative, "legacy-file:syncmaterial.db")] += len(filenames)
        for symbol, pattern in (
                ("open:java.sql.DriverManager.getConnection", r"\bDriverManager\s*(?:\.\s*|::\s*)getConnection\b"),
                ("new:net.syncmaterial.syncmaterial.server.SchematicDatabase", r"\bnew\s+(?:net\.syncmaterial\.syncmaterial\.server\.)?SchematicDatabase\s*\(")):
            count = len(re.findall(pattern, masked))
            if count:
                findings[(relative, symbol)] += count
        imports = java_imports(read(path))
        if "java.sql.DriverManager.getConnection" in imports or "java.sql.DriverManager.*" in imports:
            findings[(relative, "open:java.sql.DriverManager.getConnection")] += len(
                re.findall(r"(?<![\w$.])getConnection\s*\(", masked))
    return findings


def configured_allowlist(allowlists, name):
    """Exact path/symbol/count exceptions only; malformed or duplicate entries fail closed."""
    result, problems = Counter(), []
    values = allowlists.get(name, []) if isinstance(allowlists, dict) else None
    if not isinstance(values, list):
        return result, ["%s allowlist must be a list" % name]
    if name == "foundation_production" and values:
        return result, ["Foundation production reverse dependencies cannot be allowlisted"]
    for value in values:
        if not isinstance(value, dict):
            problems.append("%s invalid allowlist entry" % name)
            continue
        source, target, count = value.get("source"), value.get("target"), value.get("count", 1)
        if (not isinstance(source, str) or not source or not isinstance(target, str) or not target
                or not isinstance(count, int) or isinstance(count, bool) or count < 1
                or any(token in source + target for token in ("*", "?"))
                or Path(source).is_absolute() or ".." in Path(source).parts):
            problems.append("%s invalid exact source/symbol/count: %r" % (name, value))
            continue
        key = (source, target)
        if key in result:
            problems.append("%s duplicate allowlist entry: %s -> %s" % (name, source, target))
        if name == "import_boundary":
            approved = IMPORT_BOUNDARY_PROBES.get(source)
            if approved is None or target not in approved[2] or value.get("method") not in approved[1]:
                problems.append("import_boundary exception is not an approved negative probe: %r" % value)
                continue
        result[key] = count
    return result, problems


def merge_platform_junit(primary, legacy):
    summary = {key: primary[key] + legacy[key]
               for key in ("tests", "skipped", "failures", "errors")}
    summary["classes"] = primary["classes"] | legacy["classes"]
    summary["class_tests"] = Counter(primary["class_tests"]) + Counter(legacy["class_tests"])
    issues = ["%s: %s" % (label, problem) for label, suite in (("test", primary), ("legacyTest", legacy))
              for problem in suite.get("problems", [])]
    for label, suite in (("test", primary), ("legacyTest", legacy)):
        if suite["tests"] <= 0:
            issues.append("%s selected zero tests" % label)
    overlap = primary["classes"] & legacy["classes"]
    if overlap:
        issues.append("classes duplicated across test/legacyTest: %s" % sorted(overlap)[:8])
    return summary, issues


def test_mod_class_outputs(root, node, catalog, test_roots):
    expected = set()
    for mod_id, source_set in TEST_MOD_SOURCE_SETS.items():
        if source_set not in ("foundationtest", "optionaltest"):
            continue
        info = catalog.get(mod_id)
        if info is None:
            continue
        names = [value for value, _ in info["server"] + info["client"]]
        names.extend(info["data"].get("languageAdapters", {}).values())
        for name in names:
            if isinstance(name, str) and name:
                # Common Java roots are compiled INTO each test mod's source set.
                # An entry found only in gametest/gametestcommon output is not evidence.
                path = (root / "versions" / node / "build/classes/java" / source_set
                        / (name.replace(".", "/") + ".class"))
                expected.add(("%s:%s" % (source_set, name), path))
    return sorted(expected)


def foundation_run_database_problems(root, node, labels):
    problems = []
    forbidden = {"syncmaterial.db", "syncmaterial.db-wal", "syncmaterial.db-shm"}
    for label in labels:
        run_dir = root / ".runs" / node / label
        for path in sorted(run_dir.rglob("*")):
            if path.name in forbidden:
                problems.append("legacy database artifact: %s" % path.relative_to(root))
        log = run_dir / "logs/latest.log"
        if not log.is_file():
            continue
        try:
            text = run_log_text(log)
        except (OSError, EOFError) as error:
            problems.append("cannot read Foundation database isolation log: %s" % error)
            continue
        if re.search(r"(?:数据库初始化完成:|jdbc:sqlite:)[^\n]*syncmaterial\.db(?:-wal|-shm)?", text):
            problems.append("legacy database opened in Foundation run log: %s" % log.relative_to(root))
    return problems


def gametest_id(mod_id, fqcn_name, method):
    simple = fqcn_name.rsplit(".", 1)[-1]
    return "%s:%s" % (mod_id, re.sub(r"([a-z])([A-Z])", r"\1_\2",
                                     simple + "_" + method).lower())


def server_source_count_problems(baseline, catalog):
    problems = []
    sources = baseline.get("server_run_count_sources", {})
    legacy = sources.get("legacy")
    if not isinstance(legacy, dict):
        return ["legacy runtime count lacks the registered-method / vanilla-instance source contract"]
    info = catalog.get(legacy.get("mod_id"))
    if info is None:
        return ["legacy server metadata is unavailable for the 40+1 runtime count contract"]
    methods = sum(map(len, info["methods"].values()))
    registered = legacy.get("registered_methods")
    extra = legacy.get("additional_test_ids")
    if extra != ["minecraft:always_pass"] or not legacy.get("source"):
        problems.append("legacy count must document the single vanilla minecraft:always_pass instance")
        extra = []
    if methods != registered:
        problems.append("legacy registered methods=%d != source contract %s" % (methods, registered))
    runtime = baseline.get("server_run_test_counts", {}).get("legacy")
    if methods + len(extra) != runtime:
        problems.append("legacy registered=%d + vanilla=%d != runtime baseline %s"
                        % (methods, len(extra), runtime))
    return problems


def count_filter_matches(info, mod_id, pattern):
    return sum(1 for fqcn_name, methods in info["methods"].items()
               for method in methods
               if fnmatch.fnmatchcase(gametest_id(mod_id, fqcn_name, method), pattern))


def client_tags(text):
    pattern = re.compile(r"SYNCMATERIAL_CLIENT_TEST_(START|PASS|FAIL)\s+(\S+)\s+(\S+)")
    return [(m.group(1), m.group(2), m.group(3))
            for line in text.splitlines() for m in pattern.finditer(line)]


def validate_tags(problems, mod_id, expected, tags):
    for cls in expected:
        starts = [t for t in tags if t[1] == mod_id and t[2] == cls and t[0] == "START"]
        passes = [t for t in tags if t[1] == mod_id and t[2] == cls and t[0] == "PASS"]
        if len(starts) != 1:
            problems.append("%s START=%d" % (cls, len(starts)))
        if len(passes) != 1:
            problems.append("%s PASS=%d" % (cls, len(passes)))


def junit_summary(directory):
    files = sorted(Path(directory).glob("TEST-*.xml")) if Path(directory).is_dir() else []
    if not files:
        return None
    summary = {"tests": 0, "skipped": 0, "failures": 0, "errors": 0,
               "classes": set(), "class_tests": Counter(), "problems": []}
    for path in files:
        try:
            document = ET.parse(str(path)).getroot()
            suites = [suite for suite in document.iter("testsuite") if not suite.findall("testsuite")]
            if not suites:
                raise ValueError("no testsuite elements")
            cases = list(document.iter("testcase"))
            declared = sum(int(suite.get("tests", len(suite.findall("testcase")))) for suite in suites)
            if declared != len(cases):
                summary["problems"].append("%s declares %d tests but contains %d testcases"
                                           % (path.name, declared, len(cases)))
            summary["tests"] += len(cases)
            for key, tag in (("skipped", "skipped"), ("failures", "failure"), ("errors", "error")):
                reported = sum(int(suite.get(key, 0) or 0) for suite in suites)
                actual = sum(case.find(tag) is not None for case in cases)
                if reported < 0:
                    raise ValueError("negative %s" % key)
                summary[key] += max(reported, actual)
            for case in cases:
                name = case.get("classname", "")
                if not name:
                    summary["problems"].append("%s contains a testcase without classname" % path.name)
                    continue
                summary["classes"].add(name)
                summary["class_tests"][name] += 1
        except (ET.ParseError, OSError, ValueError, TypeError) as error:
            summary["problems"].append("cannot parse JUnit XML %s: %s" % (path.name, error))
    return summary


def junit_issues(summary, baseline, key):
    issues = list(summary.get("problems", []))
    if summary["tests"] < int(baseline.get("junit", {}).get(key, 1)):
        issues.append("tests=%d below baseline minimum" % summary["tests"])
    if summary["skipped"] or summary["failures"] or summary["errors"]:
        issues.append("skipped=%d failures=%d errors=%d"
                      % (summary["skipped"], summary["failures"], summary["errors"]))
    if summary["tests"] <= 0:
        issues.append("zero tests")
    suite = "shared" if key == "shared_min_tests" else "platform"
    required = set(baseline.get("junit", {}).get("required_classes", {}).get(suite, []))
    missing = required - summary["classes"]
    if missing:
        issues.append("required regression classes missing: %s" % sorted(missing))
    expected_counts = baseline.get("junit", {}).get("required_class_min_tests", {}).get(suite, {})
    incomplete = {name: summary.get("class_tests", {}).get(name, 0)
                  for name, count in expected_counts.items()
                  if summary.get("class_tests", {}).get(name, 0) < count}
    if incomplete:
        issues.append("required regression test counts below minimum: %s" % incomplete)
    return issues


def spotbugs_instances(path):
    try:
        root = ET.parse(str(path)).getroot()
        if root.tag != "BugCollection":
            return None
        return Counter((bug.get("type"), bug.find("Class").get("classname"))
                       for bug in root.findall("BugInstance"))
    except Exception:
        return None


def new_spotbugs_findings(rows, baseline, scope):
    expected = baseline.get("spotbugs", {}).get("accepted_findings", {}).get(scope)
    if rows is None or expected is None:
        return []
    accepted = Counter({(item["type"], item["class"]): int(item["count"]) for item in expected})
    return [{"type": kind, "class": name, "count": count}
            for (kind, name), count in sorted((rows - accepted).items())]


def spotbugs_count(path):
    try:
        root = ET.parse(str(path)).getroot()
        return len(root.findall("BugInstance")) if root.tag == "BugCollection" else None
    except Exception:
        return None


def class_major(data):
    return int.from_bytes(data[6:8], "big") if data[:4] == b"\xca\xfe\xba\xbe" else None


def walk_jars(outer, label, depth=0):
    result = [(label, outer.namelist(), outer)]
    if depth >= 5:
        return result
    for name in outer.namelist():
        if name.startswith("META-INF/jars/") and name.endswith(".jar"):
            try:
                nested = zipfile.ZipFile(io.BytesIO(outer.read(name)))
            except Exception:
                continue
            result.extend(walk_jars(nested, label + "!" + name, depth + 1))
    return result


def logical_class(name):
    if not name.endswith(".class") or not name.startswith("META-INF/versions/"):
        return name if name.endswith(".class") else None
    parts = name.split("/", 3)
    return parts[3] if len(parts) == 4 else None


def expected_class_paths(root, shared_only=False):
    roots = [root / "shared/src/test/java"] if shared_only else [
        *(root / "src" / name / "java" for name in TEST_JAVA_ROOTS),
        root / "shared/src/test/java"]
    paths = set()
    for base in roots:
        if base.is_dir():
            for path in base.rglob("*.java"):
                name = fqcn(path, base)
                if name:
                    paths.add(name.replace(".", "/") + ".class")
    return paths


def is_test_class(name):
    if not name.startswith("net/syncmaterial/"):
        return False
    parts = name.split("/")
    return ("gametest" in parts[:-1] or "test" in parts[:-1]
            or re.search(r"(?:Test|MockBot|TestSupport|ClientTestReportingAdapter)(?:\$.*)?\.class$",
                         parts[-1]) is not None)


def binary_entry_problems(outer, meta, top):
    problems = []
    for key in ("main", "client"):
        values, err = entrypoints(meta, key)
        if err:
            problems.append(err)
        for value, _ in values:
            if value.replace(".", "/") + ".class" not in top:
                problems.append("entrypoint missing from jar: %s" % value)
    configs = meta.get("mixins", [])
    if isinstance(configs, str):
        configs = [configs]
    for config_name in configs:
        try:
            config = json.loads(outer.read(config_name).decode("utf-8"))
        except Exception:
            problems.append("mixin config missing from jar: %s" % config_name)
            continue
        package = config.get("package", "")
        for key in ("mixins", "client", "server"):
            values, _ = string_list(config.get(key, []))
            for value in values:
                if (package.replace(".", "/") + "/" + value.replace(".", "/") + ".class") not in top:
                    problems.append("mixin missing from jar: %s" % value)
    return problems


def version_values(value):
    if isinstance(value, str):
        return [value]
    if isinstance(value, list) and all(isinstance(v, str) for v in value):
        return list(value)
    return []


def collect_scopes(values):
    result = []
    for value in values:
        for part in value.split(","):
            part = part.strip()
            if part and part not in SCOPES and part != "all":
                raise ValueError("unknown scope %r (use %s or all)" % (part, ", ".join(SCOPES)))
            if part:
                result.append(part)
    if not result or "all" in result:
        return list(SCOPES)
    return list(dict.fromkeys(result))


def main(argv):
    global ARGS
    parser = argparse.ArgumentParser(description="Multi-version architecture/package/test guard")
    parser.add_argument("--root", default=os.getcwd())
    parser.add_argument("--node", action="append", default=[])
    parser.add_argument("--scope", action="append", default=[])
    parser.add_argument("--baseline", default=None)
    parser.add_argument("--json", action="store_true")
    parser.add_argument("--list-scopes", action="store_true")
    group = parser.add_mutually_exclusive_group()
    group.add_argument("--strict", action="store_true",
                       help="treat UNAVAILABLE as failure")
    group.add_argument("--allow-missing", action="store_true",
                       help="treat UNAVAILABLE as success (still reported)")
    args = parser.parse_args(argv)
    if args.list_scopes:
        print("Scopes: %s, all" % ", ".join(SCOPES))
        return 0
    ARGS = args
    try:
        args.scopes = collect_scopes(args.scope)
    except ValueError as exc:
        sys.stderr.write("error: %s\n" % exc)
        return 2
    root = Path(args.root).resolve()
    if not (root / "settings.gradle").is_file() or not (root / "versions/versions.json").is_file():
        sys.stderr.write("error: not a multi-version repository root: %s\n" % root)
        return 2
    baseline_path = Path(args.baseline) if args.baseline else Path(__file__).with_name("multiversion_baseline.json")
    try:
        baseline = json.loads(baseline_path.resolve().read_text(encoding="utf-8"))
    except Exception as exc:
        sys.stderr.write("error: cannot read baseline %s: %s\n" % (baseline_path, exc))
        return 2
    guard = Guard(root, baseline)
    nodes = guard.versions
    if args.node:
        unknown = [n for n in args.node if n not in nodes]
        if unknown:
            sys.stderr.write("error: node(s) not in versions.json: %s\n" % unknown)
            return 2
        nodes = list(dict.fromkeys(args.node))
    guard.nodes = nodes
    if "static" in args.scopes:
        guard.check_static()
    if "shared" in args.scopes:
        guard.check_shared()
    for node in nodes:
        if "unit" in args.scopes:
            guard.check_unit(node)
        if "spotbugs" in args.scopes:
            guard.check_spotbugs(node)
        if "package" in args.scopes:
            guard.check_package(node)
        if "server" in args.scopes:
            guard.check_server(node)
        if "client" in args.scopes:
            guard.check_client(node)
        if "optional" in args.scopes:
            guard.check_optional(node, "all")
        if "optional-server" in args.scopes:
            guard.check_optional(node, "server")
        if "optional-client" in args.scopes:
            guard.check_optional(node, "client")
    return guard.finish()


if __name__ == "__main__":
    try:
        sys.exit(main(sys.argv[1:]))
    except KeyboardInterrupt:
        sys.exit(130)
    except Exception as exc:
        sys.stderr.write("error: guard crashed: %s\n" % exc)
        sys.exit(2)
