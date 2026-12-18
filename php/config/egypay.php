<?php

declare(strict_types=1);

use Egypay\Config\EgypayConfig;
use Illuminate\Support\Env;

/*
 * egypay's settings, read from the environment (see the README for every variable):
 *
 * EGYPAY_DEFAULT, EGYPAY_MODE, EGYPAY_<GATEWAY>_<KEY> (credentials, options, MODE, DRIVER,
 * ENABLED, METHODS, CURRENCIES, MIN_MINOR, MAX_MINOR, AMOUNT_POLICY, LABEL, LOGO), EGYPAY_DRIVERS,
 * EGYPAY_PREFIX, EGYPAY_ROUTES, EGYPAY_STATUS_ROUTE, EGYPAY_WEBHOOK_QUEUE, EGYPAY_WEBHOOK_QUEUE_NAME,
 * EGYPAY_WEBHOOK_TOLERANCE, EGYPAY_RETURN_SUCCESS_URL, EGYPAY_RETURN_FAILURE_URL,
 * EGYPAY_RETURN_PENDING_URL, EGYPAY_HTTP_TIMEOUT, EGYPAY_RECONCILE_AFTER,
 * EGYPAY_RECONCILE_MAX_AGE_DAYS, EGYPAY_STORAGE, EGYPAY_ROUTE, EGYPAY_CIRCUIT_THRESHOLD,
 * EGYPAY_CIRCUIT_COOLDOWN, EGYPAY_ROUTING_RULES, EGYPAY_ROUTING_RULES_PATH,
 * EGYPAY_ROUTING_RULES_TABLE, EGYPAY_ROUTING_ADMIN_ROUTES, EGYPAY_FX_RATES, EGYPAY_FX_ROUNDING,
 * EGYPAY_FX_MARKUP_BPS, EGYPAY_FX_QUOTE_TTL, EGYPAY_CALLBACK_GATEWAYS and APP_URL.
 *
 * Gateways can also be set here directly: 'drivers' => ['paymob' => ['credentials' => [...],
 * 'options' => [...]]] entries are merged over the environment's.
 */
return EgypayConfig::arrayFromEnv(function (string $name): ?string {
    $value = Env::getRepository()->get($name);

    return is_string($value) ? $value : null;
});
