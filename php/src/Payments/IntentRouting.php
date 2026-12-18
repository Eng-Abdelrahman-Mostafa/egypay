<?php

declare(strict_types=1);

namespace Egypay\Payments;

use Egypay\Checkout\CheckoutRequest;
use Egypay\Exceptions\EgypayException;
use Egypay\Money\Money;
use Egypay\Payments;
use Egypay\PaymentStatus;
use Egypay\Routing\GatewayOption;
use Egypay\Routing\Route;
use Egypay\Routing\RoutingContext;
use Egypay\Routing\Selection;
use Egypay\Store\Intents;
use Egypay\Store\PaymentIntent;
use Egypay\Store\PaymentTransaction;
use Egypay\Store\Store;
use Egypay\Tenancy\Owner;
use Egypay\Tenancy\TenancyBridge;
use Illuminate\Support\Facades\Log;
use Throwable;

/**
 * Payment intents and the three ways to collect one: a routed checkout (the route's gateways in
 * order, failing over only when the provider certainly holds nothing), the picker ({@see options()}
 * then {@see execute()}), and the two-step payment page built on the same calls. Every attempt is
 * a payment of its own; the first paid attempt pays the intent.
 *
 * With routing rules for the owner, {@see RulesRouting} decides instead; without any, this is
 * exactly the 0.2 routing.
 */
final class IntentRouting
{
    public function __construct(private readonly Payments $payments) {}

    /** The idempotency fingerprint of an intent: its amount and currency. */
    public static function fingerprint(CheckoutRequest $request): string
    {
        return hash('sha256', "intent|{$request->amount->minor}|{$request->amount->currency->code}");
    }

    /** Create an intent for `$request`, or return the one its idempotency key already made. */
    public function open(Owner $owner, CheckoutRequest $request): PaymentIntent
    {
        $request->validate();
        $tenant = $owner->key;
        $fingerprint = self::fingerprint($request);
        $key = $request->idempotencyKey;
        if ($key !== null) {
            $existing = $this->payments->inStorage($owner, fn () => Intents::findByKey($tenant, $key));
            if ($existing !== null) {
                if ($existing->fingerprint !== $fingerprint) {
                    throw EgypayException::idempotencyConflict($key);
                }

                return $existing;
            }
        }
        $beneficiary = '';
        if ($request->onBehalfOf !== null) {
            if (! $owner->isCentral() || $request->onBehalfOf === '') {
                throw EgypayException::invalidRequest('only the central application collects on behalf of a tenant');
            }
            TenancyBridge::ensureTenant($request->onBehalfOf);
            $beneficiary = $request->onBehalfOf;
        }
        $reference = 'pi_'.substr(CheckoutRequest::newReference(), 4);
        $template = clone $request;
        $template->reference = '';
        $template->idempotencyKey = null;
        $intent = $this->payments->inStorage($owner, fn () => Intents::insert(
            tenantId: $tenant,
            reference: $reference,
            idempotencyKey: $key,
            fingerprint: $fingerprint,
            amount: $request->amount,
            description: $request->description,
            customer: $request->customer->toArray(),
            items: array_map(fn ($item) => $item->toArray(), $request->items),
            metadata: $request->metadata,
            template: $template->toArray(),
            beneficiaryId: $beneficiary,
        ));
        if ($intent !== null) {
            return $intent;
        }
        // Lost a race on the idempotency key.
        $key ??= '';

        return $this->payments->inStorage($owner, fn () => Intents::findByKey($tenant, $key))
            ?? throw EgypayException::idempotencyConflict($key);
    }

    /** An intent of this scope by reference. */
    public function find(string $reference): ?PaymentIntent
    {
        $owner = $this->payments->owner();

        return $this->payments->inStorage($owner, fn () => Intents::find($owner->key, $reference));
    }

    public function findOrFail(string $reference): PaymentIntent
    {
        return $this->find($reference) ?? throw EgypayException::notFound($reference);
    }

    /** @return list<PaymentTransaction> the attempts of an intent, oldest first */
    public function attempts(string $reference): array
    {
        $intent = $this->findOrFail($reference);

        return $this->payments->inStorage($this->payments->owner(), fn () => Intents::attempts($intent->id));
    }

    /** Cancel an open intent: no new attempts start; attempts already started still settle. */
    public function cancel(string $reference): PaymentIntent
    {
        $intent = $this->findOrFail($reference);
        $this->payments->inStorage($this->payments->owner(), fn () => Store::transaction(function () use ($intent): void {
            $current = Intents::lock($intent->id);
            if ($current->status === 'paid') {
                throw EgypayException::invalidState($current->reference, 'paid', 'cancelled');
            }
            Intents::update($intent->id, ['status' => 'cancelled']);
        }));

        return $this->findOrFail($reference);
    }

    /** The checkout request every attempt of `$intent` starts from, with a fresh reference. */
    public static function template(PaymentIntent $intent): CheckoutRequest
    {
        $value = $intent->template ?? [];
        $value['amount'] = $intent->amount->toArray();
        try {
            $request = CheckoutRequest::fromArray($value);
        } catch (Throwable $error) {
            throw EgypayException::config("intent {$intent->reference}: {$error->getMessage()}");
        }
        $request->reference = CheckoutRequest::newReference();
        $request->idempotencyKey = null;
        $request->amount = $intent->amount;

        return $request;
    }

    public static function requireOpen(PaymentIntent $intent): void
    {
        if (! $intent->isOpen()) {
            throw EgypayException::invalidState($intent->reference, $intent->status, 'paid again');
        }
    }

    /**
     * An attempt of `$intent` still open that can be shown again (same gateway and method, a page
     * or code the customer can still use). An open attempt without a page is being created, or
     * its outcome is unknown: no other attempt starts until reconciliation settles it.
     */
    public function reusable(Owner $owner, PaymentIntent $intent, ?string $gateway, ?string $method): ?StartedPayment
    {
        $attempts = $this->payments->inStorage($owner, fn () => Intents::attempts($intent->id));
        $open = fn (PaymentTransaction $attempt) => $attempt->status === PaymentStatus::Pending || $attempt->status === PaymentStatus::RequiresAction;
        foreach ($attempts as $attempt) {
            if ($open($attempt) && $attempt->action === null) {
                throw EgypayException::invalidState(
                    $attempt->reference,
                    $attempt->lastError !== null ? "awaiting the provider's confirmation" : 'being created',
                    "followed by another attempt of {$intent->reference}",
                );
            }
        }
        foreach (array_reverse($attempts) as $attempt) {
            if (! $open($attempt) || $attempt->action === null) {
                continue;
            }
            if ($gateway !== null && $attempt->provider !== $gateway) {
                continue;
            }
            if ($method !== null && ($attempt->method?->kind() ?? 'default') !== $method) {
                continue;
            }

            return self::withIntent(Payments::startedFrom($attempt, $attempt->action, true), $intent);
        }

        return null;
    }

    /**
     * Collect `$request` through the gateways of `$route` (default: the owner's `route` setting,
     * else `EGYPAY_ROUTE`, else the default gateway), primary first; the scope's routing rules
     * decide instead when there is no explicit route and it has any.
     */
    public function checkoutRouted(CheckoutRequest $request, ?Route $route = null, ?RoutingContext $context = null): StartedPayment
    {
        $owner = $this->payments->owner();
        $intent = $this->open($owner, $request);
        self::requireOpen($intent);
        $reused = $this->reusable($owner, $intent, null, null);
        if ($reused !== null) {
            return $reused;
        }
        // An explicit route is 0.2 routing; without one, the scope's rules decide when it has any.
        if ($route === null || $route->isEmpty()) {
            $started = (new RulesRouting($this->payments))->checkout($owner, $intent, $request, $context);
            if ($started !== null) {
                return $started;
            }
            $route = $this->defaultRoute($owner);
        }
        $template = self::template($intent);
        $template->methods = $request->methods;
        $skipped = [];
        $last = null;
        foreach ($route->gateways() as $gateway) {
            $attempt = clone $template;
            $attempt->reference = CheckoutRequest::newReference();
            try {
                $started = $this->payments->start($owner, $gateway, $attempt, $intent->id);
            } catch (EgypayException $error) {
                if (! $error->allowsFailover()) {
                    throw $error;
                }
                $skipped[] = $this->skipped($gateway, $error, $attempt->reference);
                $last = $error;

                continue;
            }

            return self::withIntent($started, $intent, $skipped);
        }

        throw $last ?? EgypayException::unavailable('route', 'the route names no gateway');
    }

    /** The route without rules: the owner's `route` setting, else `EGYPAY_ROUTE`, else the default. */
    public function defaultRoute(Owner $owner): Route
    {
        $settings = $this->payments->settings($owner);
        if ($settings !== null) {
            return $settings->route();
        }
        $config = $this->payments->egypay()->config();

        return $config->route === [] ? Route::primary($config->default) : new Route($config->route);
    }

    /**
     * A gateway routing moved past, logged, with the attempt's reference when one was stored.
     *
     * @return array{gateway: string, reason: string, reference: ?string}
     */
    public function skipped(string $gateway, EgypayException $error, string $reference): array
    {
        Log::warning('egypay routed past a gateway', ['gateway' => $gateway, 'error' => $error->getMessage()]);
        $stored = $this->payments->find($reference) !== null;

        return ['gateway' => $gateway, 'reason' => $error->getMessage(), 'reference' => $stored ? $reference : null];
    }

    /**
     * Every gateway × method that could take the intent now, for a picker: the owner's route plus
     * every configured gateway with credentials for the owner, each method it offers and is
     * enabled for, with label, logo, surcharge, fees and limits. Disabled, out-of-range or
     * circuit-open rows are listed unavailable with the reason; gateways without credentials are
     * left out.
     *
     * @return list<GatewayOption>
     */
    public function options(string $reference): array
    {
        $intent = $this->findOrFail($reference);
        $owner = $this->payments->owner();
        $byRules = (new RulesRouting($this->payments))->options($owner, $intent);
        if ($byRules !== null) {
            return $byRules;
        }
        $settings = $this->payments->settings($owner);
        $config = $this->payments->egypay()->config();
        $names = $settings !== null ? $settings->route()->gateways() : $config->route;
        foreach (self::configuredNames($this->payments) as $name) {
            if (! in_array($name, $names, true)) {
                $names[] = $name;
            }
        }
        $fees = $this->payments->egypay()->fees();
        $currency = $intent->amount->currency;
        $options = [];
        foreach ($names as $name) {
            try {
                $driver = $this->payments->driverFor($owner, $name);
            } catch (EgypayException) {
                continue;
            }
            $driverConfig = $driver->config();
            // A gateway without this owner's credentials isn't an option at all.
            if ($driver->gateway()->configKeys()->missing($driverConfig) !== []) {
                continue;
            }
            $allowed = $driverConfig->methods();
            $isAllowed = fn (string $kind) => $allowed === [] || in_array($kind, $allowed, true);
            // A provider that lists its own methods (with its own charges) for this amount is
            // asked; when it can't answer, the static method list stands.
            $listed = [];
            if ($driver->circuitClosed()) {
                try {
                    $listed = $driver->gateway()->providerMethods($driverConfig, $intent->amount);
                } catch (Throwable $error) {
                    Log::warning('egypay provider method list failed', ['gateway' => $name, 'error' => $error->getMessage()]);
                }
            }
            $rows = [];
            if ($listed === []) {
                foreach ($driver->capabilities()->methods as $method) {
                    if ($isAllowed($method)) {
                        $rows[] = [$method, null];
                    }
                }
            } else {
                foreach ($listed as $entry) {
                    if ($isAllowed($entry->method->kind())) {
                        $rows[] = [$entry->method->kind(), $entry];
                    }
                }
            }
            foreach ($rows as [$method, $entry]) {
                $surcharge = $fees->surchargeFor($name, $intent->amount, $method);
                $total = new Money($intent->amount->minor + $surcharge->minor, $currency);
                $reason = null;
                try {
                    Availability::check($driver, $total, [$method]);
                    if (! $driver->circuitClosed()) {
                        throw EgypayException::circuitOpen($name);
                    }
                } catch (EgypayException $error) {
                    $reason = $error->getMessage();
                }
                $available = $reason === null && $intent->isOpen();
                if ($reason === null && ! $intent->isOpen()) {
                    $reason = "the intent is {$intent->status}";
                }
                $providerCharge = $entry !== null && $entry->total->currency->equals($currency)
                    ? new Money(max(0, $entry->total->minor - $intent->amount->minor), $currency)
                    : null;
                $min = $driverConfig->minMinor();
                $max = $driverConfig->maxMinor();
                $options[] = new GatewayOption(
                    gateway: $name,
                    driver: $driverConfig->driver,
                    label: $driverConfig->label(),
                    logo: $driverConfig->logo(),
                    method: $method,
                    total: $total,
                    surcharge: $surcharge,
                    fees: $fees->quote($name, $total, $method, false),
                    min: $min === null ? null : new Money($min, $currency),
                    max: $max === null ? null : new Money($max, $currency),
                    available: $available,
                    reason: $reason,
                    providerMethod: $entry?->method,
                    providerCharge: $providerCharge,
                    providerLabel: $entry?->label,
                );
            }
        }

        return $options;
    }

    /**
     * Run the customer's choice for the intent: an attempt on the chosen gateway and method (with
     * the gateway's surcharge added). The same gateway and method again returns the open attempt.
     * No failover: the customer chose this gateway.
     */
    public function execute(string $reference, Selection $selection): StartedPayment
    {
        $intent = $this->findOrFail($reference);
        self::requireOpen($intent);
        $owner = $this->payments->owner();
        $reused = $this->reusable($owner, $intent, $selection->gateway, $selection->methodKind());
        if ($reused !== null) {
            return $reused;
        }
        $request = self::template($intent);
        if ($selection->method !== null) {
            $request->methods = [$selection->method];
        }
        foreach ($selection->options as $key => $value) {
            $request->options[$key] = $value;
        }
        $chosen = $selection->method?->kind();
        $byRules = (new RulesRouting($this->payments))->execute($owner, $intent, clone $request, $selection->gateway, $chosen);
        if ($byRules !== null) {
            return $byRules;
        }
        $extra = $this->payments->egypay()->fees()->surchargeFor($selection->gateway, $intent->amount, $chosen);
        if ($extra->minor > 0) {
            $request->amount = new Money($intent->amount->minor + $extra->minor, $intent->amount->currency);
            $request->metadata['egypay_surcharge_minor'] = $extra->minor;
        }

        return self::withIntent($this->payments->start($owner, $selection->gateway, $request, $intent->id), $intent);
    }

    /**
     * The gateway names of the configuration, sorted.
     *
     * @return list<string>
     */
    public static function configuredNames(Payments $payments): array
    {
        $names = array_map('strval', array_keys($payments->egypay()->config()->drivers));
        sort($names, SORT_STRING);

        return $names;
    }

    /**
     * `$started` with its intent and the gateways skipped before it.
     *
     * @param  list<array<string, mixed>>  $skipped
     */
    public static function withIntent(StartedPayment $started, PaymentIntent $intent, array $skipped = []): StartedPayment
    {
        return new StartedPayment($started->payment, $started->checkout, $started->replayed, $intent, $skipped);
    }
}
