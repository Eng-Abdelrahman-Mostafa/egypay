# egypay Spring Boot starter

Spring Boot auto-configuration for [egypay](https://github.com/Eng-Abdelrahman-Mostafa/egypay/tree/main/java).
It targets Spring Boot 4.x. It also runs on Spring Boot 3.5, but without the health indicator.

```xml
<dependency>
  <groupId>io.github.eng-abdelrahman-mostafa</groupId>
  <artifactId>egypay-spring-boot-starter</artifactId>
  <version>0.1.0</version>
</dependency>
```

The artifacts are not on Maven Central yet; until the first release, install them into your local
repository from a checkout of the repository (`cd java && ./mvnw install -DskipTests`).

## Configuration

egypay reads the same names as every other egypay implementation. Set them as environment variables
(`EGYPAY_DEFAULT=paymob`, `EGYPAY_PAYMOB_API_KEY=…`) or as `egypay.*` properties. Each property stands
for the variable with its dots and dashes turned into underscores:

```properties
egypay.default=paymob
egypay.mode=live
egypay.app-url=https://shop.example        # APP_URL: the base of webhook and return URLs
egypay.app-key=base64:…                    # APP_KEY: encrypts saved card tokens and payout destinations
egypay.paymob.api-key=…                    # EGYPAY_PAYMOB_API_KEY
egypay.paymob.secret-key=…
egypay.paymob.hmac-secret=…
egypay.status-route=true                   # GET /egypay/transactions/{reference}
```

These settings are read only by the Spring integration:

| Property | Default | |
| --- | --- | --- |
| `egypay.migrate` | `true` | run egypay's migrations on the application's DataSource at startup |
| `egypay.outbox.enabled` | `true` | deliver failed event deliveries on a schedule |
| `egypay.outbox.interval` | `1m` | how often |
| `egypay.outbox.older-than` | `1m` | how long a row stays untouched before it is retried |
| `egypay.outbox.limit` | `500` | rows per owner per run |
| `egypay.events.publish` | `true` | publish egypay's events as Spring application events |
| `egypay.events.exclude` | | event names never published |
| `egypay.admin-authority` | `ROLE_EGYPAY_ADMIN` | the authority the routing admin routes need (with Spring Security) |
| `egypay.security.ignore-provider-routes` | `true` | keep the provider-facing routes out of Spring Security |
| `egypay.command`, `egypay.args`, `egypay.command-exit` | | run a console command (below) |

## Beans

- `Egypay`, the manager. It runs on the application's `DataSource`.
- `Payments` and `Commands`.
- `Database`, egypay's view of the DataSource.
- `OutboxScheduler`.
- `EgypayHealthIndicator`, with Actuator on Spring Boot 4.

Optional beans of your application are picked up:

- `TenantResolver` enables tenants.
- `CredentialsResolver` resolves each owner's gateway credentials.
- `AdminGate` admits routing admin requests.
- `JobDispatcher` queues webhook processing.
- `KeyStore` supplies fetched public keys.
- `EventDispatcher` receives every event.
- `EgypayCustomizer` beans adjust the manager after it is built: extra drivers, fees, rate sources,
  rules sources, settings providers.

```java
@Service
class Checkout {
  private final Payments payments;

  Checkout(Payments payments) {
    this.payments = payments;
  }

  String start(long piastres) {
    StartedPayment started = payments.checkout("paymob", new CheckoutRequest(Money.egp(piastres)));
    // What the browser needs (a redirect, an iframe, a reference code…), as JSON.
    return JsonCodec.encode(started.frontend());
  }
}
```

## Transactions

Inside a `@Transactional` method, egypay's queries join the method's JDBC transaction on the same
DataSource. The events a change produces are delivered after Spring commits, and dropped if it
rolls back. Provider calls, such as checkout, refund or inquire, are refused while a Spring
transaction runs on the thread: a slow provider should never hold database locks. Call them
outside your transaction.

## Routes

egypay's routes are served under `/{prefix}/` (`egypay.prefix`, default `egypay`):

- `/egypay/webhooks/{driver}`, the single `/egypay/callback`, `/egypay/return/{driver}`, and (when
  enabled) `/egypay/transactions/{reference}`.
- With `egypay.routing-admin-routes=true`, the routing admin routes `/egypay/routing/…`.

A servlet filter at the highest precedence keeps the exact bytes of each request's body. Webhook
signatures are checked over those bytes, even when another filter reads the form parameters.

With Spring Security, the provider-facing routes are left out of the filter chain through a
`WebSecurityCustomizer`. Providers send neither sessions nor CSRF tokens, and egypay verifies their
signatures. The routing admin routes still go through your chain, so it authenticates them, and
`SpringSecurityAdminGate` then requires `egypay.admin-authority`. When those routes are called with
HTTP basic or a bearer token, exempt `/egypay/routing/**` from CSRF in your chain. To protect the
provider routes yourself, set `egypay.security.ignore-provider-routes=false` and `permitAll()` them,
with CSRF disabled for them.

## Events

Each egypay event is published as itself:

```java
@EventListener
void paid(EgypayEvent.PaymentSucceeded event) {
  orders.markPaid(event.payment().reference());
}
```

A listener that throws makes egypay deliver the event again later from its outbox.

## Migrations

With `egypay.migrate=true`, egypay's own runner creates and upgrades its tables. It keeps Laravel's
`migrations` bookkeeping, so a Laravel app or another egypay implementation can share the database.

To leave migrations to Flyway or Liquibase, set `egypay.migrate=false` and run egypay's runner from
a Java migration. A Flyway example:

```java
public class V100__egypay extends BaseJavaMigration {
  @Override
  public void migrate(Context context) {
    Database db = new Database(new SingleConnectionDataSource(context.getConnection(), true));
    Migrations.migrate(db, Migrations.allMigrations());
  }
}
```

The resulting tables are the ones in the specification's `schema.yaml`.

## Console commands

The application runs one of egypay's commands instead of serving, prints its output, and exits with
its code:

```sh
java -jar app.jar --egypay.command=egypay:reconcile --egypay.args="--older-than 30 --all-tenants"
java -jar app.jar --egypay.command=egypay:drivers
```

The commands are `egypay:drivers`, `egypay:reconcile`, `egypay:webhooks:retry`, `egypay:outbox`,
`egypay:routing:simulate`, `egypay:routing:validate` and `egypay:routing:export`. They are also available as the `Commands` bean.
