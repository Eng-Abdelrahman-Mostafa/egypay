<?php

declare(strict_types=1);

use Egypay\Circuit\CircuitBreaker;
use Egypay\Crypt\LaravelCrypt;
use Egypay\Crypt\PhpSerializer;
use Egypay\Exceptions\EgypayException;
use Egypay\Fees\FeeRule;
use Egypay\Fees\FeeSchedule;
use Egypay\Fx\Fx;
use Egypay\Fx\FxError;
use Egypay\Fx\Rate;
use Egypay\Fx\Rounding;
use Egypay\Money\Money;
use Egypay\Settings\CredentialMap;
use Egypay\Settings\SettingsCredentials;
use Egypay\Settings\SettingsProvider;
use Egypay\Settings\SettingValue;
use Egypay\Support\Json;
use Egypay\Tenancy\Owner;
use Egypay\Tests\Conformance\Encode;

/*
 * Extended operations: Laravel `Crypt` and PHP serialization, settings rows → credentials, fees,
 * exchange-rate conversion and the circuit breaker.
 */

/** A fee rule from the vector encoding (numbers as strings). */
$feeRule = fn (array $value): FeeRule => new FeeRule(
    isset($value['bps']) ? (int) $value['bps'] : 0,
    isset($value['fixed_minor']) ? Encode::int($value['fixed_minor']) : 0,
    isset($value['min_minor']) ? Encode::int($value['min_minor']) : null,
    isset($value['max_minor']) ? Encode::int($value['max_minor']) : null,
    isset($value['provider']) ? (string) $value['provider'] : null,
    isset($value['currency']) ? (string) $value['currency'] : null,
    isset($value['method']) ? (string) $value['method'] : null,
    isset($value['name']) ? (string) $value['name'] : null,
);

/** `{"minor", "currency"}` or the fx code `{"error": "amount_too_small"}`. */
$fx = function (callable $run): array {
    try {
        return Encode::money($run());
    } catch (EgypayException $error) {
        $code = FxError::of($error);

        return ['error' => $code !== null ? $code->code() : $error->code()];
    }
};

/** The error of a circuit step (`{code, status?, timeout?, connected?}`). */
$circuitError = function (array $value): EgypayException {
    $driver = (string) ($value['driver'] ?? 'x');
    $flag = fn (string $key) => ($value[$key] ?? false) === true;

    return match ($value['code']) {
        'http' => EgypayException::http($driver, 'unreachable', $flag('timeout'), $flag('connected')),
        'provider' => EgypayException::provider($driver, isset($value['status']) ? (int) $value['status'] : null, null, 'refused'),
        'invalid_request' => EgypayException::invalidRequest('bad'),
        'decode' => EgypayException::decode($driver, 'not JSON'),
        'circuit_open' => EgypayException::circuitOpen($driver),
        'unavailable' => EgypayException::unavailable($driver, 'off'),
        default => EgypayException::config('bad'),
    };
};

/** Settings rows held in memory, as the spatie `settings` table stores them (JSON payload text). */
$rows = function (array $input): SettingsProvider {
    $values = [];
    foreach ($input['rows'] ?? [] as $row) {
        $value = Json::decode((string) $row['payload']);
        $values[(string) ($row['owner'] ?? '')][(string) $row['group']][(string) $row['name']] = ($row['locked'] ?? false) === true
            ? SettingValue::locked($value)
            : SettingValue::new($value);
    }

    return new class($values) implements SettingsProvider
    {
        /** @param  array<string, array<string, array<string, SettingValue>>>  $values */
        public function __construct(private array $values) {}

        public function load(Owner $owner, string $group): array
        {
            return $this->values[$owner->key][$group] ?? [];
        }

        public function name(): string
        {
            return 'rows';
        }
    };
};

return [
    'crypt.decrypt' => function (array $input) {
        $crypt = LaravelCrypt::new($input['app_key']);
        try {
            $value = ($input['serialized'] ?? false) === true
                ? $crypt->decrypt($input['payload'])
                : $crypt->decryptString($input['payload']);

            return ['value' => $value];
        } catch (EgypayException $error) {
            return $error->toVector();
        }
    },
    'php.serialize' => function (array $input, mixed $objects) {
        try {
            return ['serialized' => PhpSerializer::serialize($objects->value)];
        } catch (EgypayException $error) {
            return $error->toVector();
        }
    },
    'php.unserialize' => function (array $input) {
        try {
            return ['value' => PhpSerializer::unserialize($input['serialized'])];
        } catch (EgypayException $error) {
            return $error->toVector();
        }
    },
    'settings.looks_encrypted' => fn (array $input) => ['encrypted' => SettingsCredentials::looksEncrypted($input['value'])],
    'settings.credentials' => function (array $input) use ($rows) {
        $credentials = SettingsCredentials::new($rows($input))
            ->map($input['name'], CredentialMap::fromArray($input['map']))
            ->crypt(LaravelCrypt::new($input['app_key']))
            ->inheritCentral(($input['inherit_central'] ?? false) === true);
        try {
            $config = $credentials->read(Owner::fromKey((string) ($input['owner'] ?? '')), $input['name'])->toArray();
            $config['credentials'] = Json::map($config['credentials']);
            $config['options'] = Json::map($config['options']);

            return ['result' => $config];
        } catch (EgypayException $error) {
            return $error->toVector();
        }
    },
    'fees.fee' => fn (array $input) => ['fee' => Encode::money($feeRule($input['rule'])->fee(Money::fromArray($input['amount'])))],
    'fees.quote' => function (array $input) use ($feeRule) {
        $schedule = FeeSchedule::new();
        foreach ($input['schedule']['gateway'] ?? [] as $rule) {
            $schedule = $schedule->gateway($feeRule($rule));
        }
        foreach ($input['schedule']['commission'] ?? [] as $rule) {
            $schedule = $schedule->commission($feeRule($rule));
        }
        foreach ($input['schedule']['surcharge'] ?? [] as $rule) {
            $schedule = $schedule->surcharge($feeRule($rule));
        }
        $amount = Money::fromArray($input['amount']);
        $method = isset($input['method']) ? (string) $input['method'] : null;
        $quote = $schedule->quote($input['provider'], $amount, $method, ($input['paid_from_balance'] ?? false) === true);

        return [
            'quote' => Encode::result($quote->toArray()),
            'surcharge' => Encode::money($schedule->surchargeFor($input['provider'], $amount, $method)),
        ];
    },
    'fx.convert' => fn (array $input) => $fx(fn () => Fx::convert(
        Money::fromArray($input['base']),
        Rate::fromArray($input['rate']),
        Rounding::parse($input['rounding']),
        Encode::int($input['markup_bps']),
        Encode::int($input['step']),
    )),
    'fx.refund_share' => fn (array $input) => $fx(fn () => Fx::refundShare(
        Money::fromArray($input['base_total']),
        Money::fromArray($input['presentment_total']),
        Money::fromArray($input['base_refund']),
        Money::fromArray($input['base_refunded_before']),
        Money::fromArray($input['presentment_refunded_before']),
    )),
    // `cooldown` is `zero` (the half-open state comes at once) or `long` (never during the case).
    'circuit.sequence' => function (array $input) use ($circuitError) {
        $cooldown = match ($input['cooldown']) {
            'zero' => 0,
            'long' => 3600,
        };
        $breaker = new CircuitBreaker(Encode::int($input['threshold']), $cooldown);
        $closed = [];
        foreach ($input['steps'] as $step) {
            $owner = (string) ($step['owner'] ?? '');
            match ($step['do']) {
                'record' => $breaker->record($owner, $step['gateway'], isset($step['error']) ? $circuitError($step['error']) : null),
                'check' => $closed[] = $breaker->isClosed($owner, $step['gateway']),
            };
        }

        return ['closed' => $closed];
    },
];
