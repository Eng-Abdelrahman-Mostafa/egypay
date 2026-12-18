<?php

declare(strict_types=1);

namespace Egypay\Tests\Support;

use Egypay\Config\EgypayConfig;
use Egypay\Drivers\FakeGateway;
use Egypay\Egypay;
use Egypay\Events\AmountMismatch;
use Egypay\Events\PaymentAuthorized;
use Egypay\Events\PaymentCancelled;
use Egypay\Events\PaymentDisputed;
use Egypay\Events\PaymentExpired;
use Egypay\Events\PaymentFailed;
use Egypay\Events\PaymentNeedsReview;
use Egypay\Events\PaymentRefunded;
use Egypay\Events\PaymentStatusChanged;
use Egypay\Events\PaymentSucceeded;
use Egypay\Events\PaymentVoided;
use Egypay\Events\WebhookReceived;
use Egypay\Events\WebhookRejected;
use Egypay\Exceptions\EgypayException;
use Egypay\Payments;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Event;
use PHPUnit\Framework\Assert;
use Throwable;

/**
 * The scenario test application: the egypay provider with the fake driver as default, on a fresh
 * migrated database per test (SQLite file, or a MySQL / Postgres server database).
 */
final class Runtime
{
    /** The environment every scenario starts from. */
    public const ENV = [
        'APP_URL' => 'https://shop.test',
        'EGYPAY_DEFAULT' => 'fake',
        'EGYPAY_FAKE_SECRET' => FakeGateway::TEST_SECRET,
        'EGYPAY_STATUS_ROUTE' => 'true',
        'EGYPAY_RETURN_SUCCESS_URL' => '/paid',
        'EGYPAY_RETURN_FAILURE_URL' => '/failed',
        'EGYPAY_RETURN_PENDING_URL' => '/pending',
    ];

    public const EVENTS = [
        PaymentSucceeded::class, PaymentAuthorized::class, PaymentFailed::class, PaymentExpired::class,
        PaymentCancelled::class, PaymentVoided::class, PaymentRefunded::class, PaymentStatusChanged::class,
        AmountMismatch::class, PaymentNeedsReview::class, PaymentDisputed::class, WebhookReceived::class,
        WebhookRejected::class,
    ];

    /** @var list<object> events dispatched since boot */
    public static array $events = [];

    private static ?string $database = null;

    private static string $engine = 'sqlite';

    /**
     * Configure egypay from `ENV` plus `$env`, on a fresh database of `$engine`; returns the
     * connection name. Without `$migrate` the database starts empty (tables in tenant databases).
     *
     * @param  array<string, string>  $env
     */
    public static function boot(array $env = [], string $engine = 'sqlite', bool $migrate = true): string
    {
        self::configure($env);
        self::$engine = $engine;
        self::$database = Schema::create($engine);
        if ($migrate) {
            Schema::migrate(self::$database);
        }
        config(['database.default' => self::$database]);
        DB::setDefaultConnection(self::$database);
        self::$events = [];
        foreach (self::EVENTS as $class) {
            Event::listen($class, function (object $event): void {
                self::$events[] = $event;
            });
        }

        return self::$database;
    }

    /** (Re)configure egypay from `ENV` plus `$env` and drop the resolved manager. @param  array<string, string>  $env */
    public static function configure(array $env = []): void
    {
        $values = $env + self::ENV;
        config(['egypay' => EgypayConfig::arrayFromEnv(fn (string $name): ?string => $values[$name] ?? null)]);
        app()->forgetInstance(EgypayConfig::class);
        app()->forgetInstance(Egypay::class);
    }

    public static function shutdown(): void
    {
        if (self::$database !== null) {
            DB::disconnect(self::$database);
            Schema::drop(self::$engine, self::$database);
            self::$database = null;
        }
    }

    public static function egypay(): Egypay
    {
        return app(Egypay::class);
    }

    public static function payments(): Payments
    {
        return Payments::current();
    }

    /** The fake standing in for gateway `$name`. */
    public static function fake(string $name = 'fake'): FakeGateway
    {
        $fake = self::egypay()->faked($name) ?? self::egypay()->fake($name);
        Assert::assertInstanceOf(FakeGateway::class, $fake);

        return $fake;
    }

    /** @return list<object> the recorded events of a class */
    public static function dispatched(string $class): array
    {
        return array_values(array_filter(self::$events, fn (object $event) => $event instanceof $class));
    }

    /** The egypay error `$call` throws, asserting its code. */
    public static function fails(string $code, callable $call): EgypayException
    {
        try {
            $call();
        } catch (Throwable $error) {
            Assert::assertInstanceOf(EgypayException::class, $error, $error->getMessage());
            Assert::assertSame($code, $error->errorCode, $error->getMessage());

            return $error;
        }
        Assert::fail("expected an egypay `{$code}` error");
    }

    /** @return array<string, mixed> a payment row */
    public static function row(string $reference): array
    {
        return (array) DB::table('payment_transactions')->where('reference', $reference)->first();
    }
}
