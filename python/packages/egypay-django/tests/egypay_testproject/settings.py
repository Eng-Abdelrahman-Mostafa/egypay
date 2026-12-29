"""A Django project wired to egypay for the tests: SQLite always ("default"), MySQL ("mysql") and
PostgreSQL ("postgres") when EGYPAY_TEST_MYSQL_URL / EGYPAY_TEST_POSTGRES_URL name a server. Each
run gets throwaway test databases (unique names) that the test runner drops afterwards."""

from __future__ import annotations

import os
import secrets
from typing import Any
from urllib.parse import unquote, urlsplit

from egypay.drivers.fake import TEST_SECRET

SECRET_KEY = "egypay-django-tests-only"
DEBUG = False
ALLOWED_HOSTS = ["testserver", "localhost"]
USE_TZ = True
TIME_ZONE = "UTC"
ROOT_URLCONF = "egypay_testproject.urls"
DEFAULT_AUTO_FIELD = "django.db.models.BigAutoField"

INSTALLED_APPS = [
    "django.contrib.contenttypes",
    "django.contrib.auth",
    "django.contrib.sessions",
    "egypay_django",
]

MIDDLEWARE = [
    "django.contrib.sessions.middleware.SessionMiddleware",
    "django.middleware.csrf.CsrfViewMiddleware",
    "django.contrib.auth.middleware.AuthenticationMiddleware",
]

_RUN = f"{os.getpid()}_{secrets.token_hex(3)}"


def _server(url: str, engine: str) -> dict[str, Any]:
    u = urlsplit(url)
    options: dict[str, Any] = {}
    if engine == "django.db.backends.mysql":
        options = {"charset": "utf8mb4"}  # egypay itself sets its session to UTC (MYSQL_UTC)
    return {
        "ENGINE": engine,
        "NAME": unquote(u.path.lstrip("/")) or ("mysql" if "mysql" in engine else "postgres"),
        "USER": unquote(u.username or ""),
        "PASSWORD": unquote(u.password or ""),
        "HOST": u.hostname or "127.0.0.1",
        "PORT": str(u.port or ""),
        "OPTIONS": options,
        "TEST": {"NAME": f"egypay_dj_{_RUN}"},
    }


DATABASES: dict[str, dict[str, Any]] = {
    "default": {"ENGINE": "django.db.backends.sqlite3", "NAME": ":memory:"},
}

_MYSQL = os.environ.get("EGYPAY_TEST_MYSQL_URL")
if _MYSQL:
    # Django's MySQL backend on PyMySQL (egypay's `mysql` extra) instead of mysqlclient.
    import pymysql

    pymysql.install_as_MySQLdb()
    DATABASES["mysql"] = _server(_MYSQL, "django.db.backends.mysql")

_POSTGRES = os.environ.get("EGYPAY_TEST_POSTGRES_URL")
if _POSTGRES:
    DATABASES["postgres"] = _server(_POSTGRES, "django.db.backends.postgresql")

EGYPAY: dict[str, Any] = {
    "APP_URL": "https://shop.test",
    "DEFAULT": "fake",
    "FAKE_SECRET": TEST_SECRET,
    "STATUS_ROUTE": True,
    "ROUTING_ADMIN_ROUTES": True,
    "RETURN_SUCCESS_URL": "/paid",
    "RETURN_FAILURE_URL": "/failed",
    "RETURN_PENDING_URL": "/pending",
    "DATABASE": "default",
}
