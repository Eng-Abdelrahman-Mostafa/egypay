<?php

declare(strict_types=1);

namespace Egypay\Secret;

/** Redaction of stored and logged provider payloads (R9, R41). */
final class Redactor
{
    public const REDACTED = '[redacted]';

    private const SENSITIVE_KEYS = [
        'authorization', 'apikey', 'secretkey', 'secret', 'hmac', 'hmacsecret', 'password', 'apipassword',
        'token', 'authtoken', 'paymenttoken', 'clientsecret', 'securekey', 'serverkey', 'privatekey', 'publickey',
        'cvv', 'cvc', 'cardnumber', 'pan', 'cardtoken', 'carddatatoken', 'vendorkey', 'providerkey', 'signature',
        'securehash', 'messagesignature', 'hashkey', 'hash', 'sha512', 'xkashiersignature', 'myfatoorahsignature',
    ];

    /** Whether a key name is always redacted (compared lower case without `_` and `-`). */
    public static function isSensitiveKey(string $key): bool
    {
        return in_array(mb_strtolower(str_replace(['_', '-'], '', $key)), self::SENSITIVE_KEYS, true);
    }

    /**
     * A redacted copy of a JSON value: values under sensitive keys become `[redacted]`, and any
     * string containing one of the secrets (4+ characters) has it replaced.
     *
     * @param  list<string>  $secrets
     */
    public static function value(mixed $value, array $secrets): mixed
    {
        if ($value instanceof \stdClass) {
            $out = new \stdClass;
            foreach (get_object_vars($value) as $key => $entry) {
                $out->{$key} = self::isSensitiveKey((string) $key) && $entry !== null ? self::REDACTED : self::value($entry, $secrets);
            }

            return $out;
        }
        if (is_array($value)) {
            $list = array_is_list($value);
            $out = [];
            foreach ($value as $key => $entry) {
                $out[$key] = ! $list && self::isSensitiveKey((string) $key) && $entry !== null ? self::REDACTED : self::value($entry, $secrets);
            }

            return $out;
        }
        if (is_string($value)) {
            return self::text($value, $secrets);
        }

        return $value;
    }

    /** @param  list<string>  $secrets */
    public static function text(string $text, array $secrets): string
    {
        foreach ($secrets as $secret) {
            if (strlen($secret) >= 4 && str_contains($text, $secret)) {
                $text = str_replace($secret, self::REDACTED, $text);
            }
        }

        return $text;
    }
}
