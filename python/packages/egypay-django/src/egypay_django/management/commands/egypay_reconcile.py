"""`manage.py egypay_reconcile`: egypay's `egypay:reconcile` command."""

from egypay_django.management.base import EgypayCommand


class Command(EgypayCommand):
    egypay_command = "egypay:reconcile"
    repeatable = True
