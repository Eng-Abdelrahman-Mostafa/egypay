<?php

declare(strict_types=1);

namespace Egypay\Gateway;

final class Dispute
{
    public function __construct(public string $id, public string $state, public ?string $reason = null) {}

    /** @return array<string, ?string> */
    public function toArray(): array
    {
        return ['id' => $this->id, 'state' => $this->state, 'reason' => $this->reason];
    }

    /** @param  array<string, mixed>  $value */
    public static function fromArray(array $value): self
    {
        return new self((string) $value['id'], (string) $value['state'], isset($value['reason']) ? (string) $value['reason'] : null);
    }
}
