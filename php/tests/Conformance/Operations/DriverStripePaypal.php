<?php

declare(strict_types=1);

use Egypay\Config\DriverConfig;
use Egypay\Drivers\PayPal;
use Egypay\Drivers\PayPal\PayPalSignature;
use Egypay\Drivers\Stripe\StripeSignature;
use Egypay\Exceptions\EgypayException;
use Egypay\Gateway\IncomingRequest;
use Egypay\Gateway\KeyStore;
use Egypay\Tests\Conformance\Encode;
use Egypay\Tests\Support\Paths;

/*
 * signature.stripe, signature.paypal and signature.paypal_crc32: the Stripe-Signature check with
 * secrets, a clock and a tolerance; PayPal's transmission check against a test certificate
 * (served by a key store that records what was fetched); PayPal's CRC-32 of a body.
 */

$result = function (callable $verify): array {
    try {
        return ['result' => 'verified', 'value' => $verify()];
    } catch (EgypayException $error) {
        return ['result' => match ($error->errorCode) {
            'missing_signature' => 'missing_signature',
            'invalid_signature' => 'invalid_signature',
            'stale_callback' => 'stale',
            default => "unexpected error: {$error->getMessage()}",
        }, 'value' => null];
    }
};

return [
    'signature.stripe' => function (array $input) use ($result) {
        $outcome = $result(fn () => StripeSignature::verify(
            'stripe',
            is_string($input['header'] ?? null) ? $input['header'] : null,
            Encode::bytes($input['payload_base64']),
            array_values(array_map('strval', $input['secrets'])),
            (int) $input['now'],
            (int) $input['tolerance'],
        ));
        $out = ['result' => $outcome['result']];
        if ($outcome['result'] === 'verified') {
            $out['signed_at'] = (string) $outcome['value'];
        }

        return $out;
    },
    'signature.paypal' => function (array $input) use ($result) {
        $certificate = Paths::fixture((string) preg_replace('#^spec/fixtures/#', '', (string) $input['certificate']));
        $keys = new class($certificate) implements KeyStore
        {
            /** @var list<string> */
            public array $fetched = [];

            public function __construct(private string $certificate) {}

            public function fetch(string $url): string
            {
                $this->fetched[] = $url;

                return $this->certificate;
            }
        };
        $options = ['webhook_id' => (string) $input['webhook_id']];
        if (($input['accept_simulator'] ?? false) === true) {
            $options['accept_simulator'] = 'true';
        }
        $config = DriverConfig::fromArray(['name' => 'paypal', 'driver' => 'paypal', 'mode' => $input['mode'] ?? 'sandbox', 'options' => $options]);
        $body = Encode::bytes($input['body_base64']);
        $request = IncomingRequest::post($body);
        foreach ($input['headers'] as $name => $value) {
            $request->header((string) $name, (string) $value);
        }
        $outcome = $result(fn () => (new PayPal)->verifyTransmission($config, $request, $keys, (int) $input['now']));
        $out = ['result' => $outcome['result'], 'fetched' => $keys->fetched !== []];
        // The signed message, when the signature is over the configured webhook id.
        $message = PayPalSignature::signedMessage(
            (string) $input['headers']['paypal-transmission-id'],
            (string) $input['headers']['paypal-transmission-time'],
            (string) $input['webhook_id'],
            $body,
        );
        if ($outcome['result'] === 'verified' && PayPalSignature::verifyRsa($certificate, $message, (string) ($input['headers']['paypal-transmission-sig'] ?? ''))) {
            $out['message'] = $message;
        }

        return $out;
    },
    'signature.paypal_crc32' => fn (array $input) => ['crc32' => PayPalSignature::crc32(Encode::bytes($input['body']))],
];
