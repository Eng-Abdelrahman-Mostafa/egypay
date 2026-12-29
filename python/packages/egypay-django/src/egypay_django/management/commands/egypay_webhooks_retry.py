"""`manage.py egypay_webhooks_retry`: egypay's `egypay:webhooks:retry` command."""

from egypay_django.management.base import EgypayCommand


class Command(EgypayCommand):
    egypay_command = "egypay:webhooks:retry"
    repeatable = True
