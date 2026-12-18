<?php

declare(strict_types=1);

namespace Egypay\Fx;

use Closure;
use Egypay\Exceptions\EgypayException;
use Egypay\Money\Currency;
use Throwable;

/**
 * Any rate provider as a {@see RateSource}: a callable given the currency codes and the UTC day
 * (`YYYY-MM-DD`), answering with a {@see Rate}, the rate as a decimal string or number (`48.25`:
 * units of `to` per unit of `from`), an array `['rate' => …, 'per' => …, 'on' => …, 'provider' =>
 * …]`, or null when it has no rate for the pair.
 *
 * ```php
 * $egypay->setRates(new Rates(new CallbackRates(
 *     fn (string $from, string $to, string $on) => ExchangeRate::latest($from, $to, $on)?->value,
 * )));
 * ```
 *
 * Equal currencies answer the identity without calling it. An egypay error it throws passes
 * through; any other error is a `framework` error.
 */
final class CallbackRates implements RateSource
{
    /** @param  Closure(string, string, string): mixed  $callback */
    public function __construct(private readonly Closure $callback, private readonly string $provider = 'callback') {}

    /** @param  callable(string, string, string): mixed  $callback */
    public static function from(callable $callback, string $provider = 'callback'): self
    {
        return new self(Closure::fromCallable($callback), $provider);
    }

    public function rate(Currency $from, Currency $to, string $on): ?Rate
    {
        if ($from->equals($to)) {
            return Rate::identity($from);
        }
        try {
            $answer = ($this->callback)($from->code, $to->code, $on);
        } catch (EgypayException $error) {
            throw $error;
        } catch (Throwable $error) {
            throw EgypayException::framework("exchange rate {$from}→{$to}: {$error->getMessage()}", $error);
        }
        if ($answer === null || $answer instanceof Rate) {
            return $answer;
        }
        if (is_array($answer) && array_key_exists('rate', $answer)) {
            return new Rate(
                $from,
                $to,
                $this->decimal($from, $to, $answer['rate']),
                $this->decimal($from, $to, $answer['per'] ?? '1'),
                isset($answer['on']) ? $this->text($from, $to, $answer['on']) : null,
                isset($answer['provider']) ? $this->text($from, $to, $answer['provider']) : $this->provider,
            );
        }

        return new Rate($from, $to, $this->decimal($from, $to, $answer), '1', null, $this->provider);
    }

    private function decimal(Currency $from, Currency $to, mixed $value): string
    {
        if (is_int($value) || is_string($value)) {
            return (string) $value;
        }
        if (is_float($value) && is_finite($value)) {
            // The shortest text that reads back as the same number (`48.25`, not `48.24999…`).
            $text = var_export($value, true);

            return str_ends_with($text, '.0') ? substr($text, 0, -2) : $text;
        }

        throw EgypayException::framework("exchange rate {$from}→{$to}: the rate provider answered ".get_debug_type($value).', not a decimal');
    }

    private function text(Currency $from, Currency $to, mixed $value): string
    {
        if (is_string($value) || is_int($value)) {
            return (string) $value;
        }

        throw EgypayException::framework("exchange rate {$from}→{$to}: the rate provider answered ".get_debug_type($value).', not a string');
    }
}
