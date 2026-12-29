"""`manage.py egypay_routing_simulate`: egypay's `egypay:routing:simulate` command."""

from egypay_django.management.base import EgypayCommand


class Command(EgypayCommand):
    egypay_command = "egypay:routing:simulate"
    repeatable = False
