<?php

declare(strict_types=1);

namespace Egypay\Gateway;

/** What a browser return says (never trusted to settle: the payment is inquired). */
final class ReturnOutcome
{
    public function __construct(public ?string $reference, public ?string $providerReference, public bool $verified) {}

    /** @return array<string, mixed> */
    public function toArray(): array
    {
        return ['reference' => $this->reference, 'provider_reference' => $this->providerReference, 'verified' => $this->verified];
    }
}
