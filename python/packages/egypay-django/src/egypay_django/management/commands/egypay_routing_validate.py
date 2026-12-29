"""`manage.py egypay_routing_validate`: egypay's `egypay:routing:validate` command."""

from egypay_django.management.base import EgypayCommand


class Command(EgypayCommand):
    egypay_command = "egypay:routing:validate"
    repeatable = False
