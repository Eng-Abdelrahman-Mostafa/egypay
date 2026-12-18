<?php

declare(strict_types=1);

namespace Egypay\Http\Controllers;

use Egypay\Exceptions\EgypayException;
use Egypay\Gateway\IncomingRequest;
use Egypay\Payments;
use Egypay\PaymentStatus;
use Egypay\Store\Store;
use Egypay\Support\Json;
use Egypay\Tenancy\Scope;
use Egypay\Tenancy\TenancyBridge;
use Egypay\Webhooks\Webhooks;
use Illuminate\Http\Request;
use Illuminate\Http\Response;
use Illuminate\Support\Facades\Log;
use Throwable;

/**
 * The HTTP routes: webhooks, the single callback URL, browser returns and the opt-in status
 * endpoint. Registered outside the `web` and `api` middleware groups, so no CSRF check or
 * body-reading middleware touches the raw bytes.
 */
final class EgypayController
{
    public function webhook(Request $request, string $driver, ?string $tenant = null): Response
    {
        $incoming = IncomingRequest::fromLaravel($request);

        return $this->inScope($tenant, fn (Scope $scope) => (new Webhooks(Payments::current()->scope($scope)))->handle($driver, $incoming)->toResponse(), 'webhook could not be handled');
    }

    public function callback(Request $request, ?string $tenant = null): Response
    {
        $incoming = IncomingRequest::fromLaravel($request);

        return $this->inScope($tenant, fn (Scope $scope) => (new Webhooks(Payments::current()->scope($scope)))->handleAny($incoming)->toResponse(), 'webhook could not be handled');
    }

    public function return(Request $request, string $driver, ?string $tenant = null): Response
    {
        $incoming = IncomingRequest::fromLaravel($request);

        return $this->inScope($tenant, fn (Scope $scope) => self::redirect($this->resolveReturn($scope, $driver, $incoming)), 'return could not be handled');
    }

    public function status(string $reference, ?string $tenant = null): Response
    {
        try {
            $scope = self::urlScope($tenant);
        } catch (EgypayException $error) {
            return self::tenantError($error);
        }
        try {
            $payment = $scope->run(function () use ($scope, $reference) {
                $payments = Payments::current()->scope($scope);

                return $payments->egypay()->config()->statusRoute ? $payments->find($reference) : null;
            });
        } catch (EgypayException $error) {
            if ($error->errorCode === 'not_found' && str_starts_with($error->getMessage(), 'tenant') || str_contains($error->getMessage(), 'tenant `')) {
                return self::tenantError($error);
            }
            Log::error('egypay status lookup failed', ['error' => $error->getMessage()]);

            return self::jsonError(500, 'status lookup failed');
        } catch (Throwable $error) {
            Log::error('egypay status lookup failed', ['error' => $error->getMessage()]);

            return self::jsonError(500, 'status lookup failed');
        }
        if ($payment === null) {
            return self::jsonError(404, 'not found');
        }

        return self::respond(200, 'application/json', Json::encode($payment->toFrontend()));
    }

    /** A redirect target for a return: the success, failure or pending page with `?reference=&status=`. */
    public static function pageUrl(string $base, ?string $reference, string $status): string
    {
        $query = http_build_query(array_filter(['reference' => $reference, 'status' => $status], fn ($value) => $value !== null), '', '&', PHP_QUERY_RFC1738);

        return $base.(str_contains($base, '?') ? '&' : '?').$query;
    }

    private function resolveReturn(Scope $scope, string $provider, IncomingRequest $request): string
    {
        $payments = Payments::current()->scope($scope);
        $owner = $payments->owner();
        $config = $payments->egypay()->config();
        $driver = $payments->driverFor($owner, $provider);
        try {
            $outcome = $driver->verifyReturn($request);
        } catch (Throwable $error) {
            Log::warning('egypay return failed verification', ['provider' => $provider, 'error' => $error->getMessage()]);

            return self::pageUrl($config->pendingUrl, null, 'unverified');
        }
        $payment = $payments->inStorage($owner, fn () => Store::findForProvider($owner->key, $provider, $outcome->reference, $outcome->providerReference, null));
        if ($payment === null) {
            return self::pageUrl($config->pendingUrl, null, 'unknown');
        }
        try {
            $status = $payments->syncPayment($payment)->payment->status;
        } catch (Throwable $error) {
            Log::warning('egypay return inquiry failed', ['provider' => $provider, 'reference' => $payment->reference, 'error' => $error->getMessage()]);
            $status = $payment->status;
        }
        $page = match (true) {
            $status->isPaid() || $status === PaymentStatus::Authorized => $config->successUrl,
            $status->isUnsuccessful() => $config->failureUrl,
            default => $config->pendingUrl,
        };

        return self::pageUrl($page, $payment->reference, $status->value);
    }

    /** @param  callable(Scope): Response  $handle */
    private function inScope(?string $tenant, callable $handle, string $failure): Response
    {
        try {
            $scope = self::urlScope($tenant);
        } catch (EgypayException $error) {
            return self::tenantError($error);
        }
        if ($scope->ownerKey() !== null && $scope->ownerKey() !== '') {
            try {
                TenancyBridge::ensureTenant((string) $scope->ownerKey());
            } catch (Throwable $error) {
                return self::tenantError(EgypayException::from($error));
            }
        }
        try {
            return $scope->run(fn () => $handle($scope));
        } catch (Throwable $error) {
            $error = EgypayException::from($error);

            return self::jsonError($error->webhookStatus(), $failure);
        }
    }

    /** The scope a URL's tenant segment names: a tenant needs stancl/tenancy. */
    private static function urlScope(?string $tenant): Scope
    {
        if ($tenant === null || $tenant === '') {
            return Scope::central();
        }
        if (! TenancyBridge::available()) {
            throw EgypayException::notFound("tenant `{$tenant}`");
        }

        return Scope::tenant($tenant);
    }

    private static function tenantError(EgypayException $error): Response
    {
        if ($error->errorCode === 'not_found') {
            return self::jsonError(404, 'unknown tenant');
        }
        Log::error('egypay could not enter the tenant', ['error' => $error->getMessage()]);

        return self::jsonError(500, 'tenant could not be entered');
    }

    private static function respond(int $status, string $contentType, string $body): Response
    {
        return new Response($body, $status, ['Content-Type' => $contentType, 'Cache-Control' => 'no-store']);
    }

    private static function jsonError(int $status, string $message): Response
    {
        return self::respond($status, 'application/json', Json::encode(['error' => $message]));
    }

    private static function redirect(string $url): Response
    {
        return new Response('', 303, ['Location' => $url, 'Cache-Control' => 'no-store']);
    }
}
