<?php

declare(strict_types=1);

namespace Egypay\Events;

use Egypay\Gateway\WebhookEvent;

/** A webhook passed verification and was stored (before processing); `duplicate` for a replay or retry. */
final class WebhookReceived
{
    public function __construct(
        public readonly string $provider,
        public readonly string $tenantId,
        public readonly WebhookEvent $event,
        public readonly bool $duplicate,
    ) {}
}
