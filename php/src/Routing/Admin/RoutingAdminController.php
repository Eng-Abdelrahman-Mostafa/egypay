<?php

declare(strict_types=1);

namespace Egypay\Routing\Admin;

use Egypay\Egypay;
use Egypay\Exceptions\EgypayException;
use Egypay\Payments;
use Egypay\Routing\RoutingContext;
use Egypay\Routing\RoutingJson;
use Egypay\Routing\RuleSet;
use Egypay\Support\Json;
use Egypay\Tenancy\Scope;
use Egypay\Tenancy\TenancyBridge;
use Illuminate\Http\Request;
use Illuminate\Http\Response;
use Illuminate\Support\Facades\Log;
use Throwable;

/**
 * The routing admin endpoints (`EGYPAY_ROUTING_ADMIN_ROUTES=true`): simulate, validate, list and
 * write rules, for the central application or a tenant named in the URL. Every request passes the
 * gate set with {@see Egypay::setRoutingAdminGate()}; without a gate every request is refused.
 */
final class RoutingAdminController
{
    public function simulate(Request $request, ?string $tenant = null): Response
    {
        return $this->admin($request, 'simulate', $tenant, function (Payments $payments) use ($request): array {
            $context = RoutingContext::fromSpec(self::body($request));

            return [200, RoutingJson::decision($payments->simulate($context))];
        });
    }

    public function validate(Request $request, ?string $tenant = null): Response
    {
        return $this->admin($request, 'validate', $tenant, function (Payments $payments) use ($request): array {
            $report = trim($request->getContent()) === ''
                ? $payments->validateRoutingRules()
                : $payments->validateRuleSet(self::body($request));

            return [$report->isOk() ? 200 : 422, RoutingJson::report($report)];
        });
    }

    public function rules(Request $request, ?string $tenant = null): Response
    {
        return $this->admin($request, 'rules.list', $tenant, fn (Payments $payments): array => [
            200, RoutingJson::mergedRules($payments->routingRules()),
        ]);
    }

    public function put(Request $request, string $id, ?string $tenant = null): Response
    {
        return $this->admin($request, 'rules.put', $tenant, function (Payments $payments, string $actor) use ($request, $id): array {
            $document = json_decode($request->getContent());
            if (! $document instanceof \stdClass) {
                throw EgypayException::invalidRequest("rule `{$id}`: the body must be a JSON object");
            }
            $position = isset($document->position) && is_int($document->position) ? $document->position : null;
            unset($document->position);
            $document->id = $id;
            $entry = RuleSet::entry($document, "rule `{$id}`");
            $report = $payments->putRoutingRule($entry, $position, $actor);

            return [$report->isOk() ? 200 : 422, RoutingJson::report($report)];
        });
    }

    /** @param  callable(Payments, string): array{0: int, 1: mixed}  $work */
    private function admin(Request $request, string $action, ?string $tenant, callable $work): Response
    {
        $tenant = $tenant === '' ? null : $tenant;
        $headers = [];
        foreach ($request->headers->all() as $name => $values) {
            $headers[strtolower((string) $name)] = (string) ($values[0] ?? '');
        }
        $gate = app(Egypay::class)->routingAdminGate();
        $actor = $gate === null ? null : $gate(new AdminRequest($request->getMethod(), $action, $tenant, $headers));
        if ($actor === null) {
            return self::json(403, ['error' => 'forbidden']);
        }
        try {
            $scope = self::urlScope($tenant);
            [$status, $body] = $scope->run(fn () => $work(Payments::current()->scope($scope), $actor));

            return self::json($status, $body);
        } catch (Throwable $error) {
            return self::error(EgypayException::from($error));
        }
    }

    private static function urlScope(?string $tenant): Scope
    {
        if ($tenant === null) {
            return Scope::central();
        }
        if (! TenancyBridge::available()) {
            throw EgypayException::notFound("tenant `{$tenant}`");
        }
        TenancyBridge::ensureTenant($tenant);

        return Scope::tenant($tenant);
    }

    private static function body(Request $request): mixed
    {
        $body = json_decode($request->getContent(), true);
        if (json_last_error() !== JSON_ERROR_NONE) {
            throw EgypayException::invalidRequest('the body is not JSON: '.json_last_error_msg());
        }

        return $body;
    }

    private static function error(EgypayException $error): Response
    {
        $status = match ($error->errorCode) {
            'not_found' => 404,
            'invalid_request', 'config' => 422,
            default => 500,
        };
        if ($status === 500) {
            Log::error('egypay routing admin request failed', ['error' => $error->getMessage()]);
        }

        return self::json($status, ['error' => $status === 500 ? 'request failed' : $error->getMessage()]);
    }

    private static function json(int $status, mixed $body): Response
    {
        return new Response(Json::encode($body), $status, ['Content-Type' => 'application/json', 'Cache-Control' => 'no-store']);
    }
}
