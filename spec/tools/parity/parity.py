#!/usr/bin/env python3
"""Cross-language parity for egypay: every conformance id is passed or explicitly exempted.

The universe of ids is every vector case under `spec/vectors/**` (plus the derived
`<id>#<mutation>` cases a webhook vector asks for) and every scenario under `spec/scenarios/**`.
Each implementation proves what it passed with a conformance report (a JSON file, or a directory
of JSON fragments that are merged), and lists what it has not done yet in
`spec/parity/<implementation>.yaml`.

Each language's CI builds only its own report, so the last report of every implementation is
committed as a snapshot, `spec/parity/reports/<implementation>.json` (`freeze` writes it). An
implementation not named with `--report` is checked against its snapshot (or an empty report when
it has none yet), and a fresh report must match the committed snapshot, so a snapshot can't claim
more, or less, than the code passes.

    parity.py check  --report rust=rust/target/conformance [--report php=php/build/conformance]
    parity.py render --report rust=... [--check]     # writes spec/parity/PARITY.md
    parity.py freeze php --report php=...            # writes spec/parity/reports/php.json
    parity.py suggest php --report php=...           # prints exemptions for every unpassed id
    parity.py validate                               # spec files only (ids, schemas, links)

`check` fails when:
  1. an id is neither passed nor exempted by an implementation;
  2. an exempted id passes (the exemption is stale and must be removed);
  3. an exemption has no reason, an unknown status, matches nothing, marks a `core` id `n/a`
     (`n/a` is only for `extended` and `platform` ids), or names an `until_spec` that the spec has
     reached;
  4. a requirement in `spec/requirements.yaml` has no vector and no scenario (unless its profile is
     `platform`), or links to a suite or scenario that doesn't exist;
  5. a report lists the operations its dispatcher registers and a vector uses one it lacks (or it
     registers one no vector uses);
  6. a report failed an id (failures are never silently dropped);
  7. a fresh report passes a different set of ids than the implementation's committed snapshot.
Implementations without a report or a snapshot yet are checked against an empty one.

Requires PyYAML (`pip install pyyaml`); `validate` also uses `jsonschema` when it is installed.
"""

import argparse
import fnmatch
import glob
import json
import os
import sys

try:
    import yaml
except ImportError:  # pragma: no cover
    sys.exit("parity.py needs PyYAML: pip install pyyaml")

SPEC = os.path.abspath(os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", ".."))
REPO = os.path.dirname(SPEC)
PROFILES = ("core", "extended", "platform")
STATUSES = ("todo", "n/a")


def rel(path):
    return os.path.relpath(path, REPO).replace(os.sep, "/")


def version_tuple(text):
    return tuple(int(part) for part in str(text).strip().lstrip("v").split("."))


# ---------------------------------------------------------------------------------------------
# The spec


class Spec:
    def __init__(self):
        self.version = open(os.path.join(SPEC, "SPEC_VERSION")).read().strip()
        self.ids = {}  # id -> {"profile", "suite", "kind", "operation", "file"}
        self.suites = {}  # suite -> [ids]
        self.operations = set()
        self.problems = []
        self._load_vectors()
        self._load_scenarios()
        self.requirements = self._load_requirements()

    def _add(self, ident, info):
        if ident in self.ids:
            self.problems.append(f"duplicate id {ident} ({info['file']} and {self.ids[ident]['file']})")
            return
        self.ids[ident] = info
        self.suites.setdefault(info["suite"], []).append(ident)

    def _load_vectors(self):
        for path in sorted(glob.glob(os.path.join(SPEC, "vectors", "**", "*.json"), recursive=True)):
            try:
                suite = json.load(open(path, encoding="utf-8"))
            except ValueError as error:
                self.problems.append(f"{rel(path)}: not JSON ({error})")
                continue
            name = suite.get("suite")
            operation = suite.get("operation")
            if not name or not isinstance(suite.get("cases"), list):
                self.problems.append(f"{rel(path)}: needs `suite` and `cases`")
                continue
            if not operation and not all(case.get("operation") for case in suite["cases"]):
                self.problems.append(f"{rel(path)}: needs an `operation` for the suite or for every case")
                continue
            if name in self.suites:
                self.problems.append(f"{rel(path)}: suite {name} is defined twice")
            if operation:
                self.operations.add(operation)
            profile = suite.get("profile", "core")
            for case in suite["cases"]:
                ident = case.get("id")
                if not ident or not ident.startswith(name + "."):
                    self.problems.append(f"{rel(path)}: case id {ident!r} must start with `{name}.`")
                    continue
                case_profile = case.get("profile", profile)
                if case_profile not in PROFILES:
                    self.problems.append(f"{ident}: unknown profile {case_profile!r}")
                info = {"profile": case_profile, "suite": name, "kind": "vector",
                        "operation": case.get("operation", operation), "file": rel(path)}
                self.operations.add(info["operation"])
                self._add(ident, info)
                for mutation in case.get("mutations", []):
                    self._add(f"{ident}#{mutation}", dict(info))

    def _load_scenarios(self):
        for path in sorted(glob.glob(os.path.join(SPEC, "scenarios", "*.yaml"))):
            document = yaml.safe_load(open(path, encoding="utf-8")) or {}
            area = document.get("area") or os.path.splitext(os.path.basename(path))[0]
            for scenario in document.get("scenarios", []):
                ident = scenario.get("id", "")
                if not ident.startswith("S-"):
                    self.problems.append(f"{rel(path)}: scenario id {ident!r} must start with `S-`")
                    continue
                for key in ("title", "requirements", "profile"):
                    if not scenario.get(key):
                        self.problems.append(f"{ident}: needs `{key}`")
                if scenario.get("profile") not in PROFILES:
                    self.problems.append(f"{ident}: unknown profile {scenario.get('profile')!r}")
                self._add(ident, {"profile": scenario.get("profile", "core"),
                                  "suite": f"scenarios.{area}", "kind": "scenario",
                                  "operation": None, "file": rel(path),
                                  "requirements": scenario.get("requirements", [])})

    def _load_requirements(self):
        path = os.path.join(SPEC, "requirements.yaml")
        document = yaml.safe_load(open(path, encoding="utf-8")) or {}
        requirements = document.get("requirements", [])
        seen = set()
        for requirement in requirements:
            rid = requirement.get("id")
            if rid in seen:
                self.problems.append(f"requirements.yaml: {rid} is listed twice")
            seen.add(rid)
            if requirement.get("profile") not in PROFILES:
                self.problems.append(f"{rid}: unknown profile {requirement.get('profile')!r}")
            requirement["_ids"] = self.linked_ids(requirement)
            if not requirement["_ids"] and requirement.get("profile") != "platform":
                self.problems.append(f"{rid}: no vector and no scenario verifies it")
        # Every scenario names requirements that exist.
        for ident, info in self.ids.items():
            for rid in info.get("requirements", []) or []:
                if rid not in seen:
                    self.problems.append(f"{ident}: names unknown requirement {rid}")
        return requirements

    def linked_ids(self, requirement):
        out = []
        rid = requirement.get("id")
        for pattern in requirement.get("vectors", []) or []:
            matched = [i for i in self.ids if self.ids[i]["kind"] == "vector"
                       and (fnmatch.fnmatchcase(i, pattern) or fnmatch.fnmatchcase(self.ids[i]["suite"], pattern))]
            if not matched:
                self.problems.append(f"{rid}: vector pattern {pattern!r} matches nothing")
            out.extend(matched)
        for ident in requirement.get("scenarios", []) or []:
            if ident not in self.ids:
                self.problems.append(f"{rid}: unknown scenario {ident}")
            else:
                out.append(ident)
        # Scenarios that name this requirement count too.
        out.extend(i for i, info in self.ids.items() if rid in (info.get("requirements") or []))
        return sorted(set(out))


# ---------------------------------------------------------------------------------------------
# Reports and exemptions


def load_report(path):
    report = {"passed": set(), "failed": [], "operations": None, "impl_version": None, "spec": None}
    if not path or not os.path.exists(path):
        return report, False
    paths = sorted(glob.glob(os.path.join(path, "**", "*.json"), recursive=True)) if os.path.isdir(path) else [path]
    for fragment_path in paths:
        if os.path.basename(fragment_path).startswith("._"):
            continue
        fragment = json.load(open(fragment_path, encoding="utf-8"))
        report["passed"].update(fragment.get("passed", []))
        report["passed"].update(fragment.get("scenarios_passed", []))
        report["failed"].extend(fragment.get("failed", []))
        if fragment.get("operations") is not None:
            report["operations"] = set(report["operations"] or set()) | set(fragment["operations"])
        for key in ("impl_version", "spec"):
            if fragment.get(key):
                report[key] = fragment[key]
    return report, True


def snapshot_path(name):
    return os.path.join(SPEC, "parity", "reports", f"{name}.json")


def snapshot(report):
    """The committed form of a report: what passed, sorted, and the operations it dispatches."""
    out = {"impl_version": report["impl_version"], "spec": report["spec"]}
    if report["operations"] is not None:
        out["operations"] = sorted(report["operations"])
    out["passed"] = sorted(report["passed"])
    return out


def load_exemptions(name):
    path = os.path.join(SPEC, "parity", f"{name}.yaml")
    if not os.path.exists(path):
        return None
    return yaml.safe_load(open(path, encoding="utf-8")) or {}


def implementations():
    return sorted(os.path.splitext(os.path.basename(p))[0]
                  for p in glob.glob(os.path.join(SPEC, "parity", "*.yaml")))


class Result:
    def __init__(self, spec, name, report, has_report):
        self.name = name
        self.report = report
        self.has_report = has_report
        self.document = load_exemptions(name) or {}
        self.problems = []
        self.exempt = {}  # id -> exemption
        self._apply(spec)

    def _apply(self, spec):
        passed = self.report["passed"]
        for ident in sorted(passed):
            if ident not in spec.ids:
                self.problems.append(f"{self.name}: reports unknown id {ident} (stale runner or retired id)")
        for failure in self.report["failed"]:
            self.problems.append(f"{self.name}: failed {failure.get('id')}: {failure.get('message', '')}")
        for entry in self.document.get("exemptions", []) or []:
            pattern = entry.get("ids")
            patterns = pattern if isinstance(pattern, list) else [pattern]
            label = f"{self.name}: exemption {pattern!r}"
            if not entry.get("reason"):
                self.problems.append(f"{label} has no reason")
            status = entry.get("status")
            if status not in STATUSES:
                self.problems.append(f"{label}: status must be one of {STATUSES}")
            until = entry.get("until_spec")
            if until and version_tuple(spec.version) >= version_tuple(until):
                self.problems.append(f"{label}: until_spec {until} has been reached (spec {spec.version})")
            matched = [i for i in spec.ids if any(fnmatch.fnmatchcase(i, p) for p in patterns)]
            if not matched:
                self.problems.append(f"{label} matches no id")
            for ident in matched:
                if ident in passed:
                    self.problems.append(f"{label} covers {ident}, which passes: narrow or remove it")
                    continue
                if status == "n/a" and spec.ids[ident]["profile"] == "core":
                    self.problems.append(f"{label}: {ident} is core and can't be n/a (use todo)")
                self.exempt.setdefault(ident, entry)
        missing = [i for i in spec.ids if i not in passed and i not in self.exempt]
        for ident in missing:
            self.problems.append(f"{self.name}: {ident} neither passes nor is exempted")
        if self.report["operations"] is not None:
            for operation in sorted(spec.operations - self.report["operations"]):
                self.problems.append(f"{self.name}: dispatcher has no operation {operation}")
            for operation in sorted(self.report["operations"] - spec.operations):
                self.problems.append(f"{self.name}: dispatcher registers {operation}, which no vector uses")
        declared = self.document.get("implements")
        if declared and version_tuple(declared) < version_tuple(spec.version):
            print(f"warning: {self.name} implements spec {declared}, the spec is {spec.version}", file=sys.stderr)

    def state(self, ident):
        if ident in self.report["passed"]:
            return "pass"
        entry = self.exempt.get(ident)
        if entry is None:
            return "missing"
        return entry.get("status")


# ---------------------------------------------------------------------------------------------
# Output


def area_of(spec, ident):
    info = spec.ids[ident]
    if info["kind"] == "scenario":
        return info["suite"]
    return ".".join(info["suite"].split(".")[:2])


def summary(spec, results):
    lines = []
    areas = {}
    for ident in spec.ids:
        areas.setdefault(area_of(spec, ident), []).append(ident)
    header = f"{'area':38} {'ids':>5} " + " ".join(f"{r.name:>10}" for r in results)
    lines.append(header)
    for area in sorted(areas):
        ids = areas[area]
        cells = " ".join(f"{sum(1 for i in ids if r.state(i) == 'pass'):>10}" for r in results)
        lines.append(f"{area:38} {len(ids):>5} {cells}")
    total = " ".join(f"{sum(1 for i in spec.ids if r.state(i) == 'pass'):>10}" for r in results)
    lines.append(f"{'total':38} {len(spec.ids):>5} {total}")
    for result in results:
        core = [i for i in spec.ids if spec.ids[i]["profile"] == "core"]
        extended = [i for i in spec.ids if spec.ids[i]["profile"] != "core"]
        passed_core = sum(1 for i in core if result.state(i) == "pass")
        passed_ext = sum(1 for i in extended if result.state(i) == "pass")
        na = sum(1 for i in extended if result.state(i) == "n/a")
        pct = 100.0 * (passed_core + passed_ext) / max(1, len(spec.ids))
        lines.append(f"{result.name}: {passed_core}/{len(core)} core, {passed_ext}/{len(extended)} "
                     f"extended ({na} n/a) - {pct:.1f}% of {len(spec.ids)} ids")
    return "\n".join(lines)


def cell(spec, result, ids):
    if not ids:
        return "-"
    states = [result.state(i) for i in ids]
    passed = states.count("pass")
    if passed == len(ids):
        return "✓"
    if all(s == "n/a" for s in states if s != "pass") and passed == 0:
        return "N/A"
    if passed == 0:
        return "✗"
    return f"◐ {passed}/{len(ids)}"


def render(spec, results):
    out = ["# Parity", "",
           "Generated by `spec/tools/parity/parity.py render` from the conformance reports and",
           "`spec/parity/*.yaml`. Do not edit by hand.", "",
           f"Spec version: **{spec.version}**.", "",
           "Legend: ✓ every linked vector and scenario passes; ◐ some pass; ✗ none pass yet (exempted",
           "as `todo`); N/A not applicable to that implementation (`extended` or `platform` only).", "",
           "## Implementations", "",
           "| Implementation | Version | Implements spec | Core | Extended | Total |",
           "|---|---|---|---|---|---|"]
    for result in results:
        core = [i for i in spec.ids if spec.ids[i]["profile"] == "core"]
        extended = [i for i in spec.ids if spec.ids[i]["profile"] != "core"]
        pc = sum(1 for i in core if result.state(i) == "pass")
        pe = sum(1 for i in extended if result.state(i) == "pass")
        na = sum(1 for i in extended if result.state(i) == "n/a")
        version = result.document.get("version") or "-"
        implements = result.document.get("implements") or "-"
        out.append(f"| {result.name} | {version} | {implements} | {pc}/{len(core)} | "
                   f"{pe}/{len(extended)}{f' ({na} N/A)' if na else ''} | "
                   f"{100.0 * (pc + pe) / max(1, len(spec.ids)):.1f}% |")
    out += ["", "## Requirements", ""]
    by_area = {}
    for requirement in spec.requirements:
        by_area.setdefault(requirement.get("area", "other"), []).append(requirement)
    for area in sorted(by_area):
        out += [f"### {area}", "",
                "| Requirement | Profile | Ids | " + " | ".join(r.name for r in results) + " |",
                "|---|---|---|" + "---|" * len(results)]
        for requirement in by_area[area]:
            ids = requirement["_ids"]
            title = requirement.get("title", "").replace("|", "\\|")
            out.append(f"| **{requirement['id']}** {title} | {requirement.get('profile')} | {len(ids)} | "
                       + " | ".join(cell(spec, r, ids) for r in results) + " |")
        out.append("")
    out += ["## Suites", "", "| Suite | Ids | " + " | ".join(r.name for r in results) + " |",
            "|---|---|" + "---|" * len(results)]
    for suite in sorted(spec.suites):
        ids = spec.suites[suite]
        out.append(f"| `{suite}` | {len(ids)} | " + " | ".join(cell(spec, r, ids) for r in results) + " |")
    out.append("")
    return "\n".join(out)


def suggest(spec, result):
    unpassed = {}
    for ident in spec.ids:
        if result.state(ident) != "pass":
            unpassed.setdefault(spec.ids[ident]["suite"], []).append(ident)
    entries = []
    for suite in sorted(unpassed):
        ids = unpassed[suite]
        if len(ids) == len(spec.suites[suite]):
            entries.append({"ids": f"{suite}.*" if not suite.startswith("scenarios.") else ids,
                            "status": "todo", "reason": "not implemented yet"})
        else:
            entries.append({"ids": sorted(ids), "status": "todo", "reason": "not implemented yet"})
    return yaml.safe_dump({"exemptions": entries}, sort_keys=False, allow_unicode=True)


def validate_schemas(spec):
    problems = []
    try:
        import jsonschema
    except ImportError:
        print("note: jsonschema is not installed; vector files are not schema-checked", file=sys.stderr)
        return problems
    schema = json.load(open(os.path.join(SPEC, "schemas", "vector-file.schema.json")))
    validator = jsonschema.Draft202012Validator(schema)
    for path in sorted(glob.glob(os.path.join(SPEC, "vectors", "**", "*.json"), recursive=True)):
        for error in validator.iter_errors(json.load(open(path, encoding="utf-8"))):
            problems.append(f"{rel(path)}: {'/'.join(map(str, error.path))}: {error.message}")
    schemas = {}
    for path in sorted(glob.glob(os.path.join(SPEC, "schemas", "*.json"))):
        try:
            document = json.load(open(path))
            jsonschema.Draft202012Validator.check_schema(document)
            schemas[os.path.basename(path)] = document
        except Exception as error:  # noqa: BLE001
            problems.append(f"{rel(path)}: invalid JSON Schema: {error}")
    problems += validate_shapes(schemas)
    return problems


# Which parts of which suites are instances of the data-shape schemas.
SHAPES = [
    ("driver/*.json", "input.config", "driver-config.schema.json"),
    ("driver/*.json", "input.request", "checkout-request.schema.json"),
    ("driver/*.json", "expected.requests[]", "sent-request.schema.json"),
    ("driver/capabilities.json", "expected", "capabilities.schema.json"),
    ("webhook/*.json", "input.request", "incoming-request.schema.json"),
    ("webhook/*.json", "input.config", "driver-config.schema.json"),
    ("return/*.json", "input.request", "incoming-request.schema.json"),
    ("settings/credentials.json", "input.rows[]", "settings-row.schema.json"),
    ("settings/credentials.json", "expected.result", "driver-config.schema.json"),
    ("money/from_decimal.json", "expected.result", "money.schema.json"),
]


def _at(value, path):
    """The values at a dotted path (`[]` iterates a list); missing parts yield nothing."""
    values = [value]
    for part in path.split("."):
        many = part.endswith("[]")
        key = part[:-2] if many else part
        out = []
        for item in values:
            if isinstance(item, dict) and key in item and item[key] is not None:
                out.extend(item[key] if many else [item[key]])
        values = out
    return values


def validate_shapes(schemas):
    import jsonschema
    try:
        from referencing import Registry, Resource
    except ImportError:  # pragma: no cover
        return []
    registry = Registry().with_resources(
        (document["$id"], Resource.from_contents(document)) for document in schemas.values()
    )
    problems = []
    vectors = os.path.join(SPEC, "vectors", "egypay")
    for pattern, path, name in SHAPES:
        validator = jsonschema.Draft202012Validator(schemas[name], registry=registry)
        for file in sorted(glob.glob(os.path.join(vectors, pattern))):
            for case in json.load(open(file, encoding="utf-8"))["cases"]:
                root = {"input": case["input"], "expected": case["expected"]}
                for value in _at(root, path):
                    if isinstance(value, dict) and "error" in value and path.startswith("expected"):
                        continue
                    for error in validator.iter_errors(value):
                        problems.append(f"{case['id']}: {path} is not a {name}: {error.message}")
    for file in sorted(glob.glob(os.path.join(vectors, "**", "*.json"), recursive=True)):
        if os.sep + "fx" + os.sep in file:
            continue  # FX suites use the FX error codes (Error `fx:<code>` carries them)
        for case in json.load(open(file, encoding="utf-8"))["cases"]:
            expected = case["expected"]
            if isinstance(expected, dict) and "error" in expected and set(expected) <= {"error", "missing", "operation", "status", "requests"}:
                rest = {k: v for k, v in expected.items() if k != "requests"}
                validator = jsonschema.Draft202012Validator(schemas["error.schema.json"], registry=registry)
                for error in validator.iter_errors(rest):
                    problems.append(f"{case['id']}: expected error: {error.message}")
    return problems


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("command", choices=["check", "render", "freeze", "suggest", "validate"])
    parser.add_argument("implementation", nargs="?")
    parser.add_argument("--report", action="append", default=[], metavar="IMPL=PATH")
    parser.add_argument("--check", action="store_true", help="render: fail if PARITY.md is out of date")
    parser.add_argument("--output", default=os.path.join(SPEC, "parity", "PARITY.md"))
    args = parser.parse_args()

    spec = Spec()
    problems = list(spec.problems)
    if args.command == "validate":
        problems += validate_schemas(spec)
        for problem in problems:
            print(f"error: {problem}", file=sys.stderr)
        print(f"spec {spec.version}: {len(spec.ids)} ids in {len(spec.suites)} suites, "
              f"{len(spec.requirements)} requirements, {len(spec.operations)} operations")
        sys.exit(1 if problems else 0)

    reports = dict(item.split("=", 1) for item in args.report)
    names = implementations()
    for name in reports:
        if name not in names:
            problems.append(f"no spec/parity/{name}.yaml for reported implementation {name}")
    results = []
    for name in names:
        committed = snapshot_path(name)
        if name in reports:
            report, found = load_report(reports[name])
            if not found:
                problems.append(f"{name}: report {reports[name]} does not exist")
            elif args.command != "freeze" and os.path.exists(committed):
                frozen, _ = load_report(committed)
                if frozen["passed"] != report["passed"] or (
                        report["operations"] is not None and frozen["operations"] != report["operations"]):
                    problems.append(f"{rel(committed)} does not match the {name} report: "
                                    f"run parity.py freeze {name} --report {name}=...")
        else:
            report, found = load_report(committed)
        results.append(Result(spec, name, report, found))

    if args.command == "freeze":
        result = next((r for r in results if r.name == args.implementation), None)
        if result is None or args.implementation not in reports:
            sys.exit(f"freeze needs an implementation and its --report")
        if result.report["failed"]:
            sys.exit(f"{args.implementation}: the report has failures; fix them before freezing")
        os.makedirs(os.path.dirname(snapshot_path(result.name)), exist_ok=True)
        with open(snapshot_path(result.name), "w", encoding="utf-8") as handle:
            json.dump(snapshot(result.report), handle, indent=1)
            handle.write("\n")
        print(f"wrote {rel(snapshot_path(result.name))}")
        return

    if args.command == "suggest":
        result = next((r for r in results if r.name == args.implementation), None)
        if result is None:
            sys.exit(f"unknown implementation {args.implementation}")
        print(suggest(spec, result))
        return

    for result in results:
        problems += result.problems
    print(summary(spec, results))
    if args.command == "render":
        text = render(spec, results)
        if args.check:
            current = open(args.output, encoding="utf-8").read() if os.path.exists(args.output) else ""
            if current != text:
                problems.append(f"{rel(args.output)} is out of date: run parity.py render")
        else:
            with open(args.output, "w", encoding="utf-8") as handle:
                handle.write(text)
            print(f"wrote {rel(args.output)}")
    for problem in problems:
        print(f"error: {problem}", file=sys.stderr)
    if problems:
        print(f"{len(problems)} parity problem(s)", file=sys.stderr)
        sys.exit(1)


if __name__ == "__main__":
    main()
