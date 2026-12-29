"""Port of go/scenarios_pipeline_test.go: each Egyptian gateway's checkout settles from its
signed paid webhook, delivered twice."""

from __future__ import annotations

import pytest

from scenarios.helpers import settles


@pytest.mark.scenario("S-PIPE-001")
def test_paymob() -> None:
    settles("paymob", None)


@pytest.mark.scenario("S-PIPE-002")
def test_paymob_legacy() -> None:
    settles("paymob_legacy", {"integration_ids": "card=4097558", "iframe_id": "830123"})


@pytest.mark.scenario("S-PIPE-003")
def test_fawry() -> None:
    settles("fawry", None)


@pytest.mark.scenario("S-PIPE-004")
def test_kashier() -> None:
    settles("kashier", None)
