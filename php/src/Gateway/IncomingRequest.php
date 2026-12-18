<?php

declare(strict_types=1);

namespace Egypay\Gateway;

use Egypay\Exceptions\EgypayException;
use Egypay\Support\Json;
use Illuminate\Http\Request;

/** A callback (webhook or browser return) as received: method, headers, query and exact body bytes. */
final class IncomingRequest
{
    /**
     * @param  array<string, string>  $headers  lower-case names
     * @param  list<array{0: string, 1: string}>  $query
     */
    public function __construct(
        public string $method = 'POST',
        public array $headers = [],
        public array $query = [],
        public string $body = '',
    ) {
        $lower = [];
        foreach ($this->headers as $name => $value) {
            $lower[strtolower((string) $name)] = $value;
        }
        $this->headers = $lower;
    }

    public static function post(string $body): self
    {
        return new self('POST', [], [], $body);
    }

    public static function get(string $query): self
    {
        return new self('GET', [], self::parsePairs(ltrim($query, '?')), '');
    }

    /** From a Laravel request, keeping the exact body bytes. */
    public static function fromLaravel(Request $request): self
    {
        $headers = [];
        foreach (array_keys($request->headers->all()) as $name) {
            $headers[strtolower((string) $name)] = $request->headers->get((string) $name) ?? '';
        }
        $queryString = $request->server->get('QUERY_STRING', '');
        $query = self::parsePairs(is_string($queryString) ? $queryString : '');

        return new self($request->getMethod(), $headers, $query, (string) $request->getContent());
    }

    public function header(string $name, string $value): self
    {
        $this->headers[strtolower($name)] = $value;

        return $this;
    }

    public function queryParam(string $name, string $value): self
    {
        $this->query[] = [$name, $value];

        return $this;
    }

    public function headerValue(string $name): ?string
    {
        return $this->headers[strtolower($name)] ?? null;
    }

    public function queryValue(string $name): ?string
    {
        foreach ($this->query as [$key, $value]) {
            if ($key === $name) {
                return $value;
            }
        }

        return null;
    }

    /** The body as JSON, or `decode`. */
    public function json(string $driver): mixed
    {
        try {
            return Json::decode($this->body);
        } catch (\JsonException $error) {
            throw EgypayException::decode($driver, "the callback body is not JSON: {$error->getMessage()}");
        }
    }

    /** @return list<array{0: string, 1: string}> the body as a form */
    public function form(): array
    {
        return self::parsePairs($this->body);
    }

    /**
     * The fields of the request whatever its shape: a JSON object's members (as text), a POSTed
     * form, or the query.
     *
     * @return array<string, string>
     */
    public function fields(): array
    {
        $json = Json::tryDecode($this->body);
        if (is_array($json) && ! array_is_list($json) || $json === [] && trim($this->body) === '{}') {
            $out = [];
            foreach ((array) $json as $key => $value) {
                $out[(string) $key] = Json::valueText($value);
            }
            ksort($out, SORT_STRING);

            return $out;
        }
        $form = $this->form();
        if ($form !== [] && strcasecmp($this->method, 'POST') === 0) {
            return self::pairsToMap($form);
        }

        return self::pairsToMap($this->query);
    }

    /**
     * application/x-www-form-urlencoded parsing that keeps every pair in order (unlike parse_str).
     *
     * @return list<array{0: string, 1: string}>
     */
    public static function parsePairs(string $text): array
    {
        $pairs = [];
        foreach (explode('&', $text) as $part) {
            if ($part === '') {
                continue;
            }
            [$name, $value] = array_pad(explode('=', $part, 2), 2, '');
            $pairs[] = [urldecode($name), urldecode($value)];
        }

        return $pairs;
    }

    /**
     * @param  list<array{0: string, 1: string}>  $pairs
     * @return array<string, string> the last value of each name wins
     */
    private static function pairsToMap(array $pairs): array
    {
        $out = [];
        foreach ($pairs as [$name, $value]) {
            $out[$name] = $value;
        }

        return $out;
    }
}
