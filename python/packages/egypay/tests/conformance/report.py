"""The conformance report: what the vector and scenario tests proved in this session.

Tests record into this module; the pytest plugin in tests/conftest.py writes the report at the
end of the session (EGYPAY_REPORT, default python/conformance-report.json).
"""

from __future__ import annotations

import json
import os
from pathlib import Path
from typing import Any

from .vectors import REPO, SPEC

IMPL_VERSION = "0.1.0"

_passed: set[str] = set()
_scenarios: set[str] = set()
_failed: list[dict[str, str]] = []
_operations: list[str] | None = None
_touched = False


def pass_(id: str) -> None:
    global _touched
    _touched = True
    _passed.add(id)


def fail(id: str, message: str) -> None:
    global _touched
    _touched = True
    _failed.append({"id": id, "message": message})


def operations(ops: list[str]) -> None:
    global _operations
    _operations = sorted(ops)


def scenario(*ids: str) -> None:
    """Record scenario ids (the plugin calls it for a passed test marked with them)."""
    global _touched
    _touched = True
    _scenarios.update(ids)


def touched() -> bool:
    """Whether anything was recorded (a run of unrelated tests writes no report)."""
    return _touched


def spec_version() -> str:
    return (SPEC / "SPEC_VERSION").read_text().strip()


def report_path() -> Path:
    env = os.environ.get("EGYPAY_REPORT")
    return Path(env) if env else REPO / "python" / "conformance-report.json"


def write_report() -> Path:
    """Write the report; its path."""
    report: dict[str, Any] = {
        "impl": "python",
        "impl_version": IMPL_VERSION,
        "spec": spec_version(),
        "passed": sorted(_passed),
        "failed": sorted(_failed, key=lambda f: f["id"]),
        "scenarios_passed": sorted(_scenarios),
    }
    if _operations is not None:
        report["operations"] = _operations
    path = report_path()
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(report, indent=2) + "\n")
    return path
