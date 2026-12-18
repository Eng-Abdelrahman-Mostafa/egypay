<?php

declare(strict_types=1);

namespace Egypay\Drivers\PayPal;

use Egypay\Completion;
use Egypay\Config\DriverConfig;
use Egypay\Exceptions\EgypayException;
use Egypay\Gateway\CardToken;
use Egypay\Gateway\Inquiry;
use Egypay\Gateway\PaymentRef;
use Egypay\Http\HttpClient;
use Egypay\Money\Currency;
use Egypay\Money\Money;
use Egypay\PaymentMethod;
use Egypay\PaymentStatus;
use Egypay\Support\Json;
use Illuminate\Support\Carbon;
use Throwable;

/** PayPal amounts, and Orders v2 orders read as statuses and inquiries. */
final class PayPalOrders
{
    /** The currencies PayPal takes (BRL, CNY and MYR only for in-country accounts). */
    public const CURRENCIES = [
        'AUD', 'BRL', 'CAD', 'CNY', 'CZK', 'DKK', 'EUR', 'HKD', 'HUF', 'ILS', 'JPY', 'MYR', 'MXN',
        'TWD', 'NZD', 'NOK', 'PHP', 'PLN', 'GBP', 'SGD', 'SEK', 'CHF', 'THB', 'USD',
    ];

    /** Currencies PayPal takes without decimals. */
    public const ZERO_DIGIT = ['HUF', 'JPY', 'TWD'];

    /**
     * A PayPal amount (`"20.73"`, `"500"` for zero-digit currencies).
     *
     * @throws EgypayException invalid_request for a currency PayPal doesn't take, or a fraction of a zero-digit one
     */
    public static function amountValue(Money $money): string
    {
        $code = $money->currency->code;
        if (! in_array($code, self::CURRENCIES, true)) {
            throw EgypayException::invalidRequest("PayPal doesn't take {$code}; route it with a currency PayPal takes (USD, EUR, …)");
        }
        if (in_array($code, self::ZERO_DIGIT, true)) {
            $factor = 10 ** $money->currency->exponent();
            if ($money->minor % $factor !== 0) {
                throw EgypayException::invalidRequest("PayPal takes {$code} in whole units");
            }

            return (string) intdiv($money->minor, $factor);
        }

        return $money->toDecimal();
    }

    /** An amount from PayPal's `{currency_code, value}`, or null. */
    public static function moneyOf(mixed $value): ?Money
    {
        $code = Json::text($value, '/currency_code');
        $amount = Json::text($value, '/value');
        if ($code === null || $amount === null) {
            return null;
        }
        try {
            return Money::fromDecimal($amount, Currency::of($code));
        } catch (Throwable) {
            return null;
        }
    }

    /** The status of a capture. */
    public static function captureStatus(string $status): PaymentStatus
    {
        return match ($status) {
            'COMPLETED' => PaymentStatus::Paid,
            'DECLINED', 'FAILED' => PaymentStatus::Failed,
            'PARTIALLY_REFUNDED' => PaymentStatus::PartiallyRefunded,
            'REFUNDED' => PaymentStatus::Refunded,
            default => PaymentStatus::Pending,
        };
    }

    /** The status of an order (with its first capture, when there is one). */
    public static function orderStatus(mixed $order): PaymentStatus
    {
        $capture = Json::at($order, '/purchase_units/0/payments/captures/0');
        if ($capture !== null) {
            return self::captureStatus(Json::text($capture, '/status') ?? '');
        }

        return Json::text($order, '/status') === 'VOIDED' ? PaymentStatus::Cancelled : PaymentStatus::Pending;
    }

    /** An inquiry from an order. */
    public static function read(DriverConfig $config, mixed $order, PaymentRef $payment): Inquiry
    {
        $statusName = Json::text($order, '/status') ?? '';
        $capture = Json::at($order, '/purchase_units/0/payments/captures/0');
        $status = self::orderStatus($order);
        $raw = $statusName;
        if ($capture !== null) {
            $raw = "{$statusName}:".(Json::text($capture, '/status') ?? '');
            $reason = Json::text($capture, '/status_details/reason');
            if ($reason !== null) {
                $raw .= ":{$reason}";
            }
        }
        // An order nobody approved in time is expired.
        if ($capture === null && in_array($statusName, ['CREATED', 'PAYER_ACTION_REQUIRED', 'SAVED'], true)) {
            $created = PayPalSignature::parseTime(Json::text($order, '/create_time') ?? '');
            if ($created !== null) {
                $limit = $config->get('expires_in');
                $limit = $limit !== null && preg_match('/^[+-]?\d{1,18}$/', $limit) === 1 ? (int) $limit : 3 * 3600;
                if (Carbon::now()->getTimestamp() - $created > $limit) {
                    $status = PaymentStatus::Expired;
                }
            }
        }
        $inquiry = new Inquiry($status, $raw);
        $inquiry->reference = Json::text($order, '/purchase_units/0/custom_id') ?? $payment->reference;
        $inquiry->providerReference = Json::text($order, '/id');
        $inquiry->method = PaymentMethod::payPal();
        if ($statusName === 'APPROVED' && $capture === null) {
            $inquiry->completion = Completion::Capture;
        }
        if ($capture !== null) {
            $inquiry->transactionId = Json::text($capture, '/id');
            if (in_array($status, [PaymentStatus::Paid, PaymentStatus::PartiallyRefunded, PaymentStatus::Refunded], true)) {
                $inquiry->amount = self::moneyOf(Json::at($capture, '/amount'));
                $inquiry->settled = self::moneyOf(Json::at($capture, '/seller_receivable_breakdown/net_amount'));
            }
            if ($status === PaymentStatus::PartiallyRefunded || $status === PaymentStatus::Refunded) {
                $refunded = 0;
                $refunds = Json::at($order, '/purchase_units/0/payments/refunds');
                foreach (is_array($refunds) ? $refunds : [] as $refund) {
                    if (Json::text($refund, '/status') === 'COMPLETED') {
                        $refunded += self::moneyOf(Json::at($refund, '/amount'))->minor ?? 0;
                    }
                }
                if ($inquiry->amount !== null && $refunded > 0) {
                    $inquiry->refunded = new Money($refunded, $inquiry->amount->currency);
                }
            }
        }
        $inquiry->payerCountry = Json::firstText($order, ['/payer/address/country_code', '/payment_source/paypal/address/country_code']);
        $vault = Json::at($order, '/payment_source/paypal/attributes/vault');
        $vaultId = Json::text($vault, '/id');
        if ($vault !== null && Json::text($vault, '/status') === 'VAULTED' && $vaultId !== null) {
            $inquiry->card = new CardToken($vaultId, providerCustomer: Json::text($vault, '/customer/id'), kind: 'paypal');
        }
        $inquiry->raw = (new HttpClient($config))->redact($order);

        return $inquiry;
    }
}
