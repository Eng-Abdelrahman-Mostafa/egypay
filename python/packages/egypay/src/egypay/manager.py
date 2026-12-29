"""The gateway manager: the configuration, the drivers, the credentials resolver, circuit
breakers, the event dispatcher and (optionally) the database egypay's tables live in."""

from __future__ import annotations

import re
from collections.abc import Callable
from typing import TYPE_CHECKING, Any, Protocol, TypeVar

from egypay.circuit import Breaker
from egypay.db.context import in_transaction as any_transaction
from egypay.db.context import outside_transaction
from egypay.drivers import built_in_drivers
from egypay.drivers.fake import FakeGateway, new_fake
from egypay.fees import Schedule, new_schedule
from egypay.fx import Rates, RateSource, new_rates
from egypay.gateway.checkout import Checkout, CheckoutRequest, validate_checkout_request
from egypay.gateway.config import DriverConfig, missing_keys
from egypay.gateway.ctx import Ctx, background, with_database
from egypay.gateway.errors import (
    err_circuit_open,
    err_framework,
    err_invalid_request,
    err_not_configured,
    err_unavailable,
    err_unknown_driver,
)
from egypay.gateway.gateway import (
    Capabilities,
    CardToken,
    Gateway,
    IncomingRequest,
    Inquiry,
    OperationResult,
    PaymentRef,
    RefundRequest,
    ReturnOutcome,
    WebhookAck,
    WebhookEvent,
    verify_webhook,
)
from egypay.gateway.keys import HttpKeyStore, KeyStore
from egypay.gateway.money import Money, money_decimal, money_string
from egypay.gateway.scope import CENTRAL_OWNER, Owner
from egypay.settings.crypt import Crypt, crypt_from_env

if TYPE_CHECKING:
    from egypay.cards import ExtrasState
    from egypay.commands import Command
    from egypay.config import Config
    from egypay.db.database import Database
    from egypay.egypay_settings import Settings
    from egypay.events import EgypayEvent, EventDispatcher
    from egypay.payments import Payments
    from egypay.payouts import PayoutGateway
    from egypay.routes import HttpRequest, HttpResponse
    from egypay.routing_state import AdminGate, RoutingState
    from egypay.rules_sources import RulesSource
    from egypay.scope import CredentialsResolver, TenantResolver
    from egypay.settings.credentials import Provider as SettingsProvider
    from egypay.webhook import JobDispatcher

T = TypeVar("T")


class Logger(Protocol):
    """Where egypay writes what it logs."""

    def debug(self, message: str, attrs: dict[str, Any] | None = None) -> None: ...
    def info(self, message: str, attrs: dict[str, Any] | None = None) -> None: ...
    def warn(self, message: str, attrs: dict[str, Any] | None = None) -> None: ...
    def error(self, message: str, attrs: dict[str, Any] | None = None) -> None: ...


class _NoopLogger:
    """A logger that discards everything."""

    def debug(self, message: str, attrs: dict[str, Any] | None = None) -> None:
        pass

    def info(self, message: str, attrs: dict[str, Any] | None = None) -> None:
        pass

    def warn(self, message: str, attrs: dict[str, Any] | None = None) -> None:
        pass

    def error(self, message: str, attrs: dict[str, Any] | None = None) -> None:
        pass


NOOP_LOGGER: Logger = _NoopLogger()
"""A logger that discards everything (the default)."""


class Egypay:
    """The gateway manager. Build payments with :meth:`Egypay.payments`."""

    routing: RoutingState
    """The routed checkout's state: fees, rates, rule sources, settings providers (internal)."""
    extras: ExtrasState | None
    """The application encrypter and the payout drivers (internal)."""

    def __init__(self, config: Config | None = None) -> None:
        """A manager for config with every built-in driver (the default config when omitted)."""
        from egypay import config as _config
        from egypay import routing_state as _routing_state
        from egypay import scope as _scope

        if config is None:
            config = _config.default_config()
        self._config: Config = config
        self._gateways: dict[str, Gateway] = {}
        self._fakes: dict[str, Gateway] = {}
        self._resolver: CredentialsResolver = _scope.ConfigCredentials()
        self._keys: KeyStore = HttpKeyStore()
        self._events: EventDispatcher | None = None
        self._conn: Database | None = None
        self._tenants: TenantResolver | None = None
        self._queue: JobDispatcher | None = None
        self._logger: Logger = NOOP_LOGGER
        for g in built_in_drivers():
            self._gateways[g.name()] = g
        self._circuits = Breaker(config.routing.circuit_threshold, config.routing.circuit_cooldown * 1000)
        self.routing = _routing_state.RoutingState(config)
        self.extras = None

    def config(self) -> Config:
        """The configuration (do not change it after the manager is in use)."""
        return self._config

    def circuits(self) -> Breaker:
        """The per-(owner, gateway) circuit breakers."""
        return self._circuits

    def set_database(self, db: Database | None) -> Egypay:
        """Run egypay's queries on db (a transaction already running on it is joined)."""
        self._conn = db
        return self

    def database(self) -> Database | None:
        """The database set with set_database (None when none)."""
        return self._conn

    def set_events(self, events: EventDispatcher | None) -> Egypay:
        """Where egypay's events are dispatched (None: nowhere)."""
        self._events = events
        return self

    def set_tenancy(self, tenants: TenantResolver | None) -> Egypay:
        """Enable tenants: URLs carry the tenant, and (unless resolve_credentials_with chose
        otherwise) each tenant's credentials come from its egypay data (no fallback to the
        central account)."""
        from egypay import scope as _scope

        self._tenants = tenants
        if isinstance(self._resolver, _scope.ConfigCredentials) and tenants is not None:
            self._resolver = _scope.TenantCredentials(tenants)
        return self

    def tenancy(self) -> TenantResolver | None:
        """The tenant resolver (None without tenancy)."""
        return self._tenants

    def set_queue(self, queue: JobDispatcher | None) -> Egypay:
        """How queued webhook processing is dispatched; without one it runs during the request."""
        self._queue = queue
        return self

    def queue(self) -> JobDispatcher | None:
        """The queue (None when none; internal)."""
        return self._queue

    def set_logger(self, logger: Logger | None) -> Egypay:
        """The logger (a no-op logger when unset)."""
        self._logger = logger if logger is not None else NOOP_LOGGER
        return self

    def log(self) -> Logger:
        """The logger (internal)."""
        return self._logger

    def set_key_store(self, keys: KeyStore) -> Egypay:
        """Where drivers that verify with fetched public keys read them."""
        self._keys = keys
        return self

    def resolve_credentials_with(self, resolver: CredentialsResolver) -> Egypay:
        """How each owner's gateway configs are resolved."""
        self._resolver = resolver
        return self

    def extend(self, g: Gateway) -> Egypay:
        """Add (or replace) a driver under its own name."""
        return self.extend_as(g.name(), g)

    def extend_as(self, name: str, g: Gateway) -> Egypay:
        """Add (or replace) a driver under name."""
        self._gateways[name] = g
        return self

    def fake(self, name: str) -> FakeGateway:
        """Make the gateway named name use a fresh fake driver (whatever driver its config names)
        and return it, so a test can script the provider."""
        g = new_fake()
        self._fakes[name] = g
        return g

    def has(self, name: str) -> bool:
        """Whether a driver is named name."""
        return name in self._gateways

    def names(self) -> list[str]:
        """The drivers' names, sorted."""
        return sorted(self._gateways)

    def gateway(self, name: str) -> Gateway:
        """The driver named name."""
        g = self._gateways.get(name)
        if g is None:
            raise err_unknown_driver(name)
        return g

    def bind(self, ctx: Ctx = background) -> Ctx:
        """ctx bound to egypay's database (as it is when no database was set)."""
        if self._conn is None:
            return ctx
        return with_database(ctx, self._conn)

    def dispatch(self, event: EgypayEvent, ctx: Ctx = background) -> None:
        """Send an event to the dispatcher (nothing without one), outside any transaction."""
        events = self._events
        if events is None:
            return

        def send() -> None:
            events.dispatch(event, ctx)

        outside_transaction(send)

    def dispatch_logged(self, ctx: Ctx, event: EgypayEvent) -> None:
        """Send an event, logging a listener's error (internal)."""
        try:
            self.dispatch(event, ctx)
        except Exception as error:
            self._logger.error("an egypay event listener failed", {"error": str(error)})

    def payments(self) -> Payments:
        """The payment service on the current owner's records."""
        from egypay import payments as _payments

        return _payments.Payments(self)

    def driver(self, name: str, ctx: Ctx = background) -> Driver:
        """Gateway name of the owner ctx stands for."""
        from egypay import scope as _scope

        return self.driver_for(_scope.current_owner(ctx), name, ctx)

    def driver_for(self, owner: Owner, name: str, ctx: Ctx = background) -> Driver:
        """Gateway name with owner's credentials."""
        # Bound to egypay's database, so a resolver reading a settings table finds its connection.
        config = self._resolver.resolve(self.bind(ctx), owner, name, self._config)
        if config.name == "":
            config.name = name
        if config.driver == "":
            config.driver = config.name
        g = self._fakes.get(name)
        if g is None:
            g = self._gateways.get(config.driver)
            if g is None:
                g = self._gateways.get(name)
            if g is None:
                raise err_unknown_driver(config.driver)
        return Driver(g, config, owner, self._circuits, self._keys)

    def default_driver_name(self, ctx: Ctx = background) -> str:
        """The gateway a call without one uses: the tenant's own default (its egypay data's
        "default") inside a tenant, else the configured default."""
        from egypay import scope as _scope

        tenant = _scope.current_tenant(ctx)
        if tenant is not None and self._tenants is not None:
            try:
                data = self._tenants.tenant(ctx, tenant)
                name = data.get("default") if isinstance(data, dict) else None
                if isinstance(name, str) and name != "":
                    return name
            except Exception:
                pass  # the configured default
        return self._config.default

    def driver_with(self, config: DriverConfig) -> Driver:
        """A driver for an explicit config (no owner, no circuit)."""
        return Driver(self.gateway(config.driver), config, CENTRAL_OWNER, None, self._keys)

    # Routes and commands (routes.py, commands.py).

    def serve(self, request: HttpRequest, ctx: Ctx = background) -> HttpResponse:
        """Serve one request to egypay's routes (paths under /{prefix}/)."""
        from egypay import routes as _routes

        return _routes.serve(self, request, self.bind(ctx))

    def commands(self) -> list[Command]:
        """egypay's console commands."""
        from egypay import commands as _commands

        return _commands.commands(self)

    # Storage (storage.py).

    def storage_database(self, owner: Owner, ctx: Ctx = background) -> Database | None:
        """The database owner's rows live in under the configured storage (None: the caller's ctx
        decides)."""
        from egypay import storage as _storage

        return _storage.storage_database(self, ctx, owner)

    def storage(self, ctx: Ctx, owner: Owner) -> Ctx:
        """ctx bound to the database owner's rows live in (internal)."""
        from egypay import storage as _storage

        return _storage.storage(self, ctx, owner)

    # Routing state (routing_state.py).

    def fees(self) -> Schedule:
        """The fee schedule (gateway costs, commissions, customer surcharges)."""
        return self.routing.fees

    def set_fees(self, schedule: Schedule | None) -> Egypay:
        """Replace the fee schedule."""
        self.routing.fees = schedule if schedule is not None else new_schedule()
        return self

    def rates(self) -> Rates:
        """The exchange-rate source (static rates from EGYPAY_FX_RATES unless replaced)."""
        return self.routing.rates

    def set_rates(self, source: RateSource | None) -> Egypay:
        """Replace the exchange-rate source."""
        self.routing.rates = new_rates(source)
        return self

    def set_rules_sources(self, *sources: RulesSource) -> Egypay:
        """Replace where routing rules come from, in order."""
        self.routing.sources = list(sources)
        self.routing.explicit = True
        return self

    def rules_sources(self) -> list[RulesSource]:
        """Where routing rules come from."""
        from egypay import routing_state as _routing_state

        return _routing_state.rules_sources(self)

    def set_routing_admin_gate(self, gate: AdminGate | None) -> Egypay:
        """Install the gate of the routing admin routes (without one they answer 403)."""
        self.routing.gate = gate
        return self

    def routing_admin_gate(self) -> AdminGate | None:
        """The routing admin gate (internal)."""
        return self.routing.gate

    def with_owner_settings(self, ctx: Ctx, owner: Owner, driver: Driver) -> Driver:
        """Apply owner's egypay settings (per-gateway availability options) to a driver
        (internal)."""
        s = self.owner_settings(owner, ctx)
        if s is None:
            return driver
        config = driver.config().clone()
        s.apply(config)
        return driver.with_config(config)

    # Settings (egypay_settings.py).

    def set_settings_providers(self, *providers: SettingsProvider) -> Egypay:
        """Where per-owner settings come from, in order: a later provider wins over an earlier
        one."""
        self.routing.settings = list(providers)
        return self

    def settings_providers(self) -> list[SettingsProvider]:
        """The registered settings providers (with tenancy and none registered: each tenant's
        data)."""
        from egypay import egypay_settings as _egypay_settings

        return _egypay_settings.settings_providers(self)

    def owner_settings(self, owner: Owner, ctx: Ctx = background) -> Settings | None:
        """Owner's egypay settings, None when no settings provider is registered."""
        from egypay import egypay_settings as _egypay_settings

        return _egypay_settings.owner_settings(self, ctx, owner)

    # Extras (cards.py, payouts.py).

    def extras_state(self) -> ExtrasState:
        """The extras state, created on first use (internal)."""
        from egypay import cards as _cards

        if self.extras is None:
            self.extras = _cards.new_extras()
        return self.extras

    def set_encrypter(self, crypt: Crypt | None) -> Egypay:
        """The encrypter of saved card tokens and payout destinations (None: APP_KEY from the
        environment)."""
        self.extras_state().crypt = crypt
        return self

    def encrypter(self) -> Crypt:
        """The application encrypter: the one set with set_encrypter, else APP_KEY from the
        environment."""
        crypt = self.extras_state().crypt
        return crypt if crypt is not None else crypt_from_env()

    def extend_payouts(self, g: PayoutGateway) -> Egypay:
        """Add (or replace) a payout driver under its name."""
        self.extras_state().payouts[g.name()] = g
        return self

    def payout_gateway(self, driver: str) -> PayoutGateway:
        """The payout driver named driver."""
        g = self.extras_state().payouts.get(driver)
        if g is None:
            raise err_unknown_driver(driver)
        return g


def new_egypay(config: Config | None = None) -> Egypay:
    """A manager for config."""
    return Egypay(config)


_DIGITS = re.compile(r"[0-9]+")


class Driver:
    """A gateway with one owner's resolved config. Every provider call goes through it: it
    refuses to call a provider inside a database transaction and keeps the circuit breaker."""

    def __init__(
        self,
        gateway_impl: Gateway,
        driver_config: DriverConfig,
        owner: Owner,
        breaker: Breaker | None,
        keys: KeyStore,
    ) -> None:
        self.gateway_impl = gateway_impl
        self.driver_config = driver_config
        self.owner = owner
        self.breaker = breaker
        self.keys = keys

    def with_config(self, config: DriverConfig) -> Driver:
        """The same driver with another config."""
        return Driver(self.gateway_impl, config, self.owner, self.breaker, self.keys)

    def name(self) -> str:
        """The gateway's name."""
        return self.driver_config.name

    def config(self) -> DriverConfig:
        """The resolved config."""
        return self.driver_config

    def gateway(self) -> Gateway:
        """The driver implementation."""
        return self.gateway_impl

    def capabilities(self) -> Capabilities:
        """The driver's capabilities."""
        return self.gateway_impl.capabilities()

    def circuit_closed(self, ctx: Ctx = background) -> bool:
        """Whether the gateway's circuit lets calls through."""
        return self.breaker is None or self.breaker.is_closed(ctx, self.owner, self.driver_config.name)

    def _record(self, ctx: Ctx, error: object) -> None:
        if self.breaker is not None:
            self.breaker.record(ctx, self.owner, self.driver_config.name, error)

    def _outside(self) -> None:
        """Refuse provider calls inside a database transaction: a slow provider would hold the
        transaction's locks, and a rolled back transaction would forget what the provider did."""
        if any_transaction():
            raise err_framework(
                f"egypay refused to call provider `{self.driver_config.name}` inside a database transaction"
            )

    def outside(self) -> None:
        """Refuse a provider call made inside a database transaction (payouts; internal)."""
        self._outside()

    def _recorded(self, ctx: Ctx, call: Callable[[], T]) -> T:
        try:
            result = call()
        except Exception as error:
            self._record(ctx, error)
            raise
        self._record(ctx, None)
        return result

    def checkout(self, request: CheckoutRequest, ctx: Ctx = background) -> Checkout:
        """Start a payment with the provider."""
        validate_checkout_request(request)
        self._outside()
        if not self.circuit_closed(ctx):
            raise err_circuit_open(self.driver_config.name)
        return self._recorded(ctx, lambda: self.gateway_impl.checkout(ctx, self.driver_config, request))

    def charge_saved(self, request: CheckoutRequest, card: CardToken, ctx: Ctx = background) -> Checkout:
        """Charge a saved card."""
        validate_checkout_request(request)
        self._outside()
        if not self.circuit_closed(ctx):
            raise err_circuit_open(self.driver_config.name)
        return self._recorded(
            ctx, lambda: self.gateway_impl.charge_saved(ctx, self.driver_config, request, card)
        )

    def complete(self, payment: PaymentRef, ctx: Ctx = background) -> Inquiry:
        """Ask the provider to complete a payment that needs it."""
        self._outside()
        return self.gateway_impl.complete(ctx, self.driver_config, payment)

    def inquire(self, payment: PaymentRef, ctx: Ctx = background) -> Inquiry:
        """Ask the provider for a payment's state."""
        self._outside()
        return self._recorded(ctx, lambda: self.gateway_impl.inquire(ctx, self.driver_config, payment))

    def refund(self, payment: PaymentRef, request: RefundRequest, ctx: Ctx = background) -> OperationResult:
        """Refund (part of) a payment."""
        if request.amount.minor <= 0 or request.amount.currency != payment.amount.currency:
            raise err_invalid_request(
                f"cannot refund {money_string(request.amount)} of a {money_string(payment.amount)} payment"
            )
        self._outside()
        return self.gateway_impl.refund(ctx, self.driver_config, payment, request)

    def void(self, payment: PaymentRef, ctx: Ctx = background) -> OperationResult:
        """Void a payment."""
        self._outside()
        return self.gateway_impl.void(ctx, self.driver_config, payment)

    def capture(self, payment: PaymentRef, amount: Money, ctx: Ctx = background) -> OperationResult:
        """Capture an authorized payment."""
        self._outside()
        return self.gateway_impl.capture(ctx, self.driver_config, payment, amount)

    def cancel(self, payment: PaymentRef, ctx: Ctx = background) -> OperationResult:
        """Cancel an open payment."""
        self._outside()
        return self.gateway_impl.cancel(ctx, self.driver_config, payment)

    def verify_webhook(self, request: IncomingRequest, ctx: Ctx = background) -> WebhookEvent:
        """Verify a webhook's signature and parse it."""
        return verify_webhook(ctx, self.gateway_impl, self.driver_config, request, self.keys)

    def claims_webhook(self, request: IncomingRequest) -> bool:
        """Whether the request looks like this provider's webhook."""
        return self.gateway_impl.claims_webhook(request)

    def webhook_tolerance(self, global_: int) -> int:
        """The replay window in seconds: the gateway's webhook_tolerance option, else global_
        when set, else the driver's own."""
        v = self.driver_config.get("webhook_tolerance")
        if v is not None and _DIGITS.fullmatch(v):
            return int(v)
        if global_ > 0:
            return global_
        return int(self.gateway_impl.webhook_tolerance())

    def verify_return(self, request: IncomingRequest, ctx: Ctx = background) -> ReturnOutcome:
        """Verify a return redirect."""
        return self.gateway_impl.verify_return(ctx, self.driver_config, request)

    def webhook_ack(self) -> WebhookAck:
        """What the provider expects back from a webhook."""
        return self.gateway_impl.webhook_ack()


def availability(d: Driver, amount: Money, methods: list[str], check_limits: bool) -> None:
    """Check that a gateway may take a checkout: enabled, configured, offering the methods,
    taking the currency, within its limits."""
    config = d.config()

    def unavailable(reason: str) -> Exception:
        return err_unavailable(config.name, reason)

    if not config.is_enabled():
        raise unavailable("disabled")
    missing = missing_keys(d.gateway().config_keys(), config)
    if len(missing) > 0:
        raise err_not_configured(config.name, ", ".join(missing))
    caps = d.capabilities()
    allowed = config.methods() or []
    for method in methods:
        if method == "other":
            continue
        if len(caps.methods) > 0 and method not in caps.methods:
            raise unavailable("does not offer " + method)
        if len(allowed) > 0 and method not in allowed:
            raise unavailable(method + " is not enabled")
    code = amount.currency
    currencies = config.currencies() or []
    if len(currencies) > 0 and code not in currencies:
        raise unavailable("does not take " + code)
    if caps.currencies.currencies is not None and code not in caps.currencies.currencies:
        raise unavailable("does not take " + code)
    provider_min = caps.currencies.minimums.get(code)
    if provider_min is not None and amount.minor < provider_min:
        raise unavailable(
            "below the provider's minimum of "
            + money_decimal(Money(minor=provider_min, currency=amount.currency))
        )
    if not check_limits:
        return
    min_ = config.min_minor()
    if min_ is not None and amount.minor < min_:
        raise unavailable(
            "below the minimum of " + money_decimal(Money(minor=min_, currency=amount.currency))
        )
    max_ = config.max_minor()
    if max_ is not None and amount.minor > max_:
        raise unavailable(
            "above the maximum of " + money_decimal(Money(minor=max_, currency=amount.currency))
        )


__all__ = ["NOOP_LOGGER", "Driver", "Egypay", "Logger", "availability", "new_egypay"]
