<?php

declare(strict_types=1);

namespace Egypay\Drivers;

use Egypay\Exceptions\EgypayException;
use Egypay\Gateway\Gateway;

/** The built-in drivers. */
final class Drivers
{
    /** @var array<string, class-string<Gateway>> */
    public const BUILT_IN = [
        'fake' => FakeGateway::class,
        'paymob' => Paymob::class,
        'paymob_legacy' => PaymobLegacy::class,
        'fawry' => Fawry::class,
        'kashier' => Kashier::class,
        'geidea' => Geidea::class,
        'paysky' => PaySky::class,
        'opay' => OPay::class,
        'fawaterak' => Fawaterak::class,
        'paytabs' => PayTabs::class,
        'xpay' => XPay::class,
        'myfatoorah' => MyFatoorah::class,
        'stripe' => Stripe::class,
        'paypal' => PayPal::class,
    ];

    /** @return array<string, Gateway> every built-in driver that is available, by name */
    public static function builtIn(): array
    {
        $out = [];
        foreach (self::BUILT_IN as $name => $class) {
            if (class_exists($class)) {
                $out[$name] = new $class;
            }
        }

        return $out;
    }

    public static function make(string $name): Gateway
    {
        $class = self::BUILT_IN[$name] ?? null;
        if ($class === null || ! class_exists($class)) {
            throw EgypayException::unknownDriver($name);
        }

        return new $class;
    }
}
