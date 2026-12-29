"""The ``egypay`` console script: egypay's console commands from a shell.

Usage::

    egypay list                                   # the commands and their flags
    egypay migrate                                # run egypay's migrations
    egypay egypay:drivers                         # (or: egypay drivers)
    egypay egypay:reconcile --older-than 30 --all-tenants
    egypay egypay:webhooks:retry --tenant acme --central
    egypay egypay:outbox
    egypay egypay:routing:simulate --amount 100.00 --currency EGP
    egypay egypay:routing:validate
    egypay egypay:routing:export

The commands are those of :func:`egypay.commands.commands` (the ``egypay:`` prefix may be left
out); ``migrate`` and ``list`` belong to this script only.

Configuration comes from the environment:

- ``EGYPAY_*``: egypay's own configuration (see :func:`egypay.config.from_env`), e.g.
  ``EGYPAY_DEFAULT``, ``EGYPAY_<GATEWAY>_<KEY>``, ``EGYPAY_STORAGE``.
- ``EGYPAY_DATABASE_URL`` (or, when unset, ``DATABASE_URL``): the database egypay's tables live in:
  ``sqlite:path/to/file.sqlite``, ``mysql://user:pass@host:3306/db`` (needs the ``mysql`` extra) or
  ``postgres://user:pass@host:5432/db`` (needs the ``postgres`` extra). Without one, only commands
  that need no database (``egypay:drivers``, ``egypay:routing:validate`` on configured rules) work.

Tenancy needs an application: applications with tenants run the commands through their framework
integration (or :class:`egypay.package.Package` with a tenant resolver) instead.

Exit codes: the command's own (0 success, 1 some work failed), 1 for an egypay error, 2 for a usage
error.
"""

from __future__ import annotations

import os
import sys
from collections.abc import Sequence
from typing import TYPE_CHECKING, TextIO

from egypay.gateway.errors import EgypayError

if TYPE_CHECKING:
    from egypay.commands import Command
    from egypay.package import Package

__all__ = ["DATABASE_URL_VARIABLES", "StreamConsole", "build_package", "database_url", "main"]

DATABASE_URL_VARIABLES = ("EGYPAY_DATABASE_URL", "DATABASE_URL")
"""The environment variables the database URL is read from, in order."""

_PROGRAM = "egypay"


class StreamConsole:
    """A console writing lines to stdout and warnings and errors to stderr."""

    def __init__(self, out: TextIO | None = None, err: TextIO | None = None) -> None:
        self._out = out if out is not None else sys.stdout
        self._err = err if err is not None else sys.stderr

    def line(self, text: str) -> None:
        print(text, file=self._out)

    def info(self, text: str) -> None:
        print(text, file=self._out)

    def warn(self, text: str) -> None:
        print(text, file=self._err)

    def error(self, text: str) -> None:
        print(text, file=self._err)

    def table(self, headers: list[str], rows: list[list[str]]) -> None:
        widths = [len(h) for h in headers]
        for row in rows:
            for i, cell in enumerate(row[: len(widths)]):
                widths[i] = max(widths[i], len(cell))

        def render(cells: Sequence[str]) -> str:
            return " | ".join(cell.ljust(widths[i]) for i, cell in enumerate(cells)).rstrip()

        print(render(headers), file=self._out)
        print("-+-".join("-" * w for w in widths), file=self._out)
        for row in rows:
            print(render(row), file=self._out)


def database_url(environ: dict[str, str] | os._Environ[str] | None = None) -> str:
    """The database URL from the environment ('' when none is set)."""
    env = os.environ if environ is None else environ
    for name in DATABASE_URL_VARIABLES:
        value = env.get(name, "")
        if value != "":
            return value
    return ""


def build_package(environ: dict[str, str] | os._Environ[str] | None = None) -> Package:
    """An egypay installed from the environment (EGYPAY_* and the database URL)."""
    import egypay  # noqa: F401  (registers the routing commands)
    from egypay.db.database import Database
    from egypay.package import Package, PackageOptions

    env = dict(os.environ if environ is None else environ)
    url = database_url(env)
    database = Database.from_url(url) if url != "" else None

    def lookup(key: str) -> str | None:
        return env.get(key)

    return Package(PackageOptions(env=lookup, database=database))


def _find(commands: Sequence[Command], name: str) -> Command | None:
    wanted = name if name.startswith("egypay:") else "egypay:" + name
    return next((c for c in commands if c.name() == wanted), None)


def _flag_usage(command: Command) -> str:
    parts: list[str] = []
    for spec in command.flags():
        if spec.kind == "bool":
            parts.append(f"[--{spec.name}]")
        elif spec.kind == "list":
            parts.append(f"[--{spec.name} VALUE ...]")
        else:
            default = "" if spec.default in (None, "") else f" (default {spec.default})"
            parts.append(f"[--{spec.name} {spec.kind.upper()}{default}]")
    return " ".join(parts)


def _usage(commands: Sequence[Command], out: TextIO) -> None:
    print(f"usage: {_PROGRAM} <command> [flags]", file=out)
    print("", file=out)
    print("commands:", file=out)
    rows = [("list", "List the commands and their flags"), ("migrate", "Run egypay's migrations")]
    rows += [(c.name(), c.description()) for c in commands]
    width = max(len(name) for name, _ in rows)
    for name, description in rows:
        print(f"  {name.ljust(width)}  {description}", file=out)
    print("", file=out)
    print("environment: EGYPAY_* (configuration), EGYPAY_DATABASE_URL or DATABASE_URL (database)", file=out)


def _list(commands: Sequence[Command], out: TextIO) -> None:
    for c in commands:
        print(f"{c.name()}  {c.description()}", file=out)
        usage = _flag_usage(c)
        if usage:
            print(f"    {usage}", file=out)


def main(argv: Sequence[str] | None = None) -> int:
    """Run the console script; the exit code."""
    args = list(sys.argv[1:] if argv is None else argv)
    out, err = sys.stdout, sys.stderr
    if args and args[0] in ("--version", "-V", "version"):
        import egypay

        print(f"egypay {egypay.__version__} (spec {egypay.SPEC_VERSION})", file=out)
        return 0
    try:
        package = build_package()
    except EgypayError as error:
        print(f"{_PROGRAM}: {error.message}", file=err)
        return 1
    try:
        from egypay.commands import commands as list_commands
        from egypay.commands import parse_flags

        e = package.egypay
        available = list_commands(e)
        if not args or args[0] in ("-h", "--help", "help"):
            _usage(available, out if args else err)
            return 0 if args else 2
        name, rest = args[0], args[1:]
        if name == "list":
            _list(available, out)
            return 0
        if name == "migrate":
            if rest:
                print(f"{_PROGRAM}: migrate takes no arguments", file=err)
                return 2
            if database_url() == "":
                print(f"{_PROGRAM}: set EGYPAY_DATABASE_URL (or DATABASE_URL) to migrate", file=err)
                return 2
            ran = package.migrate()
            print(f"{ran} migration(s) ran", file=out)
            return 0
        command = _find(available, name)
        if command is None:
            print(f"{_PROGRAM}: no command `{name}` (see `{_PROGRAM} list`)", file=err)
            return 2
        if rest and rest[0] in ("-h", "--help"):
            print(f"usage: {_PROGRAM} {command.name()} {_flag_usage(command)}".rstrip(), file=out)
            print(command.description(), file=out)
            return 0
        try:
            flags = parse_flags(command.flags(), rest)
        except EgypayError as error:
            print(f"{_PROGRAM}: {error.message}", file=err)
            return 2
        try:
            return command.run(e.bind(), flags, StreamConsole(out, err))
        except EgypayError as error:
            print(f"{_PROGRAM}: {error.message}", file=err)
            return 1
    finally:
        database = package.egypay.database()
        if database is not None:
            database.close()


if __name__ == "__main__":
    sys.exit(main())
