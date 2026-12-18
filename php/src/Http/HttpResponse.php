<?php

declare(strict_types=1);

namespace Egypay\Http;

use Egypay\Support\Json;

/** A provider's answer: the status, the body as JSON (or the text as a string) and the text. */
final class HttpResponse
{
    public function __construct(public int $status, public mixed $body, public string $text) {}

    public function successful(): bool
    {
        return $this->status >= 200 && $this->status < 300;
    }

    public static function make(int $status, string $text): self
    {
        $body = Json::tryDecode($text);
        if ($body === null && trim($text) !== 'null') {
            $body = $text;
        }

        return new self($status, $body, $text);
    }
}
