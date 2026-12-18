<?php

declare(strict_types=1);

namespace Egypay\Webhooks;

use Illuminate\Http\Response;

/** The HTTP answer to a webhook, and what was done with it. */
final class WebhookResponse
{
    public function __construct(
        public readonly int $status,
        public readonly string $contentType,
        public readonly string $body,
        public readonly WebhookOutcome $outcome,
    ) {}

    public function toResponse(): Response
    {
        return new Response($this->body, $this->status, ['Content-Type' => $this->contentType, 'Cache-Control' => 'no-store']);
    }
}
