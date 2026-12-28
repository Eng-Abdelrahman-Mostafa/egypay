"""One test per conformance vector case (spec/vectors), recorded in the report."""

from __future__ import annotations

import traceback
from collections.abc import Iterator

import pytest
from egypay.gateway import background

from . import report
from .vectors import Case, NotPorted, all_handlers, load_handlers, load_suites, run_case

load_handlers()
_CASES: list[Case] = [c for suite in load_suites() for c in suite.cases]
_HANDLERS = all_handlers()
_USED = {c.operation for c in _CASES}
_complete = {"value": True}


@pytest.fixture(scope="module", autouse=True)
def _operations() -> Iterator[None]:
    yield
    if _complete["value"] and all(op in _HANDLERS for op in _USED):
        report.operations(list(_HANDLERS))


@pytest.mark.parametrize("case", _CASES, ids=[c.id for c in _CASES])
def test_vector(case: Case) -> None:
    if case.operation not in _HANDLERS:
        _complete["value"] = False
        pytest.skip(f"no handler for `{case.operation}` yet")
    try:
        message = run_case(background, case)
    except NotPorted as error:
        _complete["value"] = False
        pytest.skip(str(error))
    except Exception:
        message = "threw: " + traceback.format_exc()
    if message != "":
        report.fail(case.id, message)
        pytest.fail(message, pytrace=False)
    report.pass_(case.id)
