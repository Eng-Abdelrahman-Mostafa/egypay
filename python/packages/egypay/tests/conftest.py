"""The conformance report plugin: records passed vector ids and the scenario ids of passed tests
marked ``@pytest.mark.scenario("S-...")``, and writes the report when the session ends
(EGYPAY_REPORT, default python/conformance-report.json)."""

from __future__ import annotations

from collections.abc import Generator
from typing import Any

import pytest
from conformance import report


def pytest_configure(config: pytest.Config) -> None:
    config.addinivalue_line(
        "markers", "scenario(*ids): the scenario ids this test proves (recorded in the report when it passes)"
    )


@pytest.hookimpl(hookwrapper=True)
def pytest_runtest_makereport(item: pytest.Item, call: pytest.CallInfo[Any]) -> Generator[None, Any, None]:
    outcome = yield
    rep = outcome.get_result()
    if rep.when == "call" and rep.passed:
        ids = [str(arg) for marker in item.iter_markers("scenario") for arg in marker.args]
        if ids:
            report.scenario(*ids)


def pytest_sessionfinish(session: pytest.Session, exitstatus: int) -> None:
    if report.touched():
        path = report.write_report()
        reporter = session.config.pluginmanager.get_plugin("terminalreporter")
        if reporter is not None:
            reporter.write_line(f"conformance report: {path}")
