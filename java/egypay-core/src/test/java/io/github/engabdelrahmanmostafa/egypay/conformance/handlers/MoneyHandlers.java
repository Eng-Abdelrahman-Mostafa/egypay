package io.github.engabdelrahmanmostafa.egypay.conformance.handlers;

import static io.github.engabdelrahmanmostafa.egypay.conformance.Vectors.integer;
import static io.github.engabdelrahmanmostafa.egypay.conformance.Vectors.money;
import static io.github.engabdelrahmanmostafa.egypay.conformance.Vectors.moneyJson;
import static io.github.engabdelrahmanmostafa.egypay.conformance.Vectors.str;
import static io.github.engabdelrahmanmostafa.egypay.conformance.Vectors.toVector;

import io.github.engabdelrahmanmostafa.egypay.circuit.Breaker;
import io.github.engabdelrahmanmostafa.egypay.conformance.Registry;
import io.github.engabdelrahmanmostafa.egypay.conformance.Vectors;
import io.github.engabdelrahmanmostafa.egypay.fees.Breakdown;
import io.github.engabdelrahmanmostafa.egypay.fees.Rule;
import io.github.engabdelrahmanmostafa.egypay.fees.Schedule;
import io.github.engabdelrahmanmostafa.egypay.fx.Fx;
import io.github.engabdelrahmanmostafa.egypay.fx.FxException;
import io.github.engabdelrahmanmostafa.egypay.fx.Rate;
import io.github.engabdelrahmanmostafa.egypay.fx.Rounding;
import io.github.engabdelrahmanmostafa.egypay.gateway.Ctx;
import io.github.engabdelrahmanmostafa.egypay.gateway.Money;
import io.github.engabdelrahmanmostafa.egypay.json.Json;
import java.math.BigInteger;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

/** The fx.*, fees.*, circuit.sequence operations. */
public final class MoneyHandlers {
  private MoneyHandlers() {}

  public static void register() {
    Registry.register("fx.convert", MoneyHandlers::fxConvert);
    Registry.register("fx.refund_share", MoneyHandlers::fxRefundShare);
    Registry.register("fees.fee", MoneyHandlers::feesFee);
    Registry.register("fees.quote", MoneyHandlers::feesQuote);
    Registry.register("circuit.sequence", MoneyHandlers::circuitSequence);
  }

  /** An unsigned decimal below 2^bits. */
  static long uint(String text, int bits) {
    if (!text.matches("\\d+")) {
      throw new IllegalArgumentException("`" + text + "` is not an unsigned integer");
    }
    BigInteger n = new BigInteger(text);
    if (n.compareTo(BigInteger.ONE.shiftLeft(bits)) >= 0) {
      throw new IllegalArgumentException("`" + text + "` is out of range");
    }
    return n.longValueExact();
  }

  /** The amount, {"error": fx code} for an FX error, or null for any other error. */
  private static Json fxResult(Supplier<Money> f) {
    try {
      return moneyJson(f.get());
    } catch (FxException e) {
      return Json.obj("error", e.code());
    } catch (RuntimeException e) {
      return Json.NULL;
    }
  }

  private static Json fxConvert(Vectors.Case c) {
    Json.Obj input = c.input();
    Rate rate = Rate.fromJson(input.get("rate"));
    Rounding rounding = Rounding.parse(str(input, "rounding"));
    long markup = uint(str(input, "markup_bps"), 32);
    long step = integer(input, "step");
    return fxResult(() -> Fx.convert(money(input.get("base")), rate, rounding, markup, step));
  }

  private static Json fxRefundShare(Vectors.Case c) {
    Json.Obj in = c.input();
    return fxResult(
        () ->
            Fx.refundShare(
                money(in.get("base_total")),
                money(in.get("presentment_total")),
                money(in.get("base_refund")),
                money(in.get("base_refunded_before")),
                money(in.get("presentment_refunded_before"))));
  }

  /** A rule whose numbers are decimal strings. */
  private static Rule feeRule(Json value) {
    Json.Obj v = value instanceof Json.Obj o ? o : new Json.Obj();
    return new Rule(
        v.string("bps") != null ? uint(v.string("bps"), 32) : 0,
        v.string("fixed_minor") != null ? integer(v, "fixed_minor") : 0,
        v.string("min_minor") != null ? integer(v, "min_minor") : null,
        v.string("max_minor") != null ? integer(v, "max_minor") : null,
        v.string("provider"),
        v.string("currency"),
        v.string("method"),
        v.string("name"));
  }

  private static List<Rule> feeRules(Json value) {
    List<Rule> out = new ArrayList<>();
    if (value instanceof Json.Arr a) {
      for (Json item : a) {
        out.add(feeRule(item));
      }
    }
    return out;
  }

  private static Json feesFee(Vectors.Case c) {
    return Json.obj(
        "fee", moneyJson(feeRule(c.input().get("rule")).fee(money(c.input().get("amount")))));
  }

  private static Json feesQuote(Vectors.Case c) {
    Json.Obj input = c.input();
    Schedule schedule = new Schedule();
    Json.Obj raw = input.objectOrEmpty("schedule");
    feeRules(raw.get("gateway")).forEach(schedule::gateway);
    feeRules(raw.get("commission")).forEach(schedule::commission);
    feeRules(raw.get("surcharge")).forEach(schedule::surcharge);
    Money amount = money(input.get("amount"));
    String method = input.string("method", "");
    String provider = str(input, "provider");
    Breakdown quote = schedule.quote(provider, amount, method, input.isTrue("paid_from_balance"));
    return Json.obj(
        "quote",
        toVector(quote),
        "surcharge",
        moneyJson(schedule.surchargeFor(provider, amount, method)));
  }

  /**
   * Drive a breaker step by step. cooldown is zero (half-open at once) or long (never during the
   * case); the clock is frozen.
   */
  private static Json circuitSequence(Vectors.Case c) {
    Json.Obj input = c.input();
    long cooldownMs =
        switch (str(input, "cooldown")) {
          case "zero" -> 0;
          case "long" -> 3_600_000;
          default ->
              throw new IllegalArgumentException("unknown cooldown " + str(input, "cooldown"));
        };
    long threshold = uint(str(input, "threshold"), 32);
    Instant frozenAt = Instant.parse("2026-12-18T12:00:00Z");
    Ctx frozen = Ctx.BACKGROUND.withClock(() -> frozenAt);
    Breaker breaker = new Breaker(threshold, cooldownMs);
    Json.Arr closed = new Json.Arr();
    Json.Arr steps = input.array("steps");
    for (Json raw : steps == null ? new Json.Arr() : steps) {
      Json.Obj step = raw instanceof Json.Obj o ? o : new Json.Obj();
      String owner = step.string("owner", "");
      String name = str(step, "gateway");
      String action = str(step, "do");
      switch (action) {
        case "record" ->
            breaker.record(
                frozen,
                owner,
                name,
                step.get("error") instanceof Json.Obj e ? CoreHandlers.testError(e) : null);
        case "check" -> closed.add(breaker.isClosed(frozen, owner, name));
        default -> throw new IllegalArgumentException("unknown step " + action);
      }
    }
    return Json.obj("closed", closed);
  }
}
