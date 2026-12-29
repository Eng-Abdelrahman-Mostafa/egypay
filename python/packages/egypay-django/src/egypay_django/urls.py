"""egypay's URLconf: ``path("payments/", include("egypay_django.urls"))``.

The routes take no trailing slash (providers post to exactly the URLs egypay gives them); a
trailing slash is accepted too. URL names (namespace ``egypay``): ``webhook``, ``webhook_tenant``,
``callback``, ``callback_tenant``, ``return``, ``return_tenant``, ``status``, ``status_tenant``,
``routing``.
"""

from __future__ import annotations

from django.urls import re_path

from egypay_django import views

app_name = "egypay"

_SEGMENT = r"[^/]+"

urlpatterns = [
    re_path(rf"^webhooks/(?P<driver>{_SEGMENT})/?$", views.webhook, name="webhook"),
    re_path(
        rf"^webhooks/(?P<driver>{_SEGMENT})/(?P<tenant>{_SEGMENT})/?$", views.webhook, name="webhook_tenant"
    ),
    re_path(r"^callback/?$", views.callback, name="callback"),
    re_path(rf"^callback/(?P<tenant>{_SEGMENT})/?$", views.callback, name="callback_tenant"),
    re_path(rf"^return/(?P<driver>{_SEGMENT})/?$", views.return_view, name="return"),
    re_path(
        rf"^return/(?P<driver>{_SEGMENT})/(?P<tenant>{_SEGMENT})/?$", views.return_view, name="return_tenant"
    ),
    re_path(rf"^transactions/(?P<reference>{_SEGMENT})/?$", views.status, name="status"),
    re_path(
        rf"^transactions/(?P<reference>{_SEGMENT})/(?P<tenant>{_SEGMENT})/?$",
        views.status,
        name="status_tenant",
    ),
    re_path(r"^routing/(?P<rest>.*)$", views.routing_admin, name="routing"),
]
