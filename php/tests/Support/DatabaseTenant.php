<?php

declare(strict_types=1);

namespace Egypay\Tests\Support;

use Stancl\Tenancy\Contracts\TenantWithDatabase;
use Stancl\Tenancy\Database\Concerns\HasDatabase;
use Stancl\Tenancy\Database\Models\Tenant;

/** A stancl/tenancy tenant with a database of its own. */
final class DatabaseTenant extends Tenant implements TenantWithDatabase
{
    use HasDatabase;

    protected $table = 'tenants';
}
