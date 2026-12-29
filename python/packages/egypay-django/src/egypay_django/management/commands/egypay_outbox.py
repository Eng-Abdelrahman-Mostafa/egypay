"""`manage.py egypay_outbox`: egypay's `egypay:outbox` command."""

from egypay_django.management.base import EgypayCommand


class Command(EgypayCommand):
    egypay_command = "egypay:outbox"
    repeatable = True
