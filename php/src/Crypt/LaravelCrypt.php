<?php

declare(strict_types=1);

namespace Egypay\Crypt;

use Egypay\Exceptions\EgypayException;
use Illuminate\Encryption\Encrypter;
use Throwable;

/**
 * Decrypts (and encrypts) values the way Laravel's `Crypt` facade does: AES-256-CBC (or the
 * configured cipher: AES-128-CBC, AES-128-GCM, AES-256-GCM) with a random IV, an HMAC-SHA256 over
 * `base64(iv) . base64(value)` checked in constant time, and the envelope
 * `base64(json({"iv", "value", "mac", "tag"}))`. `Crypt::encrypt($value)` serializes the value
 * first ({@see PhpSerializer}); `Crypt::encryptString($value)` doesn't.
 *
 * The envelope is the framework's own encrypter (with key rotation through previous keys); the
 * PHP value inside is read by {@see PhpSerializer}, never by `unserialize()`.
 */
final class LaravelCrypt
{
    private function __construct(private readonly Encrypter $encrypter) {}

    /**
     * With `key` (`base64:…` as in `APP_KEY`, or the raw key bytes) and `cipher` (Laravel's
     * default AES-256-CBC).
     *
     * @param  list<string>  $previousKeys  keys values may still be encrypted with (same format)
     *
     * @throws EgypayException `config` for a key of the wrong size or bad base64
     */
    public static function new(string $key, string $cipher = 'aes-256-cbc', array $previousKeys = []): self
    {
        try {
            $encrypter = new Encrypter(self::keyBytes($key), strtolower($cipher));
            if ($previousKeys !== []) {
                $encrypter->previousKeys(array_map(self::keyBytes(...), $previousKeys));
            }
        } catch (EgypayException $error) {
            throw $error;
        } catch (Throwable $error) {
            throw EgypayException::config('invalid encryption key: '.$error->getMessage());
        }

        return new self($encrypter);
    }

    /** With `key` and `cipher`. */
    public static function withCipher(string $key, string $cipher): self
    {
        return self::new($key, $cipher);
    }

    /** With the framework's encrypter (the application key and its previous keys). */
    public static function fromEncrypter(Encrypter $encrypter): self
    {
        return new self($encrypter);
    }

    /**
     * With the application's key (`APP_KEY`, `APP_PREVIOUS_KEYS`, `APP_CIPHER`).
     *
     * @throws EgypayException `config` when there is no valid application key
     */
    public static function fromApp(): self
    {
        try {
            $encrypter = app('encrypter');
        } catch (Throwable $error) {
            throw EgypayException::config('the application key can\'t be used: '.$error->getMessage());
        }
        if (! $encrypter instanceof Encrypter) {
            throw EgypayException::config('the application key can\'t be used: the encrypter is not Laravel\'s');
        }

        return new self($encrypter);
    }

    /** The cipher (`aes-256-cbc`, …). */
    public function cipher(): string
    {
        return strtolower((string) (fn () => $this->cipher)->call($this->encrypter));
    }

    /**
     * Decrypt a `Crypt::encrypt` payload and unserialize the PHP value inside.
     *
     * @throws EgypayException `config` when the payload is invalid, tampered with (bad MAC),
     *                         encrypted with another key, or holds a PHP value other than a scalar
     *                         or a list/map of scalars
     */
    public function decrypt(string $payload): mixed
    {
        return PhpSerializer::unserialize($this->decryptString($payload));
    }

    /**
     * Decrypt a `Crypt::encryptString` payload.
     *
     * @throws EgypayException `config` as {@see decrypt()}
     */
    public function decryptString(string $payload): string
    {
        try {
            return (string) $this->encrypter->decrypt($payload, false);
        } catch (Throwable $error) {
            throw EgypayException::config('cannot decrypt a value: '.$error->getMessage());
        }
    }

    /**
     * Encrypt like `Crypt::encrypt($value)`.
     *
     * @throws EgypayException `config` when the value can't be serialized
     */
    public function encrypt(mixed $value): string
    {
        return $this->encryptString(PhpSerializer::serialize($value));
    }

    /** Encrypt like `Crypt::encryptString($value)`. */
    public function encryptString(string $value): string
    {
        try {
            return $this->encrypter->encrypt($value, false);
        } catch (Throwable $error) {
            throw EgypayException::config('cannot encrypt a value: '.$error->getMessage());
        }
    }

    /** Whether `value` looks like a Laravel `Crypt` envelope (base64 JSON with `iv`, `value`, `mac`). */
    public static function looksEncrypted(string $value): bool
    {
        $value = trim($value);
        if ($value === '' || strlen($value) % 4 !== 0 || preg_match('#^[A-Za-z0-9+/]*={0,2}$#', $value) !== 1) {
            return false;
        }
        $json = base64_decode($value, true);
        if ($json === false || base64_encode($json) !== $value) {
            return false;
        }
        $envelope = json_decode($json, true);

        return is_array($envelope)
            && array_key_exists('iv', $envelope)
            && array_key_exists('value', $envelope)
            && array_key_exists('mac', $envelope);
    }

    /** The key bytes of `base64:…` or a raw key. */
    private static function keyBytes(string $key): string
    {
        if (str_starts_with($key, 'base64:')) {
            $bytes = base64_decode(substr($key, 7), true);
            if ($bytes === false) {
                throw EgypayException::config('invalid encryption key: bad base64');
            }

            return $bytes;
        }

        return $key;
    }

    public function __debugInfo(): array
    {
        return ['cipher' => $this->cipher()];
    }
}
