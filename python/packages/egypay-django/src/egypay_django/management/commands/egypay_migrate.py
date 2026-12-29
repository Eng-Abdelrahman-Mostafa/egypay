"""``manage.py egypay_migrate``: create or upgrade egypay's tables, the same as
``manage.py migrate egypay_django`` on egypay's database alias."""

from __future__ import annotations

from argparse import ArgumentParser
from typing import Any

from django.core.management import call_command
from django.core.management.base import BaseCommand

from egypay_django import conf


class Command(BaseCommand):
    help = "Create or upgrade egypay's tables (migrate egypay_django on egypay's database)"

    def add_arguments(self, parser: ArgumentParser) -> None:
        parser.add_argument("--database", default=None, help="The alias (default: egypay's).")

    def handle(self, *args: Any, **options: Any) -> None:
        database = options.get("database") or conf.options().database
        call_command(
            "migrate",
            "egypay_django",
            database=database,
            verbosity=options.get("verbosity", 1),
            stdout=self.stdout,
            stderr=self.stderr,
        )
