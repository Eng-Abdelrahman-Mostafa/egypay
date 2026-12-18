"""The parity gate turns red on every kind of gap. Run: python3 -m unittest discover -s spec/tools/parity"""

import os
import sys
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

import parity  # noqa: E402

SPEC = parity.Spec()


def result(passed, exemptions=(), failed=(), operations=None):
    report = {"passed": set(passed), "failed": list(failed), "operations": operations,
              "impl_version": None, "spec": None}
    original = parity.load_exemptions
    parity.load_exemptions = lambda name: {"exemptions": list(exemptions)}
    try:
        return parity.Result(SPEC, "test", report, True)
    finally:
        parity.load_exemptions = original


def core_id():
    return next(i for i, info in sorted(SPEC.ids.items()) if info["profile"] == "core")


class ParityGate(unittest.TestCase):
    def test_everything_passed_is_green(self):
        self.assertEqual(result(SPEC.ids).problems, [])

    def test_a_dropped_id_is_red(self):
        dropped = core_id()
        problems = result(set(SPEC.ids) - {dropped}).problems
        self.assertEqual(problems, [f"test: {dropped} neither passes nor is exempted"])

    def test_exempting_a_passing_id_is_red(self):
        ident = core_id()
        problems = result(SPEC.ids, [{"ids": ident, "status": "todo", "reason": "r"}]).problems
        self.assertTrue(any("which passes" in p for p in problems), problems)

    def test_an_exempted_id_is_green(self):
        ident = core_id()
        exemption = {"ids": ident, "status": "todo", "reason": "not yet"}
        self.assertEqual(result(set(SPEC.ids) - {ident}, [exemption]).problems, [])

    def test_core_ids_cannot_be_not_applicable(self):
        ident = core_id()
        exemption = {"ids": ident, "status": "n/a", "reason": "r"}
        problems = result(set(SPEC.ids) - {ident}, [exemption]).problems
        self.assertTrue(any("is core" in p for p in problems), problems)

    def test_an_exemption_needs_a_reason_and_a_match(self):
        problems = result(SPEC.ids, [{"ids": "egypay.nothing.*", "status": "todo"}]).problems
        self.assertTrue(any("no reason" in p for p in problems), problems)
        self.assertTrue(any("matches no id" in p for p in problems), problems)

    def test_a_failure_is_red(self):
        ident = core_id()
        problems = result(SPEC.ids, failed=[{"id": ident, "message": "boom"}]).problems
        self.assertTrue(any(f"failed {ident}" in p for p in problems), problems)

    def test_a_missing_operation_is_red(self):
        operations = set(SPEC.operations) - {"gateway.checkout"}
        problems = result(SPEC.ids, operations=operations).problems
        self.assertIn("test: dispatcher has no operation gateway.checkout", problems)

    def test_a_snapshot_round_trips(self):
        report = {"passed": {core_id()}, "failed": [], "operations": {"gateway.checkout"},
                  "impl_version": "1.0.0", "spec": SPEC.version}
        frozen = parity.snapshot(report)
        self.assertEqual(frozen["passed"], [core_id()])
        self.assertEqual(frozen["operations"], ["gateway.checkout"])


if __name__ == "__main__":
    unittest.main()
