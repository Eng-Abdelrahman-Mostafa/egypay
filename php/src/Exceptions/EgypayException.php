<?php

declare(strict_types=1);

namespace Egypay\Exceptions;

use Egypay\Operation;
use Illuminate\Database\QueryException;
use RuntimeException;
use Throwable;

/**
 * Every error egypay surfaces, with one code of the closed vocabulary (`spec/behaviour/errors.md`):
 * unknown_driver, not_configured, invalid_request, unsupported, provider, http, circuit_open,
 * unavailable, decode, missing_signature, invalid_signature, stale_callback, not_found,
 * idempotency_conflict, refund_exceeds_paid, invalid_state, config, fx, not_allowed, no_gateway,
 * framework, database.
 */
class EgypayException extends RuntimeException
{
    private const IN_DOUBT_4XX = [408, 409, 425, 429];

    /**
     * @param  array<string, mixed>  $details
     */
    final public function __construct(
        public readonly string $errorCode,
        string $message,
        public readonly array $details = [],
        ?Throwable $previous = null,
    ) {
        parent::__construct($message, 0, $previous);
    }

    public function detail(string $key): mixed
    {
        return $this->details[$key] ?? null;
    }

    public function driver(): ?string
    {
        $driver = $this->details['driver'] ?? null;

        return is_string($driver) ? $driver : null;
    }

    /** The code as the vectors spell it (`fx:<code>` for conversions). */
    public function code(): string
    {
        return $this->errorCode === 'fx' ? 'fx:'.$this->details['code'] : $this->errorCode;
    }

    public function httpStatus(): ?int
    {
        $status = $this->details['status'] ?? null;

        return is_int($status) ? $status : null;
    }

    /** The attempt certainly did not reach the provider or was certainly refused (R44). */
    public function allowsFailover(): bool
    {
        return match ($this->errorCode) {
            'unknown_driver', 'not_configured', 'unsupported', 'invalid_request', 'circuit_open', 'fx', 'unavailable' => true,
            'http' => ! ($this->details['connected'] ?? true) && ! ($this->details['timeout'] ?? false),
            'provider' => ($status = $this->httpStatus()) !== null && $status >= 400 && $status < 500 && ! in_array($status, self::IN_DOUBT_4XX, true),
            default => false,
        };
    }

    /** The provider may have acted: the attempt stays open and is inquired, never retried elsewhere. */
    public function isAmbiguous(): bool
    {
        return match ($this->errorCode) {
            'http' => ($this->details['connected'] ?? true) || ($this->details['timeout'] ?? false),
            'decode' => true,
            'provider' => ($status = $this->httpStatus()) !== null && ($status >= 500 || in_array($status, self::IN_DOUBT_4XX, true)),
            default => false,
        };
    }

    /** Counts toward the circuit breaker (R45). */
    public function isOutage(): bool
    {
        return match ($this->errorCode) {
            'http' => true,
            'provider' => ($status = $this->httpStatus()) !== null && $status >= 500,
            default => false,
        };
    }

    public function isSignatureFailure(): bool
    {
        return in_array($this->errorCode, ['missing_signature', 'invalid_signature', 'stale_callback'], true);
    }

    /** The HTTP status a webhook delivery that fails with this error is answered with. */
    public function webhookStatus(): int
    {
        return match ($this->errorCode) {
            'unknown_driver', 'not_found' => 404,
            'missing_signature', 'invalid_signature', 'stale_callback', 'not_configured' => 401,
            'invalid_request', 'decode', 'unsupported', 'unavailable' => 400,
            'circuit_open', 'http' => 503,
            'fx', 'no_gateway' => 422,
            'not_allowed' => 403,
            'idempotency_conflict', 'invalid_state' => 409,
            default => 500,
        };
    }

    /**
     * The vector encoding: `{"error": code}` plus `missing`, `operation` or `status`.
     *
     * @return array<string, mixed>
     */
    public function toVector(): array
    {
        $out = ['error' => $this->code()];
        match ($this->errorCode) {
            'not_configured' => $out['missing'] = $this->details['missing'],
            'unsupported' => $out['operation'] = $this->details['operation'],
            'provider' => $out['status'] = $this->details['status'] ?? null,
            default => null,
        };

        return $out;
    }

    // ---------------------------------------------------------------------------------------
    // Constructors

    public static function unknownDriver(string $name): static
    {
        return new static('unknown_driver', "payment driver `{$name}` is not registered", ['name' => $name]);
    }

    public static function notConfigured(string $driver, string $missing): static
    {
        return new static('not_configured', "payment driver `{$driver}` is not configured: `{$missing}` is missing", ['driver' => $driver, 'missing' => $missing]);
    }

    public static function invalidRequest(string $message): static
    {
        return new static('invalid_request', "invalid payment request: {$message}");
    }

    public static function unsupported(string $driver, Operation $operation): static
    {
        return new static('unsupported', "payment driver `{$driver}` does not support `{$operation->value}`", ['driver' => $driver, 'operation' => $operation->value]);
    }

    public static function provider(string $driver, ?int $status, ?string $code, string $message): static
    {
        $suffix = $code !== null ? " ({$code})" : '';

        return new static('provider', "payment provider `{$driver}` refused the request{$suffix}: {$message}", ['driver' => $driver, 'status' => $status, 'code' => $code]);
    }

    public static function http(string $driver, string $message, bool $timeout, bool $connected): static
    {
        return new static('http', "payment provider `{$driver}` could not be reached: {$message}", ['driver' => $driver, 'timeout' => $timeout, 'connected' => $connected]);
    }

    public static function connectionRefused(string $driver): static
    {
        return static::http($driver, 'connection refused', false, false);
    }

    public static function timedOut(string $driver): static
    {
        return static::http($driver, 'operation timed out', true, true);
    }

    public static function circuitOpen(string $driver): static
    {
        return new static('circuit_open', "payment driver `{$driver}` is temporarily unavailable (circuit open)", ['driver' => $driver]);
    }

    public static function unavailable(string $driver, string $reason): static
    {
        return new static('unavailable', "payment driver `{$driver}` is not available: {$reason}", ['driver' => $driver, 'reason' => $reason]);
    }

    public static function decode(string $driver, string $message): static
    {
        return new static('decode', "unexpected response from `{$driver}`: {$message}", ['driver' => $driver]);
    }

    public static function missingSignature(string $driver): static
    {
        return new static('missing_signature', "the `{$driver}` callback is not signed", ['driver' => $driver]);
    }

    public static function invalidSignature(string $driver): static
    {
        return new static('invalid_signature', "the `{$driver}` callback signature is invalid", ['driver' => $driver]);
    }

    public static function staleCallback(string $driver): static
    {
        return new static('stale_callback', "the `{$driver}` callback is too old or from the future", ['driver' => $driver]);
    }

    public static function notFound(string $reference): static
    {
        return new static('not_found', "payment `{$reference}` was not found", ['reference' => $reference]);
    }

    public static function idempotencyConflict(string $key): static
    {
        return new static('idempotency_conflict', "idempotency key `{$key}` was already used for a different request", ['key' => $key]);
    }

    public static function refundExceedsPaid(string $requested, string $refundable): static
    {
        return new static('refund_exceeds_paid', "cannot refund {$requested}: only {$refundable} is refundable", ['requested' => $requested, 'refundable' => $refundable]);
    }

    public static function invalidState(string $reference, string $status, string $operation): static
    {
        return new static('invalid_state', "payment `{$reference}` is {$status} and cannot be {$operation}", ['reference' => $reference, 'status' => $status, 'operation' => $operation]);
    }

    public static function config(string $message): static
    {
        return new static('config', "egypay is misconfigured: {$message}");
    }

    public static function fx(string $code): static
    {
        return new static('fx', "currency conversion failed: {$code}", ['code' => $code]);
    }

    public static function notAllowed(string $gateway, ?string $reason = null): static
    {
        $suffix = $reason !== null ? " ({$reason})" : '';

        return new static('not_allowed', "`{$gateway}` is not allowed for this payment by the routing rules{$suffix}", ['gateway' => $gateway, 'reason' => $reason]);
    }

    public static function noGateway(): static
    {
        return new static('no_gateway', 'no gateway can take this payment under the routing rules');
    }

    public static function framework(string $message, ?Throwable $previous = null): static
    {
        return new static('framework', $message, [], $previous);
    }

    public static function database(string $message, bool $retryable = false, ?Throwable $previous = null): static
    {
        return new static('database', $message, ['retryable' => $retryable], $previous);
    }

    /** Any throwable as an egypay error (database errors keep their kind). */
    public static function from(Throwable $error): self
    {
        if ($error instanceof self) {
            return $error;
        }
        if ($error instanceof QueryException || $error instanceof \PDOException) {
            $retryable = (bool) preg_match('/deadlock|serializ|lock wait|database is locked|1205|1213|40001|40P01/i', $error->getMessage());

            return static::database($error->getMessage(), $retryable, $error);
        }

        return static::framework($error->getMessage(), $error);
    }
}
