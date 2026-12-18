<?php

declare(strict_types=1);

namespace Egypay\Payouts;

use Egypay\Config\DriverConfig;
use Egypay\Egypay;

/** A payout provider; register yours with {@see Egypay::extendPayouts()}. */
interface PayoutGateway
{
    /** The driver name. */
    public function name(): string;

    /**
     * Send money. `$reference` is egypay's unique reference for this payout (send it as the
     * provider's merchant transfer id so a retry is recognised).
     */
    public function send(DriverConfig $config, string $reference, PayoutRequest $request): PayoutResult;

    /** Ask the provider for a payout's state. */
    public function status(DriverConfig $config, string $reference, ?string $providerReference): PayoutResult;
}
