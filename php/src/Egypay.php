<?php

declare(strict_types=1);

namespace Egypay;

use Closure;
use Egypay\Circuit\CircuitBreaker;
use Egypay\Config\DriverConfig;
use Egypay\Config\EgypayConfig;
use Egypay\Credentials\CallbackCredentials;
use Egypay\Credentials\ConfigCredentials;
use Egypay\Credentials\CredentialsResolver;
use Egypay\Credentials\TenantCredentials;
use Egypay\Drivers\Drivers;
use Egypay\Exceptions\EgypayException;
use Egypay\Gateway\Gateway;
use Egypay\Gateway\HttpKeyStore;
use Egypay\Gateway\KeyStore;
use Egypay\Payouts\FakePayouts;
use Egypay\Payouts\PayoutGateway;
use Egypay\Tenancy\Owner;
use Egypay\Tenancy\Scope;
use Egypay\Tenancy\TenancyBridge;
use Stancl\Tenancy\Tenancy;

/**
 * The payment manager: gateways by name, the default gateway from config, custom drivers with
 * {@see extend()}, fakes for tests with {@see fake()}, and credentials from a
 * {@see CredentialsResolver}. The service provider binds one as a singleton (facade
 * `Egypay\Facades\Egypay`).
 */
class Egypay
{
    /** The version of the egypay specification this package implements. */
    public const SPEC_VERSION = '1.0.1';

    /** This package's version. */
    public const VERSION = '0.2.1';

    /** @var array<string, Gateway|Closure(): Gateway> */
    private array $gateways = [];

    /** @var array<string, Gateway> */
    private array $fakes = [];

    /** @var array<string, PayoutGateway> payout drivers by name */
    private array $payouts = [];

    private CredentialsResolver $resolver;

    private KeyStore $keys;

    private CircuitBreaker $circuits;

    public function __construct(private readonly EgypayConfig $config)
    {
        $this->circuits = new CircuitBreaker($config->circuitThreshold, $config->circuitCooldown);
        foreach (Drivers::BUILT_IN as $name => $class) {
            $this->gateways[$name] = static fn (): Gateway => new $class;
        }
        $this->resolver = new ConfigCredentials;
        $this->keys = new HttpKeyStore;
    }

    /** A manager reading the credentials of tenants from their data when stancl/tenancy is installed. */
    public static function fromConfig(EgypayConfig $config): self
    {
        $egypay = new self($config);
        if (class_exists(Tenancy::class)) {
            $egypay->resolveCredentialsWith(new TenantCredentials);
        }

        return $egypay;
    }

    public function config(): EgypayConfig
    {
        return $this->config;
    }

    /** Register a driver under `$name` (an instance or a factory), replacing one of that name. */
    public function extend(string $name, Gateway|Closure $gateway): static
    {
        $this->gateways[$name] = $gateway;

        return $this;
    }

    /**
     * Replace the driver used by gateway `$name` with a fake (the built-in fake driver unless one
     * is given) and return it, for scripting and assertions. Each gateway faked gets its own fake.
     */
    public function fake(string $name, ?Gateway $fake = null): Gateway
    {
        if ($fake === null) {
            $class = Drivers::BUILT_IN['fake'];
            if (! class_exists($class)) {
                throw EgypayException::unknownDriver('fake');
            }
            $fake = new $class;
        }

        return $this->fakes[$name] = $fake;
    }

    /** The fake standing in for gateway `$name`, if any. */
    public function faked(string $name): ?Gateway
    {
        return $this->fakes[$name] ?? null;
    }

    /** Use `$resolver` (or a closure `fn (Owner, string, EgypayConfig): DriverConfig`) for credentials. */
    public function resolveCredentialsWith(CredentialsResolver|Closure $resolver): static
    {
        $this->resolver = $resolver instanceof Closure ? new CallbackCredentials($resolver) : $resolver;

        return $this;
    }

    public function credentials(): CredentialsResolver
    {
        return $this->resolver;
    }

    /** Replace the store drivers fetch webhook verification keys from (PayPal certificates). */
    public function setKeyStore(KeyStore $keys): static
    {
        $this->keys = $keys;

        return $this;
    }

    /** The circuit breaker shared by every driver of this manager. */
    public function circuits(): CircuitBreaker
    {
        return $this->circuits;
    }

    /** Replace the circuit breaker (a shared cache-backed store, a different threshold). */
    public function setCircuits(CircuitBreaker $circuits): static
    {
        $this->circuits = $circuits;

        return $this;
    }

    public function keyStore(): KeyStore
    {
        return $this->keys;
    }

    /** Register a payout driver under its {@see PayoutGateway::name()}, replacing one of that name. */
    public function extendPayouts(PayoutGateway $gateway): static
    {
        $this->payouts[$gateway->name()] = $gateway;

        return $this;
    }

    /** The payout driver registered under `$name` (the built-in fake unless replaced). */
    public function payoutGateway(string $name): PayoutGateway
    {
        if ($name === 'fake' && ! isset($this->payouts[$name])) {
            $this->payouts[$name] = new FakePayouts;
        }

        return $this->payouts[$name] ?? throw EgypayException::unknownDriver($name);
    }

    /** Whether a driver is registered under `$name`. */
    public function has(string $name): bool
    {
        if (! isset($this->gateways[$name])) {
            return false;
        }
        $class = Drivers::BUILT_IN[$name] ?? null;

        return ! ($this->gateways[$name] instanceof Closure && $class !== null && ! class_exists($class));
    }

    /** @return list<string> the registered driver names */
    public function names(): array
    {
        return array_values(array_filter(array_keys($this->gateways), fn (string $name) => $this->has($name)));
    }

    /** The driver registered under `$name` (a driver name, not a gateway config name). */
    public function gateway(string $name): Gateway
    {
        $gateway = $this->gateways[$name] ?? null;
        if ($gateway instanceof Closure) {
            $class = Drivers::BUILT_IN[$name] ?? null;
            if ($class !== null && ! class_exists($class)) {
                throw EgypayException::unknownDriver($name);
            }
            $gateway = $this->gateways[$name] = $gateway();
        }
        if (! $gateway instanceof Gateway) {
            throw EgypayException::unknownDriver($name);
        }

        return $gateway;
    }

    /** The driver for gateway `$name` with the current owner's credentials. */
    public function driver(string $name): Driver
    {
        return $this->driverFor(Owner::current(), $name);
    }

    /** The driver for gateway `$name` with `$owner`'s credentials. */
    public function driverFor(Owner $owner, string $name): Driver
    {
        $config = $this->resolver->resolve($owner, $name, $this->config);
        if ($config->name === '') {
            $config->name = $name;
        }
        if ($config->driver === '') {
            $config->driver = $config->name;
        }
        $gateway = $this->fakes[$name] ?? null;
        if ($gateway === null) {
            try {
                $gateway = $this->gateway($config->driver);
            } catch (EgypayException $error) {
                $gateway = $this->gateway($name);
            }
        }

        return new Driver($gateway, $config, $owner->key, $this->keys, $this->circuits);
    }

    /** The default gateway (`EGYPAY_DEFAULT`; inside a tenant, its `egypay.default` first). */
    public function defaultDriver(): Driver
    {
        return $this->driver($this->defaultName());
    }

    public function defaultName(): string
    {
        return TenancyBridge::available() ? TenantCredentials::defaultDriverName($this->config) : $this->config->default;
    }

    /** A driver with an explicit config, bypassing the resolver. */
    public function driverWith(DriverConfig $config): Driver
    {
        return new Driver($this->gateway($config->driver), $config, '', $this->keys);
    }

    // -----------------------------------------------------------------------------------------
    // Routing inputs: fees and surcharges, exchange rates, rule sources and the admin gate

    private ?Fees\FeeSchedule $fees = null;

    private ?Fx\Rates $rates = null;

    private ?Routing\RuleSources $rules = null;

    /** @var (Closure(Routing\Admin\AdminRequest): ?string)|null */
    private ?Closure $routingAdminGate = null;

    /** The fee schedule: gateway costs, commission and surcharges (empty by default). */
    public function fees(): Fees\FeeSchedule
    {
        return $this->fees ??= Fees\FeeSchedule::new();
    }

    public function setFees(Fees\FeeSchedule $fees): static
    {
        $this->fees = $fees;

        return $this;
    }

    /** The exchange-rate source (none by default; `EGYPAY_FX_RATES` sets static rates). */
    public function rates(): Fx\Rates
    {
        return $this->rates ??= Routing\RoutingDefaults::rates($this->config);
    }

    public function setRates(Fx\Rates $rates): static
    {
        $this->rates = $rates;

        return $this;
    }

    /** Where routing rules come from (configured rules, the settings, the rules table). */
    public function rulesSources(): Routing\RuleSources
    {
        return $this->rules ??= Routing\RoutingDefaults::rules($this->config);
    }

    public function setRulesSources(Routing\RuleSources $sources): static
    {
        $this->rules = $sources;

        return $this;
    }

    /**
     * Who may use the routing admin routes: `$gate` answers the actor's name (stored as
     * `updated_by`) or null to refuse. Without a gate every admin request is refused.
     *
     * @param  Closure(Routing\Admin\AdminRequest): ?string  $gate
     */
    public function setRoutingAdminGate(Closure $gate): static
    {
        $this->routingAdminGate = $gate;

        return $this;
    }

    /** @return (Closure(Routing\Admin\AdminRequest): ?string)|null */
    public function routingAdminGate(): ?Closure
    {
        return $this->routingAdminGate;
    }

    /** Stored payments over this manager, in `$scope` (the current one by default). */
    public function payments(?Scope $scope = null): Payments
    {
        return new Payments($this, $scope ?? Scope::current());
    }
}
