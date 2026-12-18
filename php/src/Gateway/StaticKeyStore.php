<?php

declare(strict_types=1);

namespace Egypay\Gateway;

use Egypay\Exceptions\EgypayException;

/**
 * Verification keys held in memory, by URL (tests, air-gapped deployments, pinned certificates).
 * The driver still checks which URL may be used before it asks the store, so no check is skipped.
 */
final class StaticKeyStore implements KeyStore
{
    /** @var array<string, string> */
    private array $keys = [];

    public function __construct(private readonly string $driver = 'paypal') {}

    /** No keys. */
    public static function new(string $driver = 'paypal'): self
    {
        return new self($driver);
    }

    /** Serve `$bytes` for `$url`. */
    public function with(string $url, string $bytes): self
    {
        $copy = clone $this;
        $copy->keys[$url] = $bytes;

        return $copy;
    }

    public function fetch(string $url): string
    {
        return $this->keys[$url] ?? throw EgypayException::http($this->driver, "no key for {$url}", false, false);
    }
}
