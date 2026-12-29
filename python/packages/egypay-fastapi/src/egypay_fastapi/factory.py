"""Building the egypay manager of a FastAPI application: the application's settings plus the
EGYPAY_* environment (the environment wins) and a database."""

from __future__ import annotations

import weakref
from collections.abc import Callable, Mapping, Sequence
from typing import TYPE_CHECKING, TypeAlias

from egypay.config import Env, chain_env, map_env, os_env
from egypay.db.database import Database
from egypay.package import Package, PackageOptions

if TYPE_CHECKING:
    from egypay.events import EventDispatcher
    from egypay.manager import Egypay, Logger
    from egypay.scope import TenantResolver
    from egypay.webhook import JobDispatcher

__all__ = ["DATABASE_URL_VARIABLES", "SettingValue", "create_egypay", "owns_database", "settings_env"]

SettingValue: TypeAlias = str | int | float | bool | Sequence[str] | None
"""A settings value: text, a number, a boolean (``true``/``false``) or a list (comma-joined)."""

DATABASE_URL_VARIABLES = ("EGYPAY_DATABASE_URL", "DATABASE_URL")
"""Where the database URL is read from (environment first, then the settings), in order."""

_owned: weakref.WeakSet[Database] = weakref.WeakSet()


def _text(value: SettingValue) -> str | None:
    if value is None:
        return None
    if isinstance(value, bool):
        return "true" if value else "false"
    if isinstance(value, str):
        return value
    if isinstance(value, int | float):
        return str(value)
    return ",".join(str(item) for item in value)


def settings_env(settings: Mapping[str, SettingValue] | None = None, env: Env | None = os_env) -> Env:
    """The EGYPAY_* variables of settings under env (default: the process environment): a
    variable set in env wins over the settings' value. ``env=None`` reads the settings only."""
    variables = {key: _text(value) for key, value in (settings or {}).items()}
    mapped = map_env(variables)
    return mapped if env is None else chain_env(env, mapped)


def owns_database(database: Database) -> bool:
    """Whether create_egypay opened database from a URL (egypay_lifespan closes it on shutdown)."""
    return database in _owned


def create_egypay(
    settings: Mapping[str, SettingValue] | None = None,
    *,
    database_url: str | None = None,
    database: Database | None = None,
    env: Env | None = os_env,
    migrate: bool = False,
    tenancy: TenantResolver | None = None,
    events: EventDispatcher | None = None,
    queue: JobDispatcher | None = None,
    logger: Logger | None = None,
    configure: Callable[[Egypay], None] | None = None,
    without_migrations: bool = False,
) -> Egypay:
    """The egypay manager for an application.

    The configuration is read from the EGYPAY_* keys of ``settings`` with the process environment
    on top (an environment variable wins; ``env=None`` ignores the environment, any other
    ``Env`` replaces it). The database is ``database`` (owned by the application), else one opened
    from ``database_url``, else from EGYPAY_DATABASE_URL or DATABASE_URL (environment, then
    settings): ``sqlite:path``, ``mysql://…`` (the ``mysql`` extra of egypay) or ``postgres://…``
    (the ``postgres`` extra). A database opened here is closed by :func:`egypay_lifespan` on
    shutdown.

    ``migrate=True`` runs egypay's migrations now (blocking: prefer ``egypay_lifespan(...,
    migrate=True)``, which runs them at startup off the event loop). The other options are those
    of :class:`egypay.package.PackageOptions`.
    """
    variables = settings_env(settings, env)
    if database is None:
        url = database_url
        if url is None or url == "":
            url = next((v for name in DATABASE_URL_VARIABLES if (v := variables(name)) is not None), None)
        if url is not None and url != "":
            database = Database.from_url(url)
            _owned.add(database)
    package = Package(
        PackageOptions(
            env=variables,
            database=database,
            tenancy=tenancy,
            events=events,
            queue=queue,
            logger=logger,
            configure=configure,
            without_migrations=without_migrations,
        )
    )
    if migrate:
        package.migrate()
    return package.egypay
