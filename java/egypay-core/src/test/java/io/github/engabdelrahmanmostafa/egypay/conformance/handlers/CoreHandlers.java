package io.github.engabdelrahmanmostafa.egypay.conformance.handlers;

import static io.github.engabdelrahmanmostafa.egypay.conformance.Vectors.bytes;
import static io.github.engabdelrahmanmostafa.egypay.conformance.Vectors.errorJson;
import static io.github.engabdelrahmanmostafa.egypay.conformance.Vectors.money;
import static io.github.engabdelrahmanmostafa.egypay.conformance.Vectors.moneyJson;
import static io.github.engabdelrahmanmostafa.egypay.conformance.Vectors.obj;
import static io.github.engabdelrahmanmostafa.egypay.conformance.Vectors.str;

import io.github.engabdelrahmanmostafa.egypay.conformance.Registry;
import io.github.engabdelrahmanmostafa.egypay.gateway.AmountPolicy;
import io.github.engabdelrahmanmostafa.egypay.gateway.DriverConfig;
import io.github.engabdelrahmanmostafa.egypay.gateway.EgypayException;
import io.github.engabdelrahmanmostafa.egypay.gateway.EgypayException.Code;
import io.github.engabdelrahmanmostafa.egypay.gateway.Mode;
import io.github.engabdelrahmanmostafa.egypay.gateway.Money;
import io.github.engabdelrahmanmostafa.egypay.gateway.Redact;
import io.github.engabdelrahmanmostafa.egypay.gateway.Scope;
import io.github.engabdelrahmanmostafa.egypay.gateway.Status;
import io.github.engabdelrahmanmostafa.egypay.gateway.Storage;
import io.github.engabdelrahmanmostafa.egypay.json.Json;
import io.github.engabdelrahmanmostafa.egypay.signature.Signatures;
import java.util.ArrayList;
import java.util.List;

/** The pure core operations: money, statuses, errors, scopes, secrets, config words, primitives. */
public final class CoreHandlers {
  private CoreHandlers() {}

  static EgypayException testError(Json.Obj v) {
    String driver = v.string("driver", "x");
    return switch (str(v, "code")) {
      case "unknown_driver" -> EgypayException.unknownDriver(driver);
      case "not_configured" -> EgypayException.notConfigured(driver, "key");
      case "invalid_request" -> EgypayException.invalidRequest("bad");
      case "unsupported" -> EgypayException.unsupported(driver, "refund");
      case "provider" ->
          EgypayException.provider(
              driver,
              v.string("status") != null ? Integer.parseInt(v.string("status")) : 0,
              "",
              "refused");
      case "http" ->
          EgypayException.http(driver, "unreachable", v.isTrue("timeout"), v.isTrue("connected"));
      case "circuit_open" -> EgypayException.circuitOpen(driver);
      case "unavailable" -> EgypayException.unavailable(driver, "off");
      case "decode" -> EgypayException.decode(driver, "not JSON");
      case "missing_signature" -> EgypayException.missingSignature(driver);
      case "invalid_signature" -> EgypayException.invalidSignature(driver);
      case "stale_callback" -> EgypayException.staleCallback(driver);
      case "not_found" -> EgypayException.notFound("pay_x");
      case "idempotency_conflict" -> EgypayException.idempotencyConflict("key");
      case "refund_exceeds_paid" -> EgypayException.refundExceedsPaid("2", "1");
      case "invalid_state" -> EgypayException.invalidState("pay_x", "paid", "voided");
      case "config" -> EgypayException.config("bad");
      case "fx" -> EgypayException.fx("no_rate");
      case "not_allowed" -> EgypayException.notAllowed(driver, "");
      case "no_gateway" -> EgypayException.noGateway();
      case "framework" -> EgypayException.framework("boom");
      case "database" ->
          EgypayException.builder(Code.DATABASE)
              .message("boom")
              .retryable(v.isTrue("retryable"))
              .build();
      default -> throw new IllegalArgumentException("unknown error code " + str(v, "code"));
    };
  }

  public static void register() {
    Registry.register(
        "money.currency",
        c -> {
          String code;
          try {
            code = Money.parseCurrency(str(c.input(), "code"));
          } catch (EgypayException e) {
            return errorJson(e);
          }
          Integer n = Money.numeric(code);
          return Json.obj(
              "code",
              code,
              "exponent",
              Integer.toString(Money.exponent(code)),
              "numeric",
              n == null ? null : String.format("%03d", n));
        });
    Registry.register(
        "money.from_decimal",
        c -> {
          String currency = Money.parseCurrency(str(c.input(), "currency"));
          try {
            return Json.obj(
                "result", moneyJson(Money.fromDecimal(str(c.input(), "amount"), currency)));
          } catch (EgypayException e) {
            return errorJson(e);
          }
        });
    Registry.register(
        "money.to_decimal", c -> Json.obj("decimal", money(c.input().get("money")).decimal()));
    Registry.register(
        "status.transition",
        c ->
            Json.obj(
                "allowed",
                Status.parse(str(c.input(), "from"))
                    .canTransitionTo(Status.parse(str(c.input(), "to")))));
    Registry.register(
        "status.flags",
        c -> {
          Status s = Status.parse(str(c.input(), "status"));
          return Json.obj(
              "is_paid", s.isPaid(), "is_open", s.isOpen(), "is_unsuccessful", s.isUnsuccessful());
        });
    Registry.register(
        "error.classify",
        c -> {
          EgypayException e = testError(obj(c.input(), "error"));
          return Json.obj(
              "allows_failover", e.allowsFailover(),
              "is_ambiguous", e.isAmbiguous(),
              "is_outage", e.isOutage(),
              "is_signature_failure", e.isSignatureFailure(),
              "webhook_status", Integer.toString(e.webhookStatus()));
        });
    Registry.register(
        "scope.parse",
        c -> {
          Scope s;
          try {
            s = Scope.parse(str(c.input(), "value"));
          } catch (EgypayException e) {
            return errorJson(e);
          }
          String owner = s.tenantId() != null ? s.tenantId() : (s.isCentral() ? "" : null);
          return Json.obj("scope", s.toString(), "owner_key", owner);
        });
    Registry.register(
        "secret.redact",
        c -> {
          List<String> secrets = new ArrayList<>();
          for (Json j : c.input().array("secrets")) {
            secrets.add(j.asString());
          }
          String text = c.input().string("text");
          Json value = c.input().has("value") ? c.input().get("value") : Json.NULL;
          return Json.obj(
              "value",
              Redact.value(value, secrets),
              "text",
              text == null ? null : Redact.text(text, secrets));
        });
    Registry.register(
        "secret.is_sensitive_key",
        c -> Json.obj("sensitive", Redact.isSensitiveKey(str(c.input(), "key"))));
    Registry.register(
        "config.env_name", c -> Json.obj("env", DriverConfig.envName(str(c.input(), "name"))));
    Registry.register(
        "config.parse",
        c -> {
          String value = str(c.input(), "value");
          String parsed =
              switch (str(c.input(), "kind")) {
                case "mode" -> {
                  try {
                    yield Mode.parse(value).wire();
                  } catch (EgypayException e) {
                    yield null;
                  }
                }
                case "amount_policy" -> {
                  AmountPolicy p = AmountPolicy.parse(value);
                  yield p == null ? null : p.wire();
                }
                case "storage" -> {
                  Storage s = Storage.parse(value);
                  yield s == null ? null : s.wire();
                }
                default -> throw new IllegalArgumentException("unknown kind");
              };
          return Json.obj("parsed", parsed);
        });
    Registry.register(
        "signature.primitives",
        c -> {
          Json.Obj i = c.input();
          return switch (str(i, "function")) {
            case "hmac_sha256_hex" ->
                Json.obj(
                    "output",
                    Signatures.hmacSha256Hex(bytes(i.get("key")), bytes(i.get("message"))));
            case "hmac_sha256_base64" ->
                Json.obj(
                    "output",
                    Signatures.hmacSha256Base64(bytes(i.get("key")), bytes(i.get("message"))));
            case "hmac_sha512_hex" ->
                Json.obj(
                    "output",
                    Signatures.hmacSha512Hex(bytes(i.get("key")), bytes(i.get("message"))));
            case "hmac_sha3_512_hex" ->
                Json.obj(
                    "output",
                    Signatures.hmacSha3512Hex(bytes(i.get("key")), bytes(i.get("message"))));
            case "sha256_hex" -> Json.obj("output", Signatures.sha256Hex(bytes(i.get("message"))));
            case "hex_eq" -> Json.obj("equal", Signatures.hexEq(str(i, "left"), str(i, "right")));
            case "exact_eq" ->
                Json.obj("equal", Signatures.exactEq(str(i, "left"), str(i, "right")));
            case "constant_time_eq" ->
                Json.obj(
                    "equal",
                    Signatures.constantTimeEq(bytes(i.get("left")), bytes(i.get("right"))));
            case "rfc3986" -> Json.obj("output", Signatures.rfc3986(str(i, "text")));
            case "php_urlencode" -> Json.obj("output", Signatures.phpUrlEncode(str(i, "text")));
            default ->
                throw new IllegalArgumentException("unknown primitive " + str(i, "function"));
          };
        });
  }
}
