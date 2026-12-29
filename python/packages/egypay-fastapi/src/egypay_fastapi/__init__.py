"""FastAPI integration for egypay: an APIRouter for webhooks, returns, the status lookup, the
routing admin routes and a health route; dependencies for the manager and the payment service; a
lifespan helper running the outbox worker; and the manager built from the application's settings
plus the EGYPAY_* environment."""

from egypay_fastapi.dependencies import get_egypay, get_payments
from egypay_fastapi.factory import (
    DATABASE_URL_VARIABLES,
    SettingValue,
    create_egypay,
    owns_database,
    settings_env,
)
from egypay_fastapi.lifespan import Lifespan, egypay_lifespan, migrate_egypay
from egypay_fastapi.routes import (
    ANY_METHODS,
    AdminDependency,
    deny_admin,
    egypay_router,
    to_http_request,
    to_response,
)
from egypay_fastapi.worker import OutboxWorker, WorkerRun

__version__ = "0.1.0"

__all__ = [
    "ANY_METHODS",
    "DATABASE_URL_VARIABLES",
    "AdminDependency",
    "Lifespan",
    "OutboxWorker",
    "SettingValue",
    "WorkerRun",
    "__version__",
    "create_egypay",
    "deny_admin",
    "egypay_lifespan",
    "egypay_router",
    "get_egypay",
    "get_payments",
    "migrate_egypay",
    "owns_database",
    "settings_env",
    "to_http_request",
    "to_response",
]
