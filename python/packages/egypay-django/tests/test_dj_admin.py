"""The routing admin routes behind ADMIN_PERMISSION: anonymous and unprivileged users are refused,
permitted users get egypay's answers."""

from __future__ import annotations

from typing import Any

import pytest
from django.contrib.auth.models import Permission, User
from django.test import Client

pytestmark = pytest.mark.django_db(transaction=True, databases="__all__")

VALIDATE = "/payments/routing/validate"


def _user(name: str, *, staff: bool = False, permission: str | None = None) -> User:
    user = User.objects.create_user(name, password="secret", is_staff=staff)
    if permission is not None:
        app_label, codename = permission.split(".", 1)
        user.user_permissions.add(
            Permission.objects.get(content_type__app_label=app_label, codename=codename)
        )
    return user


def _status(client: Client, path: str = VALIDATE, body: bytes = b"", **extra: Any) -> int:
    return int(client.post(path, body, content_type="application/json", **extra).status_code)


def _client(user: User | None) -> Client:
    client = Client()
    if user is not None:
        client.force_login(user)
    return client


def test_default_permission_needs_staff_and_manage_routing(alias: str) -> None:
    assert _status(_client(None)) == 403
    assert _status(_client(_user("plain"))) == 403
    assert _status(_client(_user("staff", staff=True))) == 403
    perm_only = _user("perm-only", permission="egypay_django.manage_routing")
    assert _status(_client(perm_only)) == 403
    admin = _user("routing-admin", staff=True, permission="egypay_django.manage_routing")
    allowed = _client(admin).post(VALIDATE, b"", content_type="application/json")
    assert allowed.status_code == 200, allowed.content
    assert allowed["Content-Type"] == "application/json"
    rules = _client(admin).get("/payments/routing/rules")
    assert rules.status_code == 200
    simulate = _client(admin).post(
        "/payments/routing/simulate",
        b'{"amount": {"minor": 10000, "currency": "EGP"}}',
        content_type="application/json",
    )
    assert simulate.status_code == 200, simulate.content
    superuser = User.objects.create_superuser("root", password="secret")
    assert _status(_client(superuser)) == 200
    assert _client(admin).get(VALIDATE).status_code == 405
    assert _status(_client(admin), "/payments/routing/nothing") == 404


def test_permission_name_and_callable(alias: str, settings: Any) -> None:
    settings.EGYPAY = {**settings.EGYPAY, "ADMIN_PERMISSION": "auth.view_user"}
    assert _status(_client(_user("staff", staff=True))) == 403
    viewer = _user("viewer", permission="auth.view_user")
    assert _status(_client(viewer)) == 200

    seen: list[Any] = []

    def permission(request: Any, admin: Any) -> str | None:
        seen.append(admin)
        return "ops-bot" if request.headers.get("X-Ops-Token") == "let-me-in" else None

    settings.EGYPAY = {**settings.EGYPAY, "ADMIN_PERMISSION": permission}
    assert _status(_client(None)) == 403
    assert (
        _client(None)
        .post(VALIDATE, b"", content_type="application/json", HTTP_X_OPS_TOKEN="let-me-in")
        .status_code
        == 200
    )
    assert seen[-1].action == "validate" and seen[-1].method == "POST" and seen[-1].tenant == ""


def test_admin_routes_answer_404_while_off(alias: str, settings: Any) -> None:
    settings.EGYPAY = {**settings.EGYPAY, "ROUTING_ADMIN_ROUTES": False}
    admin = _user("routing-admin", staff=True, permission="egypay_django.manage_routing")
    assert _status(_client(admin)) == 404


def test_admin_routes_keep_csrf_protection(alias: str) -> None:
    admin = _user("routing-admin", staff=True, permission="egypay_django.manage_routing")
    client = Client(enforce_csrf_checks=True)
    client.force_login(admin)
    assert _status(client) == 403  # no CSRF token
