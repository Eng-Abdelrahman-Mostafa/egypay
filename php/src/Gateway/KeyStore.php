<?php

declare(strict_types=1);

namespace Egypay\Gateway;

/** Where asynchronous webhook verification fetches signing keys (PayPal's certificates). */
interface KeyStore
{
    /** The bytes at `$url` (a certificate), or throw when they can't be fetched. */
    public function fetch(string $url): string;
}
