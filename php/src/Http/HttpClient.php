<?php

declare(strict_types=1);

namespace Egypay\Http;

use Egypay\Config\DriverConfig;
use Egypay\Exceptions\EgypayException;
use Egypay\Secret\Redactor;
use Egypay\Support\Json;
use Illuminate\Http\Client\ConnectionException;
use Illuminate\Http\Client\PendingRequest;
use Illuminate\Http\Client\RequestException;
use Illuminate\Http\Client\Response;
use Illuminate\Support\Facades\Http;
use Throwable;

/**
 * Laravel's HTTP client the way every driver uses it: JSON accepted, a timeout, read-only calls
 * retried on connection errors and 5xx, and failures mapped to `http` (with whether the
 * connection was ever made) or left to the driver to turn into `provider`.
 */
final class HttpClient
{
    private readonly string $driver;

    public function __construct(private readonly DriverConfig $config, private ?int $timeoutSeconds = null)
    {
        $this->driver = $config->name;
        if ($this->timeoutSeconds === null) {
            $configured = function_exists('config') && app()->bound('config') ? config('egypay.http_timeout') : null;
            $this->timeoutSeconds = max(1, is_numeric($configured) ? (int) $configured : 30);
        }
    }

    /** A redacted copy of a payload, with this driver's secrets removed. */
    public function redact(mixed $value): mixed
    {
        return Redactor::value($value, $this->config->secretValues());
    }

    /** @param  array<string, string>  $headers */
    private function prepare(array $headers): PendingRequest
    {
        return Http::acceptJson()
            ->withUserAgent('egypay/0.1')
            ->timeout($this->timeoutSeconds ?? 30)
            ->withHeaders($headers);
    }

    /** @param  callable(PendingRequest): Response  $send */
    private function send(PendingRequest $request, callable $send, bool $readOnly): HttpResponse
    {
        if ($readOnly) {
            $request = $request->retry(3, fn (int $attempt) => 200 * (2 ** ($attempt - 1)), function (Throwable $error) {
                return $error instanceof ConnectionException
                    || ($error instanceof RequestException && $error->response->serverError());
            }, false);
        }
        try {
            $response = $send($request);
        } catch (ConnectionException $error) {
            throw $this->connectionError($error);
        } catch (RequestException $error) {
            $response = $error->response;
        }

        return HttpResponse::make($response->status(), $response->body());
    }

    private function connectionError(ConnectionException $error): EgypayException
    {
        $message = $error->getMessage();
        $timeout = (bool) preg_match('/cURL error 28|timed out|timeout/i', $message);
        $neverConnected = ! $timeout && (bool) preg_match('/cURL error (6|7):|Could not resolve host|Connection refused|Failed to connect|connection failed \(faked\)/i', $message);

        return EgypayException::http($this->driver, Redactor::text($message, $this->config->secretValues()), $timeout, ! $neverConnected);
    }

    /** @param  array<string, string>  $headers */
    public function postJson(string $url, array $headers, mixed $body): HttpResponse
    {
        return $this->postRawJson($url, $headers, Json::encode($body), false);
    }

    /** @param  array<string, string>  $headers */
    public function postJsonReadOnly(string $url, array $headers, mixed $body): HttpResponse
    {
        return $this->postRawJson($url, $headers, Json::encode($body), true);
    }

    /**
     * POST an already-serialized JSON body (when a signature covers its exact bytes).
     *
     * @param  array<string, string>  $headers
     */
    public function postRawJson(string $url, array $headers, string $body, bool $readOnly = false): HttpResponse
    {
        return $this->send($this->prepare($headers), fn (PendingRequest $request) => $request->withBody($body, 'application/json')->post($url), $readOnly);
    }

    /** @param  array<string, string>  $headers */
    public function putJson(string $url, array $headers, mixed $body): HttpResponse
    {
        $text = Json::encode($body);

        return $this->send($this->prepare($headers), fn (PendingRequest $request) => $request->withBody($text, 'application/json')->put($url), false);
    }

    /**
     * POST a form, its pairs in order.
     *
     * @param  array<string, string>  $headers
     * @param  list<array{0: string, 1: string}>  $form
     */
    public function postForm(string $url, array $headers, array $form): HttpResponse
    {
        $body = implode('&', array_map(fn (array $pair) => self::queryEncode($pair[0]).'='.self::queryEncode($pair[1]), $form));

        return $this->send($this->prepare($headers), fn (PendingRequest $request) => $request->withBody($body, 'application/x-www-form-urlencoded')->post($url), false);
    }

    /**
     * GET (read-only, retried).
     *
     * @param  array<string, string>  $headers
     * @param  list<array{0: string, 1: string}>  $query
     */
    public function get(string $url, array $headers = [], array $query = []): HttpResponse
    {
        if ($query !== []) {
            $url .= (str_contains($url, '?') ? '&' : '?').implode('&', array_map(fn (array $pair) => self::queryEncode($pair[0]).'='.self::queryEncode($pair[1]), $query));
        }

        return $this->send($this->prepare($headers), fn (PendingRequest $request) => $request->get($url), true);
    }

    /** @param  array<string, string>  $headers */
    public function delete(string $url, array $headers = []): HttpResponse
    {
        return $this->send($this->prepare($headers), fn (PendingRequest $request) => $request->delete($url), false);
    }

    /** application/x-www-form-urlencoded value encoding (as the URL crate writes query pairs). */
    public static function queryEncode(string $value): string
    {
        return str_replace('%2A', '*', urlencode($value));
    }

    /**
     * The response when it succeeded, `provider` otherwise.
     *
     * @param  callable(mixed): array{0: ?string, 1: ?string}  $extract  the provider's error code and message
     */
    public function ensure(HttpResponse $response, callable $extract): HttpResponse
    {
        if ($response->successful()) {
            return $response;
        }

        throw $this->providerError($response, $extract);
    }

    /** @param  callable(mixed): array{0: ?string, 1: ?string}  $extract */
    public function providerError(HttpResponse $response, callable $extract): EgypayException
    {
        [$code, $message] = $extract($response->body);
        if ($message === null) {
            $message = mb_substr($response->text, 0, 300);
            if ($message === '') {
                $message = "HTTP {$response->status}";
            }
        }

        return EgypayException::provider($this->driver, $response->status, $code, Redactor::text($message, $this->config->secretValues()));
    }
}
