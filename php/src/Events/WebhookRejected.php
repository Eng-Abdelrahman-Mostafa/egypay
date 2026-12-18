<?php

declare(strict_types=1);

namespace Egypay\Events;

/** A webhook was rejected (unknown driver, missing credentials, missing or bad signature, stale), with the HTTP status answered. */
final class WebhookRejected
{
    public function __construct(
        public readonly string $provider,
        public readonly string $tenantId,
        public readonly string $reason,
        public readonly int $status,
    ) {}
}
