<?php

declare(strict_types=1);

namespace Egypay\Routing;

/**
 * The signals a customer's country is resolved from. egypay never reads request headers on its
 * own: the application passes what it knows.
 */
final class CountrySignals
{
    /** The header each trusted edge sets (lower case). */
    public const EDGE_HEADERS = [
        'cloudflare' => 'cf-ipcountry',
        'vercel' => 'x-vercel-ip-country',
        'cloudfront' => 'cloudfront-viewer-country',
    ];

    /**
     * @param  string|null  $explicit  what the application knows (a profile setting, verified KYC)
     * @param  string|null  $billing  the billing address's country
     * @param  string|null  $ip  a trusted edge's IP country header (`XX` unknown, `T1` Tor)
     * @param  string|null  $phone  an E.164 phone number (`+20…` → `EG`) or a country code
     */
    public function __construct(
        public ?string $explicit = null,
        public ?string $billing = null,
        public ?string $ip = null,
        public ?string $phone = null,
    ) {}

    /**
     * Read the IP country from the one header `$edge` (`cloudflare`, `vercel`, `cloudfront`) sets.
     * Call it only when the application runs behind that edge and its origin accepts traffic from
     * the edge alone: anyone reaching the origin directly can send the header.
     *
     * @param  iterable<string, string>  $headers
     */
    public static function fromHeaders(iterable $headers, string $edge): self
    {
        $wanted = self::EDGE_HEADERS[$edge] ?? null;
        foreach ($headers as $name => $value) {
            if ($wanted !== null && strtolower((string) $name) === $wanted) {
                return new self(ip: $value);
            }
        }

        return new self;
    }

    /** @return array<string, string> */
    public function toArray(): array
    {
        return array_filter(
            ['explicit' => $this->explicit, 'billing' => $this->billing, 'ip' => $this->ip, 'phone' => $this->phone],
            fn (?string $value) => $value !== null,
        );
    }
}
