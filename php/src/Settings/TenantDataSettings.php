<?php

declare(strict_types=1);

namespace Egypay\Settings;

use ArrayObject;
use Egypay\Exceptions\EgypayException;
use Egypay\Tenancy\Owner;
use Egypay\Tenancy\TenancyBridge;
use stdClass;

/**
 * Setting values from the tenant's own record: the object under `data.<group>` (`data.egypay`,
 * stancl/tenancy's data column). Central lookups, an unknown tenant and an application without
 * stancl/tenancy get nothing.
 */
final class TenantDataSettings implements SettingsProvider
{
    public static function new(): self
    {
        return new self;
    }

    public function load(Owner $owner, string $group): array
    {
        $tenant = $owner->tenantId();
        if ($tenant === null || ! TenancyBridge::available()) {
            return [];
        }
        try {
            $data = TenancyBridge::tenantData($tenant, $group);
        } catch (EgypayException $error) {
            if ($error->errorCode === 'not_found') {
                return [];
            }
            throw $error;
        }
        if ($data instanceof ArrayObject) {
            $data = $data->getArrayCopy();
        } elseif ($data instanceof stdClass) {
            $data = (array) $data;
        }
        if (! is_array($data) || ($data !== [] && array_is_list($data))) {
            return [];
        }
        $values = [];
        foreach ($data as $name => $value) {
            $values[(string) $name] = SettingValue::new($value);
        }
        ksort($values, SORT_STRING);

        return $values;
    }

    public function name(): string
    {
        return 'tenant_data';
    }
}
