<?php

declare(strict_types=1);

namespace Egypay\Webhooks;

/** What the pipeline did with a webhook. */
final class WebhookOutcome
{
    public const PROCESSED = 'processed';

    public const AMOUNT_MISMATCH = 'amount_mismatch';

    public const QUEUED = 'queued';

    public const DUPLICATE = 'duplicate';

    public const IGNORED = 'ignored';

    public const REJECTED = 'rejected';

    public const FAILED = 'failed';

    /** @param  string|null  $detail  the payment reference (processed, mismatch) or the reason (ignored, rejected, failed) */
    private function __construct(public readonly string $kind, public readonly ?string $detail = null) {}

    public static function processed(string $reference): self
    {
        return new self(self::PROCESSED, $reference);
    }

    public static function amountMismatch(string $reference): self
    {
        return new self(self::AMOUNT_MISMATCH, $reference);
    }

    public static function queued(): self
    {
        return new self(self::QUEUED);
    }

    public static function duplicate(): self
    {
        return new self(self::DUPLICATE);
    }

    public static function ignored(string $reason): self
    {
        return new self(self::IGNORED, $reason);
    }

    public static function rejected(string $reason): self
    {
        return new self(self::REJECTED, $reason);
    }

    public static function failed(string $message): self
    {
        return new self(self::FAILED, $message);
    }

    public function is(string $kind): bool
    {
        return $this->kind === $kind;
    }
}
