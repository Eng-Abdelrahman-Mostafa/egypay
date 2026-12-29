"""`manage.py egypay_routing_export`: egypay's `egypay:routing:export` command."""

from egypay_django.management.base import EgypayCommand


class Command(EgypayCommand):
    egypay_command = "egypay:routing:export"
    repeatable = False
