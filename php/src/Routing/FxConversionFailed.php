<?php

declare(strict_types=1);

namespace Egypay\Routing;

use RuntimeException;

/** A conversion that could not be computed, with its shared code (`amount_too_small`, …). */
final class FxConversionFailed extends RuntimeException
{
    public function __construct(public readonly string $reason)
    {
        parent::__construct("currency conversion failed: {$reason}");
    }
}
