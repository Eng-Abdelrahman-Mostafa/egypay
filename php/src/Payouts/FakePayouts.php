<?php

declare(strict_types=1);

namespace Egypay\Payouts;

use Egypay\Config\DriverConfig;
use Throwable;

/** An in-memory payout driver for tests. */
final class FakePayouts implements PayoutGateway
{
    /** @var list<array{0: string, 1: PayoutRequest}> */
    private array $sent = [];

    /** @var array<string, PayoutStatus> */
    private array $statuses = [];

    private ?Throwable $failNext = null;

    /** Make the next call fail with `$error`. */
    public function failNext(Throwable $error): void
    {
        $this->failNext = $error;
    }

    /** Make status checks for `$reference` report `$status`. */
    public function setStatus(string $reference, PayoutStatus $status): void
    {
        $this->statuses[$reference] = $status;
    }

    /** @return list<array{0: string, 1: PayoutRequest}> the payouts sent, as (reference, request) */
    public function sent(): array
    {
        return $this->sent;
    }

    public function name(): string
    {
        return 'fake';
    }

    public function send(DriverConfig $config, string $reference, PayoutRequest $request): PayoutResult
    {
        $this->takeFailure();
        $this->sent[] = [$reference, clone $request];
        $status = $this->statuses[$reference] ?? PayoutStatus::Pending;

        return new PayoutResult($status, "fake_payout_{$reference}", ['status' => $status->value]);
    }

    public function status(DriverConfig $config, string $reference, ?string $providerReference): PayoutResult
    {
        $this->takeFailure();

        return new PayoutResult($this->statuses[$reference] ?? PayoutStatus::Pending);
    }

    private function takeFailure(): void
    {
        if ($this->failNext !== null) {
            $error = $this->failNext;
            $this->failNext = null;
            throw $error;
        }
    }
}
