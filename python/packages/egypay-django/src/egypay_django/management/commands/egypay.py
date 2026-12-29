"""``manage.py egypay [COMMAND [FLAGS...]]``: any egypay console command by name, including those
a later egypay adds (``manage.py egypay outbox --limit 100`` or ``egypay:outbox``); without one it
lists them."""

from __future__ import annotations

from argparse import REMAINDER, ArgumentParser
from typing import Any

from django.core.management.base import BaseCommand, CommandError
from egypay.commands import parse_flags
from egypay.gateway.errors import EgypayError

from egypay_django import runtime
from egypay_django.management.base import find_command, run_egypay_command


class Command(BaseCommand):
    help = "Run one of egypay's console commands (without one: list them)"

    def add_arguments(self, parser: ArgumentParser) -> None:
        parser.add_argument("egypay_command", nargs="?", default="", metavar="COMMAND")
        parser.add_argument("egypay_args", nargs=REMAINDER, metavar="FLAGS")

    def handle(self, *args: Any, **options: Any) -> None:
        name = str(options.get("egypay_command") or "")
        if name == "":
            for command in runtime.egypay().commands():
                usage = " ".join(
                    "--" + spec.name + ("" if spec.kind == "bool" else " " + spec.kind.upper())
                    for spec in command.flags()
                )
                self.stdout.write(f"{command.name():<26} {command.description()}")
                if usage:
                    self.stdout.write(f"{'':<26} {usage}")
            return
        if not name.startswith("egypay:"):
            name = "egypay:" + name
        command = find_command(name)
        try:
            flags = parse_flags(command.flags(), list(options.get("egypay_args") or []))
        except EgypayError as error:
            raise CommandError(error.message) from error
        code = run_egypay_command(self, command, flags)
        if code != 0:
            raise CommandError(f"{name} failed (exit code {code})", returncode=code)
