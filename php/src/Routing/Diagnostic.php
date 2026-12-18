<?php

declare(strict_types=1);

namespace Egypay\Routing;

/** A note from merging or validation (`locked_override_ignored`, `duplicate_id`, …). */
final class Diagnostic
{
    public function __construct(
        public readonly string $code,
        public readonly ?string $rule,
        public readonly string $message,
    ) {}

    /** @return array<string, string> */
    public function toArray(): array
    {
        $out = ['code' => $this->code];
        if ($this->rule !== null) {
            $out['rule'] = $this->rule;
        }
        $out['message'] = $this->message;

        return $out;
    }
}
