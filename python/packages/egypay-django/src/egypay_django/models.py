"""egypay keeps its data in its own tables (see :mod:`egypay_django.operations`), not in Django
models. The one model here has no table: it only carries the ``manage_routing`` permission the
routing admin routes need by default."""

from __future__ import annotations

from django.db import models


class EgypayPermissions(models.Model):
    """Holds egypay's permissions (no table)."""

    class Meta:
        managed = False
        default_permissions = ()
        permissions = [("manage_routing", "Can use egypay's routing admin routes")]
        verbose_name = "egypay permission"
