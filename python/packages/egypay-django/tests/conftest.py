"""Boots the test Django project (egypay_testproject) for this package's tests."""

from __future__ import annotations

import os
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
if str(HERE) not in sys.path:
    sys.path.insert(0, str(HERE))
os.environ.setdefault("DJANGO_SETTINGS_MODULE", "egypay_testproject.settings")

import django  # noqa: E402
from django.apps import apps  # noqa: E402

if not apps.ready:
    django.setup()

from collections.abc import Iterator  # noqa: E402
from typing import Any  # noqa: E402

import egypay_django  # noqa: E402
import pytest  # noqa: E402
from django.conf import settings  # noqa: E402
from egypay.drivers.fake import FakeGateway  # noqa: E402
from egypay_django.signals import egypay_event  # noqa: E402

ALIASES = [alias for alias in ("default", "mysql", "postgres") if alias in settings.DATABASES]
"""The database aliases of this run: SQLite always, MySQL and PostgreSQL when configured."""


@pytest.fixture(params=ALIASES)
def alias(request: pytest.FixtureRequest, settings: Any) -> Iterator[str]:
    """egypay on each configured database in turn (a fresh manager per test)."""
    settings.EGYPAY = {**settings.EGYPAY, "DATABASE": request.param}
    egypay_django.reset()
    yield request.param
    egypay_django.reset()
    _empty_egypay_tables(request.param)


def _empty_egypay_tables(alias: str) -> None:
    """Django's flush leaves egypay's tables alone (they have no models): empty them after each
    test so no test sees another's rows."""
    from django.db import connections

    connection = connections[alias]
    tables = [
        t for t in connection.introspection.table_names() if t.startswith("payment_") or t == "settings"
    ]
    with connection.cursor() as cursor:
        for table in tables:
            cursor.execute(f"DELETE FROM {connection.ops.quote_name(table)}")


@pytest.fixture
def fake(alias: str) -> FakeGateway:
    """The scriptable fake driver behind the `fake` gateway."""
    return egypay_django.egypay().fake("fake")


class Received:
    """The egypay events received through the generic signal."""

    def __init__(self) -> None:
        self.events: list[Any] = []

    def __call__(self, sender: Any, event: Any, ctx: Any, **kwargs: Any) -> None:
        self.events.append(event)

    def names(self) -> list[str]:
        return [str(event.name) for event in self.events]


@pytest.fixture
def received() -> Iterator[Received]:
    """Every egypay event sent as a signal during the test."""
    receiver = Received()
    egypay_event.connect(receiver, weak=False, dispatch_uid="egypay-django-tests")
    yield receiver
    egypay_event.disconnect(dispatch_uid="egypay-django-tests")
