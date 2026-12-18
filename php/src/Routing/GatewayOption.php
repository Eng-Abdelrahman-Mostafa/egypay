<?php

declare(strict_types=1);

namespace Egypay\Routing;

use Egypay\Fees\FeeBreakdown;
use Egypay\Money\Money;
use Egypay\PaymentMethod;

/** One row of a payment-method picker: a gateway and a method it can take for an intent. */
final class GatewayOption
{
    /**
     * @param  Money  $total  what the customer pays through it (the intent's amount plus any surcharge)
     * @param  PaymentMethod|null  $providerMethod  the method as the provider lists it, when it lists its own
     * @param  Money|null  $providerCharge  what the provider itself charges on top of `total`
     * @param  Money|null  $baseAmount  for an option in another currency: the intent amount it collects
     * @param  Role|null  $role  `route` or `picker_only`, when routing rules decided
     */
    public function __construct(
        public string $gateway,
        public string $driver,
        public string $label,
        public string $logo,
        public string $method,
        public Money $total,
        public Money $surcharge,
        public FeeBreakdown $fees,
        public ?Money $min = null,
        public ?Money $max = null,
        public bool $available = false,
        public ?string $reason = null,
        public ?PaymentMethod $providerMethod = null,
        public ?Money $providerCharge = null,
        public ?string $providerLabel = null,
        public ?Money $baseAmount = null,
        public ?FxRate $rate = null,
        public ?Role $role = null,
    ) {}

    /** @return array<string, mixed> the JSON a frontend reads */
    public function toArray(): array
    {
        $out = [
            'gateway' => $this->gateway,
            'driver' => $this->driver,
            'label' => $this->label,
            'logo' => $this->logo,
            'method' => $this->method,
            'total' => $this->total->toArray(),
            'surcharge' => $this->surcharge->toArray(),
            'fees' => $this->fees->toArray(),
            'min' => $this->min?->toArray(),
            'max' => $this->max?->toArray(),
            'available' => $this->available,
            'reason' => $this->reason,
            'provider_method' => $this->providerMethod?->toArray(),
            'provider_charge' => $this->providerCharge?->toArray(),
            'provider_label' => $this->providerLabel,
        ];
        if ($this->baseAmount !== null) {
            $out['base_amount'] = $this->baseAmount->toArray();
        }
        if ($this->rate !== null) {
            $out['rate'] = $this->rate->toArray();
        }
        if ($this->role !== null) {
            $out['role'] = $this->role->value;
        }

        return $out;
    }
}
