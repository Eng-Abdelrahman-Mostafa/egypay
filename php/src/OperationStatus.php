<?php

declare(strict_types=1);

namespace Egypay;

/** The outcome of a refund, void, capture or cancel at the provider. */
enum OperationStatus: string
{
    case Succeeded = 'succeeded';
    case Pending = 'pending';
    case Failed = 'failed';
}
