"""Management commands over egypay's console commands (egypay.commands): one Django command per
egypay command, with the same flags (``--older-than 5``, ``--tenant acme``…)."""

from __future__ import annotations

import time
from argparse import ArgumentParser
from typing import Any

from django.core.management.base import BaseCommand, CommandError, OutputWrapper
from django.db import close_old_connections
from egypay.commands import Command, Flags, FlagSpec, parse_flags
from egypay.gateway.errors import EgypayError

from egypay_django import runtime

__all__ = ["EgypayCommand", "ManagementConsole", "find_command", "run_egypay_command"]


class ManagementConsole:
    """An egypay console on a management command's stdout and stderr."""

    def __init__(self, command: BaseCommand) -> None:
        self._out: OutputWrapper = command.stdout
        self._err: OutputWrapper = command.stderr
        self._style = command.style

    def line(self, text: str) -> None:
        self._out.write(text)

    def info(self, text: str) -> None:
        self._out.write(text)

    def warn(self, text: str) -> None:
        self._err.write(self._style.WARNING(text))

    def error(self, text: str) -> None:
        self._err.write(self._style.ERROR(text))

    def table(self, headers: list[str], rows: list[list[str]]) -> None:
        widths = [len(h) for h in headers]
        for row in rows:
            for i, cell in enumerate(row[: len(widths)]):
                widths[i] = max(widths[i], len(cell))

        def render(cells: list[str]) -> str:
            return " | ".join(cell.ljust(widths[i]) for i, cell in enumerate(cells[: len(widths)])).rstrip()

        self._out.write(render(headers))
        self._out.write("-+-".join("-" * w for w in widths))
        for row in rows:
            self._out.write(render(row))


def find_command(name: str) -> Command:
    """egypay's console command called name (``egypay:outbox``)."""
    for command in runtime.egypay().commands():
        if command.name() == name:
            return command
    raise CommandError(f"egypay has no command {name!r}")


def _dest(spec: FlagSpec) -> str:
    return spec.name.replace("-", "_")


def add_flags(parser: ArgumentParser, specs: list[FlagSpec]) -> None:
    """The argparse options of egypay flags (values are checked by egypay's parser)."""
    for spec in specs:
        option = "--" + spec.name
        if spec.kind == "bool":
            parser.add_argument(option, dest=_dest(spec), action="store_true", default=False)
        elif spec.kind == "list":
            parser.add_argument(option, dest=_dest(spec), action="append", default=None, metavar="VALUE")
        else:
            shown = "" if spec.default is None or spec.default == "" else f" (default {spec.default})"
            parser.add_argument(
                option, dest=_dest(spec), default=None, metavar=spec.kind.upper(), help=f"{spec.kind}{shown}"
            )


def flags_from_options(specs: list[FlagSpec], options: dict[str, Any]) -> Flags:
    """egypay's flags from parsed (or ``call_command``) options."""
    args: list[str] = []
    for spec in specs:
        value = options.get(_dest(spec))
        if value is None or value is False:
            continue
        if spec.kind == "bool":
            args.append("--" + spec.name)
        elif spec.kind == "list":
            values = value if isinstance(value, list | tuple) else [value]
            for item in values:
                args.append(f"--{spec.name}={item}")
        else:
            args.append(f"--{spec.name}={value}")
    try:
        return parse_flags(specs, args)
    except EgypayError as error:
        raise CommandError(error.message) from error


def run_egypay_command(command: BaseCommand, egypay_command: Command, flags: Flags) -> int:
    """Run an egypay command with the management command's output; its exit code."""
    e = runtime.egypay()
    try:
        return egypay_command.run(e.bind(), flags, ManagementConsole(command))
    except EgypayError as error:
        raise CommandError(f"{egypay_command.name()}: {error.message}") from error


class EgypayCommand(BaseCommand):
    """A management command running one egypay command (``egypay_command``). With ``repeatable``,
    ``--every SECONDS`` runs it again and again (a worker) until interrupted."""

    egypay_command = ""
    repeatable = False

    def create_parser(self, prog_name: str, subcommand: str, **kwargs: Any) -> Any:
        if not self.help:
            try:
                self.help = find_command(self.egypay_command).description()
            except Exception:
                self.help = f"Run egypay's {self.egypay_command}"
        return super().create_parser(prog_name, subcommand, **kwargs)

    def add_arguments(self, parser: ArgumentParser) -> None:
        add_flags(parser, find_command(self.egypay_command).flags())
        if self.repeatable:
            parser.add_argument(
                "--every",
                type=int,
                default=0,
                metavar="SECONDS",
                help="Run again every SECONDS seconds until interrupted (a worker).",
            )

    def handle(self, *args: Any, **options: Any) -> None:
        egypay_command = find_command(self.egypay_command)
        flags = flags_from_options(egypay_command.flags(), options)
        every = int(options.get("every") or 0) if self.repeatable else 0
        while True:
            close_old_connections()  # a worker must not keep a connection the server dropped
            code = run_egypay_command(self, egypay_command, flags)
            if every <= 0:
                break
            try:
                time.sleep(every)
            except KeyboardInterrupt:
                break
        if code != 0:
            raise CommandError(f"{egypay_command.name()} failed (exit code {code})", returncode=code)
