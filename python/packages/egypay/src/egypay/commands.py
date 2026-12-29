"""egypay's console commands: egypay:drivers, egypay:reconcile, egypay:webhooks:retry,
egypay:outbox and the routing commands (:mod:`egypay.routing_admin`). The scoped ones take
--tenant ID (repeatable), --central and --all-tenants.

Framework integrations list them with :func:`commands` and run them with :func:`run_command` (a
command line) or ``command.run(ctx, parse_flags(command.flags(), args), console)``; the ``egypay``
console script (:mod:`egypay.cli`) runs them from a shell.
"""

from __future__ import annotations

import re
from collections.abc import Callable, Sequence
from dataclasses import dataclass, field
from typing import TYPE_CHECKING, Literal, Protocol, TypeAlias

from egypay.gateway.config import missing_keys
from egypay.gateway.ctx import Ctx, background
from egypay.gateway.errors import EgypayError, err_config, err_framework, err_invalid_request
from egypay.gateway.scope import CENTRAL_OWNER

if TYPE_CHECKING:
    from egypay.manager import Egypay
    from egypay.payments import Payments

__all__ = [
    "SCOPE_FLAGS",
    "BufferConsole",
    "Command",
    "CommandResult",
    "Console",
    "FlagKind",
    "FlagSpec",
    "FlagValue",
    "Flags",
    "commands",
    "in_owner",
    "parse_flags",
    "register_command",
    "run_command",
    "scope_keys",
    "scope_label",
]


class Console(Protocol):
    """Where a command writes."""

    def line(self, text: str) -> None: ...
    def info(self, text: str) -> None: ...
    def warn(self, text: str) -> None: ...
    def error(self, text: str) -> None: ...
    def table(self, headers: list[str], rows: list[list[str]]) -> None: ...


class BufferConsole:
    """A console that collects what is written as lines of text."""

    def __init__(self) -> None:
        self.lines: list[str] = []

    def line(self, text: str) -> None:
        self.lines.append(text)

    def info(self, text: str) -> None:
        self.lines.append(text)

    def warn(self, text: str) -> None:
        self.lines.append(text)

    def error(self, text: str) -> None:
        self.lines.append(text)

    def table(self, headers: list[str], rows: list[list[str]]) -> None:
        self.lines.append(" | ".join(headers))
        for row in rows:
            self.lines.append(" | ".join(row))

    def output(self) -> str:
        """Everything written, one line each."""
        return "".join(line + "\n" for line in self.lines)


FlagKind: TypeAlias = Literal["bool", "uint", "int", "list", "string"]


@dataclass(frozen=True)
class FlagSpec:
    """A flag definition: a value flag takes the next argument (or ``--name=value``)."""

    name: str
    kind: FlagKind
    default: int | str | None = None


FlagValue: TypeAlias = int | bool | str | list[str]
Flags: TypeAlias = dict[str, FlagValue]
"""Parsed flags by name."""


class Command(Protocol):
    """A console command."""

    def name(self) -> str: ...
    def description(self) -> str: ...
    def flags(self) -> list[FlagSpec]:
        """The flags the command takes."""
        ...

    def run(self, ctx: Ctx, flags: Flags, out: Console) -> int:
        """Run it; the exit code (0: success)."""
        ...


_TRUE = ("1", "t", "true", "T", "TRUE", "True")
_UINT = re.compile(r"[0-9]+")
_INT = re.compile(r"-?[0-9]+")


def parse_flags(specs: Sequence[FlagSpec], args: Sequence[str]) -> Flags:
    """Parse args against specs (Go flag syntax: -name or --name, the value as the next argument or
    after =)."""
    flags: Flags = {}
    for spec in specs:
        if spec.kind == "bool":
            flags[spec.name] = False
        elif spec.kind == "list":
            flags[spec.name] = []
        elif spec.kind == "string":
            flags[spec.name] = spec.default if spec.default is not None else ""
        else:
            flags[spec.name] = spec.default if spec.default is not None else 0
    i = 0
    while i < len(args):
        arg = args[i]
        if not arg.startswith("-") or arg in ("-", "--"):
            raise err_invalid_request(f"unexpected argument `{arg}`")
        name = re.sub(r"^--?", "", arg)
        value: str | None = None
        eq = name.find("=")
        if eq >= 0:
            value = name[eq + 1 :]
            name = name[:eq]
        found = next((s for s in specs if s.name == name), None)
        if found is None:
            raise err_invalid_request(f"flag provided but not defined: -{name}")
        spec = found
        if spec.kind == "bool":
            flags[name] = True if value is None else value in _TRUE
            i += 1
            continue
        if value is None:
            if i + 1 >= len(args):
                raise err_invalid_request(f"flag needs an argument: -{name}")
            i += 1
            value = args[i]
        if spec.kind == "list":
            current = flags[name]
            assert isinstance(current, list)
            current.append(value)
        elif spec.kind == "string":
            flags[name] = value
        else:
            pattern = _UINT if spec.kind == "uint" else _INT
            if pattern.fullmatch(value) is None:
                raise err_invalid_request(f'invalid value "{value}" for flag -{name}')
            flags[name] = int(value)
        i += 1
    return flags


SCOPE_FLAGS: list[FlagSpec] = [
    FlagSpec("tenant", "list"),
    FlagSpec("all-tenants", "bool"),
    FlagSpec("central", "bool"),
]
"""The --tenant (repeatable), --all-tenants and --central flags of a scoped command."""


def _int_flag(flags: Flags, name: str) -> int:
    value = flags.get(name, 0)
    return value if isinstance(value, int) and not isinstance(value, bool) else 0


def scope_keys(e: Egypay, ctx: Ctx, flags: Flags) -> list[str]:
    """The owner keys a scoped command runs for ('' is the central application)."""
    if flags.get("all-tenants") is True:
        tenants = e.tenancy()
        if tenants is None:
            raise err_config("--all-tenants needs tenancy")
        try:
            keys = list(tenants.tenants(ctx))
        except Exception as error:
            raise err_framework(_message_of(error), error) from error
        keys.sort()
        return [*keys, ""]
    given = flags.get("tenant")
    tenants_flag = list(given) if isinstance(given, list) else []
    if len(tenants_flag) == 0:
        return [""]
    if flags.get("central") is True:
        tenants_flag.append("")
    return tenants_flag


def scope_label(key: str) -> str:
    """'central' or 'tenant <key>' (internal)."""
    return "central" if key == "" else "tenant " + key


def in_owner(e: Egypay, ctx: Ctx, key: str) -> tuple[Ctx, Payments]:
    """The context and payment service of one owner (internal; Go's Egypay.in)."""
    from egypay import scope as _scope

    scope = _scope.SCOPE_CENTRAL if key == CENTRAL_OWNER else _scope.tenant_scope(key)
    return _scope.with_tenant(ctx, key), e.payments().scope(scope)


def _clamp_minutes(minutes: int) -> int:
    """Minutes as milliseconds, at most 100 years."""
    return min(minutes, 52_560_000) * 60_000


def _message_of(error: BaseException) -> str:
    return error.message if isinstance(error, EgypayError) else str(error)


class DriversCommand:
    """egypay:drivers lists the payment gateways, their configuration and capabilities."""

    def __init__(self, e: Egypay) -> None:
        self.e = e

    def name(self) -> str:
        return "egypay:drivers"

    def description(self) -> str:
        return "List the payment gateways, their configuration and capabilities"

    def flags(self) -> list[FlagSpec]:
        return []

    def run(self, ctx: Ctx, flags: Flags, out: Console) -> int:
        from egypay import config as _config
        from egypay import scope as _scope

        e = self.e
        names = _config.config_driver_names(e.config())
        for name in e.names():
            if name not in names:
                names.append(name)
        names.sort()
        owner = _scope.current_owner(ctx)
        rows: list[list[str]] = []
        for name in names:
            try:
                driver = e.driver_for(owner, name, ctx)
            except Exception:
                continue
            caps = driver.capabilities()
            config = driver.config()
            missing = missing_keys(driver.gateway().config_keys(), config)
            configured = "no (missing " + ", ".join(missing) + ")" if missing else "yes"
            if not config.is_enabled():
                configured += ", disabled"
            proof = "signature" if caps.signature_covers_outcome else "inquiry"
            rows.append(
                [
                    name,
                    config.driver,
                    str(config.mode),
                    configured,
                    ", ".join(str(o) for o in caps.operations),
                    ", ".join(str(m) for m in caps.methods),
                    proof,
                ]
            )
        out.table(["Name", "Driver", "Mode", "Configured", "Operations", "Methods", "Webhook proof"], rows)
        out.info("default driver: " + e.config().default)
        return 0


class ReconcileCommand:
    """egypay:reconcile inquires open payments the provider never confirmed."""

    def __init__(self, e: Egypay) -> None:
        self.e = e

    def name(self) -> str:
        return "egypay:reconcile"

    def description(self) -> str:
        return "Inquire open payments the provider never confirmed"

    def flags(self) -> list[FlagSpec]:
        return [FlagSpec("older-than", "uint", 0), FlagSpec("limit", "int", 500), *SCOPE_FLAGS]

    def run(self, ctx: Ctx, flags: Flags, out: Console) -> int:
        keys = scope_keys(self.e, ctx, flags)
        minutes = _int_flag(flags, "older-than")
        if minutes == 0:
            minutes = self.e.config().reconcile_after
        failures = 0
        for key in keys:
            octx, payments = in_owner(self.e, ctx, key)
            try:
                report = payments.reconcile(_clamp_minutes(minutes), _int_flag(flags, "limit"), octx)
            except Exception as error:
                out.error(f"{scope_label(key)}: {_message_of(error)}")
                failures += 1
                continue
            out.line(
                f"{scope_label(key)}: {report.checked} checked, {report.changed} changed, "
                f"{len(report.failed)} failed"
            )
            for f in report.failed:
                out.warn(f.reference + ": " + f.error)
            failures += len(report.failed)
        return 1 if failures > 0 else 0


class RetryWebhooksCommand:
    """egypay:webhooks:retry processes again the stored webhooks whose processing failed."""

    def __init__(self, e: Egypay) -> None:
        self.e = e

    def name(self) -> str:
        return "egypay:webhooks:retry"

    def description(self) -> str:
        return "Process again the stored webhooks whose processing failed"

    def flags(self) -> list[FlagSpec]:
        return [
            FlagSpec("older-than", "uint", 1),
            FlagSpec("limit", "int", 500),
            FlagSpec("max-attempts", "int", 20),
            *SCOPE_FLAGS,
        ]

    def run(self, ctx: Ctx, flags: Flags, out: Console) -> int:
        keys = scope_keys(self.e, ctx, flags)
        failures = 0
        for key in keys:
            octx, payments = in_owner(self.e, ctx, key)
            try:
                result = payments.retry_webhooks(
                    _clamp_minutes(_int_flag(flags, "older-than")),
                    _int_flag(flags, "limit"),
                    _int_flag(flags, "max-attempts"),
                    octx,
                )
            except Exception as error:
                out.error(f"{scope_label(key)}: {_message_of(error)}")
                failures += 1
                continue
            out.line(f"{scope_label(key)}: {result.tried} retried, {result.succeeded} processed")
            failures += result.tried - result.succeeded
        return 1 if failures > 0 else 0


class DeliverOutboxCommand:
    """egypay:outbox delivers the payment events whose delivery failed."""

    def __init__(self, e: Egypay) -> None:
        self.e = e

    def name(self) -> str:
        return "egypay:outbox"

    def description(self) -> str:
        return "Deliver the payment events whose delivery failed"

    def flags(self) -> list[FlagSpec]:
        return [FlagSpec("older-than", "uint", 1), FlagSpec("limit", "int", 500), *SCOPE_FLAGS]

    def run(self, ctx: Ctx, flags: Flags, out: Console) -> int:
        keys = scope_keys(self.e, ctx, flags)
        failures = 0
        for key in keys:
            octx, payments = in_owner(self.e, ctx, key)
            try:
                result = payments.deliver_outbox(
                    _clamp_minutes(_int_flag(flags, "older-than")), _int_flag(flags, "limit"), octx
                )
            except Exception as error:
                out.error(f"{scope_label(key)}: {_message_of(error)}")
                failures += 1
                continue
            out.line(f"{scope_label(key)}: {result.tried} pending, {result.delivered} delivered")
            failures += result.tried - result.delivered
        return 1 if failures > 0 else 0


_extra_commands: list[Callable[[Egypay], Command]] = []


def register_command(make: Callable[[Egypay], Command]) -> None:
    """Add a command to every manager's list (internal: the routing commands)."""
    _extra_commands.append(make)


def commands(e: Egypay) -> list[Command]:
    """egypay's console commands for e."""
    return [
        DriversCommand(e),
        ReconcileCommand(e),
        RetryWebhooksCommand(e),
        DeliverOutboxCommand(e),
        *(make(e) for make in _extra_commands),
    ]


@dataclass
class CommandResult:
    """The outcome of a command run."""

    output: str
    exit_code: int
    lines: list[str] = field(default_factory=list)
    """What was written, one entry per line."""


def run_command(e: Egypay, line: str, ctx: Ctx = background) -> CommandResult:
    """Run the command a line names ("egypay:reconcile --older-than 1") among e's commands with
    ctx; an error a command raises propagates."""
    fields = line.split()
    if len(fields) == 0:
        raise err_invalid_request("no command")
    command = next((c for c in commands(e) if c.name() == fields[0]), None)
    if command is None:
        raise err_invalid_request(f"no command `{fields[0]}`")
    flags = parse_flags(command.flags(), fields[1:])
    out = BufferConsole()
    exit_code = command.run(e.bind(ctx), flags, out)
    return CommandResult(out.output(), exit_code, list(out.lines))
