"""Running egypay's console commands in tests."""

from __future__ import annotations

from typing import TYPE_CHECKING

from egypay.gateway.ctx import Ctx

if TYPE_CHECKING:
    from egypay.commands import CommandResult
    from egypay.manager import Egypay
    from egypay.testing.egypaytest import Harness

__all__ = ["command", "run_command"]


def command(h: Harness, line: str) -> CommandResult:
    """Run one of egypay's console commands ("egypay:reconcile --older-than 1") with the harness's
    context (its clock and database): what it printed and its exit code."""
    from egypay.commands import run_command as run

    return run(h.egypay, line, h.db_context())


def run_command(e: Egypay, line: str, ctx: Ctx) -> CommandResult:
    """Run the command line names among e's commands with ctx."""
    from egypay.commands import run_command as run

    return run(e, line, ctx)
