<?php

declare(strict_types=1);

namespace Egypay\Payments;

/** The result of `Payments::reconcile`. */
final class ReconcileReport
{
    /** @param  list<array{0: string, 1: string}>  $failed  (reference, error) of failed inquiries */
    public function __construct(public int $checked = 0, public int $changed = 0, public array $failed = []) {}
}
