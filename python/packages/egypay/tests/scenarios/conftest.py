"""Scenario test support: the shared helpers get pytest's assertion rewriting (their asserts show
the compared values), and every scenario test runs on each configured engine through
``egypay.testing.engines`` (SQLite always; MySQL and PostgreSQL when EGYPAY_TEST_MYSQL_URL /
EGYPAY_TEST_POSTGRES_URL are set). The ``scenario`` marker and the report plugin live in
tests/conftest.py."""

from __future__ import annotations

import pytest

pytest.register_assert_rewrite("scenarios.helpers")
