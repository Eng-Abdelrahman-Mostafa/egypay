<?php

declare(strict_types=1);

namespace Egypay\Routing;

/** Country codes: normalisation, phone numbers, and resolution from signals with a precedence. */
final class Country
{
    /** The default precedence: explicit, billing, phone, IP. */
    public const DEFAULT_PRECEDENCE = [CountrySource::Explicit, CountrySource::Billing, CountrySource::Phone, CountrySource::Ip];

    /** Calling codes that belong to one country (ITU-T E.164 assignments). */
    private const CALLING_CODES = [
        '20' => 'EG', '212' => 'MA', '213' => 'DZ', '216' => 'TN', '218' => 'LY', '249' => 'SD',
        '27' => 'ZA', '30' => 'GR', '31' => 'NL', '32' => 'BE', '33' => 'FR', '34' => 'ES',
        '36' => 'HU', '39' => 'IT', '40' => 'RO', '41' => 'CH', '43' => 'AT', '44' => 'GB',
        '45' => 'DK', '46' => 'SE', '47' => 'NO', '48' => 'PL', '49' => 'DE', '52' => 'MX',
        '55' => 'BR', '60' => 'MY', '61' => 'AU', '62' => 'ID', '63' => 'PH', '64' => 'NZ',
        '65' => 'SG', '66' => 'TH', '81' => 'JP', '82' => 'KR', '84' => 'VN', '86' => 'CN',
        '90' => 'TR', '91' => 'IN', '92' => 'PK', '234' => 'NG', '254' => 'KE', '351' => 'PT',
        '353' => 'IE', '358' => 'FI', '961' => 'LB', '962' => 'JO', '963' => 'SY', '964' => 'IQ',
        '965' => 'KW', '966' => 'SA', '967' => 'YE', '968' => 'OM', '970' => 'PS', '971' => 'AE',
        '973' => 'BH', '974' => 'QA',
    ];

    /** An ISO 3166-1 alpha-2 code, upper-cased, or null when malformed or `XX`. */
    public static function normalize(string $text): ?string
    {
        $code = strtoupper(trim($text));

        return preg_match('/^[A-Z]{2}$/D', $code) === 1 && $code !== 'XX' ? $code : null;
    }

    /**
     * The country of an E.164 number for calling codes that name one country (`+1` is shared, so
     * it is never derived). A two-letter code is taken as it is.
     */
    public static function ofPhone(string $phone): ?string
    {
        $trimmed = trim($phone);
        if (strlen($trimmed) === 2) {
            return self::normalize($trimmed);
        }
        if (str_starts_with($trimmed, '+')) {
            $rest = substr($trimmed, 1);
        } elseif (str_starts_with($trimmed, '00')) {
            $rest = substr($trimmed, 2);
        } else {
            return null;
        }
        $digits = (string) preg_replace('/\D/', '', $rest);
        if (strlen($digits) < 7) {
            return null;
        }
        foreach ([3, 2, 1] as $length) {
            $prefix = substr($digits, 0, $length);
            if (isset(self::CALLING_CODES[$prefix])) {
                return self::CALLING_CODES[$prefix];
            }
        }

        return null;
    }

    /**
     * Resolve `customer.country`: the first well-formed signal in `$precedence` wins.
     *
     * @param  list<CountrySource>  $precedence
     */
    public static function resolve(CountrySignals $signals, array $precedence = self::DEFAULT_PRECEDENCE): CountryResolution
    {
        $ipRaw = $signals->ip === null ? null : strtoupper(trim($signals->ip));
        $values = [
            CountrySource::Explicit->value => $signals->explicit === null ? null : self::normalize($signals->explicit),
            CountrySource::Billing->value => $signals->billing === null ? null : self::normalize($signals->billing),
            CountrySource::Phone->value => $signals->phone === null ? null : self::ofPhone($signals->phone),
            CountrySource::Ip->value => $ipRaw === null || $ipRaw === 'T1' ? null : self::normalize($ipRaw),
        ];
        $value = null;
        $source = null;
        foreach ($precedence as $candidate) {
            if ($values[$candidate->value] !== null) {
                $value = $values[$candidate->value];
                $source = $candidate;
                break;
            }
        }
        ksort($values, SORT_STRING);

        return new CountryResolution($value, $source, $values, $ipRaw === 'T1');
    }
}
