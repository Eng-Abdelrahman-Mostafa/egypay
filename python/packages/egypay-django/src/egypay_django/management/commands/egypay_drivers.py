"""`manage.py egypay_drivers`: egypay's `egypay:drivers` command."""

from egypay_django.management.base import EgypayCommand


class Command(EgypayCommand):
    egypay_command = "egypay:drivers"
    repeatable = False
