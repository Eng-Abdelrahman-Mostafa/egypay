<?php

declare(strict_types=1);

namespace Egypay\Drivers\PayPal;

use Egypay\Exceptions\EgypayException;
use Egypay\Gateway\IncomingRequest;

/** The parts of a PayPal webhook signature, from its headers. */
final class PayPalTransmission
{
    /** The headers a PayPal webhook carries. */
    public const HEADERS = [
        'paypal-transmission-id',
        'paypal-transmission-time',
        'paypal-transmission-sig',
        'paypal-cert-url',
        'paypal-auth-algo',
    ];

    public function __construct(
        public readonly string $id,
        public readonly string $time,
        public readonly string $signature,
        public readonly string $certUrl,
        public readonly string $algorithm,
    ) {}

    /**
     * The headers of `$request`.
     *
     * @throws EgypayException missing_signature when one is missing or empty
     */
    public static function fromRequest(string $driver, IncomingRequest $request): self
    {
        $values = [];
        foreach (self::HEADERS as $name) {
            $value = trim($request->headerValue($name) ?? '');
            if ($value === '') {
                throw EgypayException::missingSignature($driver);
            }
            $values[] = $value;
        }

        return new self(...$values);
    }
}
