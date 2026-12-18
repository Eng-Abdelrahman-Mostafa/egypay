<?php

declare(strict_types=1);

namespace Egypay\Gateway;

/** The answer a provider expects to a webhook it delivered. */
final class WebhookAck
{
    public function __construct(
        public int $status = 200,
        public string $contentType = 'application/json',
        public string $body = '{"received":true}',
    ) {}
}
