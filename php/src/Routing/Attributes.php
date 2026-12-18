<?php

declare(strict_types=1);

namespace Egypay\Routing;

/** The attribute vocabulary rules may name. */
final class Attributes
{
    /** The attributes (`metadata.<key>` aside). */
    public const ALL = [
        'customer.country', 'customer.id', 'customer.groups', 'customer.returning', 'billing.country',
        'ip.country', 'ip.anonymous', 'phone.country', 'currency', 'amount', 'methods', 'scope',
        'tenant.id', 'tenant.plan', 'tenant.type', 'channel', 'purpose', 'on_behalf_of', 'now',
    ];

    /** Known only after the provider reports them: never routing inputs. */
    public const POST_HOC = ['card.bin_country', 'payer.country'];

    /** Whether `$attribute` is in the vocabulary. */
    public static function isAttribute(string $attribute): bool
    {
        if (in_array($attribute, self::ALL, true)) {
            return true;
        }
        if (! str_starts_with($attribute, 'metadata.')) {
            return false;
        }

        return preg_match('/^[A-Za-z0-9_.-]{1,64}$/D', substr($attribute, strlen('metadata.'))) === 1;
    }

    /** Country attributes: their operands are upper-cased country codes. */
    public static function isCountry(string $attribute): bool
    {
        return in_array($attribute, ['customer.country', 'billing.country', 'ip.country', 'phone.country'], true);
    }

    /** Attributes compared lower-cased. */
    public static function isLowercase(string $attribute): bool
    {
        return in_array($attribute, ['methods', 'channel', 'purpose'], true);
    }

    /** Attributes whose actual value the trace never records. */
    public static function isRedacted(string $attribute): bool
    {
        return $attribute === 'customer.id' || str_starts_with($attribute, 'metadata.');
    }
}
