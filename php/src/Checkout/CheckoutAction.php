<?php

declare(strict_types=1);

namespace Egypay\Checkout;

use Egypay\Support\Json;

/**
 * What the frontend does next (R7): `redirect` (url), `iframe` (url), `hosted_session`
 * (session_id, url, script_url, public_key), `lightbox` (script_url, params), `reference_code`
 * (code, network, expires_at, qr_code) or `await_approval` (channel, qr_code).
 */
final class CheckoutAction
{
    /** @param  array<string, mixed>  $fields */
    private function __construct(public readonly string $type, public readonly array $fields) {}

    public static function redirect(string $url): self
    {
        return new self('redirect', ['url' => $url]);
    }

    public static function iframe(string $url): self
    {
        return new self('iframe', ['url' => $url]);
    }

    public static function hostedSession(string $sessionId, string $url, ?string $scriptUrl = null, ?string $publicKey = null): self
    {
        return new self('hosted_session', ['session_id' => $sessionId, 'url' => $url, 'script_url' => $scriptUrl, 'public_key' => $publicKey]);
    }

    /** @param  array<string, mixed>  $params */
    public static function lightbox(string $scriptUrl, array $params): self
    {
        return new self('lightbox', ['script_url' => $scriptUrl, 'params' => $params]);
    }

    public static function referenceCode(string $code, string $network, ?string $expiresAt = null, ?string $qrCode = null): self
    {
        return new self('reference_code', ['code' => $code, 'network' => $network, 'expires_at' => $expiresAt, 'qr_code' => $qrCode]);
    }

    public static function awaitApproval(string $channel, ?string $qrCode = null): self
    {
        return new self('await_approval', ['channel' => $channel, 'qr_code' => $qrCode]);
    }

    public function get(string $key): mixed
    {
        return $this->fields[$key] ?? null;
    }

    /** The URL the payer opens, for redirect, iframe and hosted sessions. */
    public function link(): ?string
    {
        return in_array($this->type, ['redirect', 'iframe', 'hosted_session'], true) ? $this->fields['url'] : null;
    }

    /** @return array<string, mixed> */
    public function toArray(): array
    {
        $fields = $this->fields;
        if ($this->type === 'lightbox') {
            $fields['params'] = Json::map((array) $fields['params']);
        }

        return ['type' => $this->type] + $fields;
    }

    /** @param  array<string, mixed>  $value */
    public static function fromArray(array $value): self
    {
        $type = (string) ($value['type'] ?? '');
        unset($value['type']);

        return new self($type, $value);
    }
}
