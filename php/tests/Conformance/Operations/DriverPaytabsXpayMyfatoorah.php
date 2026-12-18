<?php

declare(strict_types=1);

use Egypay\Drivers\MyFatoorah;
use Egypay\Drivers\PayTabs;
use Egypay\Drivers\XPay;
use Egypay\Exceptions\EgypayException;
use Egypay\Gateway\PaymentRef;
use Egypay\Money\Money;
use Egypay\Signature\Signature;
use Egypay\Tests\Conformance\Encode;

/*
 * signature.{paytabs,xpay,myfatoorah} and status_map.{paytabs,xpay,myfatoorah}: each case names a
 * public function in `input.function`; the outputs are compared key for key.
 */

$string = function (array $input, string $key): string {
    if (! is_string($input[$key] ?? null)) {
        throw new InvalidArgumentException("`input.{$key}` must be a string");
    }

    return $input[$key];
};

$run = function (callable $produce): array {
    try {
        return $produce();
    } catch (EgypayException $error) {
        return ['error' => $error->code()];
    }
};

return [
    'signature.paytabs' => fn (array $input) => $run(function () use ($input, $string) {
        switch ($input['function']) {
            case 'return_string':
                $fields = [];
                foreach ((array) $input['fields'] as $name => $value) {
                    if (! is_string($value)) {
                        throw new InvalidArgumentException("`input.fields.{$name}` must be a string");
                    }
                    $fields[(string) $name] = $value;
                }
                $message = PayTabs::returnString($fields);
                $out = [];
                if (is_string($input['key'] ?? null)) {
                    $out['signature'] = Signature::hmacSha256Hex($input['key'], $message);
                }
                $out['message'] = $message;

                return $out;
            case 'ipn':
                return ['signature' => Signature::hmacSha256Hex($string($input, 'key'), Encode::bytes($input['body']))];
            default:
                throw new InvalidArgumentException("signature.paytabs: no function `{$input['function']}`");
        }
    }),
    'signature.xpay' => fn (array $input) => $run(function () use ($input, $string) {
        switch ($input['function']) {
            case 'signature_header':
                return ['header' => XPay::signatureHeader($string($input, 'secret'), Encode::int($string($input, 'timestamp')), Encode::bytes($input['body']))];
            case 'signed_payload':
                return ['payload' => XPay::signedPayload($string($input, 'timestamp'), Encode::bytes($input['body']))];
            case 'parse_signature_header':
                $parsed = XPay::parseSignatureHeader($string($input, 'header'));

                return ['parsed' => $parsed === null ? null : ['timestamp' => $parsed[0], 'v1' => $parsed[1]]];
            default:
                throw new InvalidArgumentException("signature.xpay: no function `{$input['function']}`");
        }
    }),
    'signature.myfatoorah' => fn (array $input) => $run(function () use ($input) {
        if ($input['function'] !== 'webhook_signature') {
            throw new InvalidArgumentException("signature.myfatoorah: no function `{$input['function']}`");
        }
        if (! is_int($input['code'] ?? null)) {
            throw new InvalidArgumentException('`input.code` must be an integer');
        }
        $out = ['message' => MyFatoorah::webhookSignatureString($input['code'], $input['data'] ?? null)];
        if (is_string($input['key'] ?? null)) {
            $out['signature'] = MyFatoorah::webhookSignature($input['key'], $input['code'], $input['data'] ?? null);
        }

        return $out;
    }),
    'status_map.paytabs' => fn (array $input) => $run(function () use ($input, $string) {
        if ($input['function'] !== 'status_of') {
            throw new InvalidArgumentException("status_map.paytabs: no function `{$input['function']}`");
        }

        return ['status' => PayTabs::statusOf($string($input, 'response_status'), $string($input, 'tran_type'))->value];
    }),
    'status_map.xpay' => fn (array $input) => $run(function () use ($input, $string) {
        if ($input['function'] !== 'session_status') {
            throw new InvalidArgumentException("status_map.xpay: no function `{$input['function']}`");
        }

        return ['status' => XPay::sessionStatus($string($input, 'status'), $string($input, 'payment_status'))->value];
    }),
    'status_map.myfatoorah' => fn (array $input) => $run(function () use ($input, $string) {
        if ($input['function'] !== 'invoice_inquiry') {
            throw new InvalidArgumentException("status_map.myfatoorah: no function `{$input['function']}`");
        }
        $payment = new PaymentRef($string($input, 'reference'), Money::fromArray((array) $input['amount']));
        if (is_string($input['provider_reference'] ?? null)) {
            $payment->providerReference = $input['provider_reference'];
        }
        $inquiry = MyFatoorah::invoiceInquiry('myfatoorah', $input['invoice'] ?? null, $payment);

        return ['status' => $inquiry->status->value, 'raw' => $inquiry->rawStatus];
    }),
];
