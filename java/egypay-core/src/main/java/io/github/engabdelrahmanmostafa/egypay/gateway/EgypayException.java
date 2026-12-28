package io.github.engabdelrahmanmostafa.egypay.gateway;

import io.github.engabdelrahmanmostafa.egypay.json.Wire;
import java.util.Set;

/**
 * Every error egypay surfaces: one closed {@link Code} plus the details that code carries
 * (spec/behaviour/errors.md). Unchecked, like the other ports' errors.
 */
public final class EgypayException extends RuntimeException {
  private static final long serialVersionUID = 1L;

  /** The closed error codes. */
  public enum Code implements Wire {
    UNKNOWN_DRIVER("unknown_driver"),
    NOT_CONFIGURED("not_configured"),
    INVALID_REQUEST("invalid_request"),
    UNSUPPORTED("unsupported"),
    PROVIDER("provider"),
    HTTP("http"),
    CIRCUIT_OPEN("circuit_open"),
    UNAVAILABLE("unavailable"),
    DECODE("decode"),
    MISSING_SIGNATURE("missing_signature"),
    INVALID_SIGNATURE("invalid_signature"),
    STALE_CALLBACK("stale_callback"),
    NOT_FOUND("not_found"),
    IDEMPOTENCY_CONFLICT("idempotency_conflict"),
    REFUND_EXCEEDS_PAID("refund_exceeds_paid"),
    INVALID_STATE("invalid_state"),
    CONFIG("config"),
    FX("fx"),
    NOT_ALLOWED("not_allowed"),
    NO_GATEWAY("no_gateway"),
    FRAMEWORK("framework"),
    DATABASE("database");

    private final String wire;

    Code(String wire) {
      this.wire = wire;
    }

    @Override
    public String wire() {
      return wire;
    }

    /** The code of a wire name, or null. */
    public static Code of(String wire) {
      for (Code c : values()) {
        if (c.wire.equals(wire)) {
          return c;
        }
      }
      return null;
    }
  }

  private static final Set<Integer> IN_DOUBT_4XX = Set.of(408, 409, 425, 429);

  private final Code code;
  private final String driver;
  private final String detail;
  private final String missing;
  private final String operation;
  private final int status;
  private final String providerCode;
  private final boolean timeout;
  private final boolean connected;
  private final String fxCode;
  private final String reference;
  private final String state;
  private final String action;
  private final String requested;
  private final String refundable;
  private final boolean retryable;

  private EgypayException(Builder b) {
    super(describe(b), b.cause);
    this.code = b.code;
    this.driver = b.driver;
    this.detail = b.message;
    this.missing = b.missing;
    this.operation = b.operation;
    this.status = b.status;
    this.providerCode = b.providerCode;
    this.timeout = b.timeout;
    this.connected = b.connected;
    this.fxCode = b.fxCode;
    this.reference = b.reference;
    this.state = b.state;
    this.action = b.action;
    this.requested = b.requested;
    this.refundable = b.refundable;
    this.retryable = b.retryable;
  }

  /** A builder for any error. */
  public static Builder builder(Code code) {
    return new Builder(code);
  }

  /** Builds an {@link EgypayException}. */
  public static final class Builder {
    private final Code code;
    private String driver = "";
    private String message = "";
    private String missing = "";
    private String operation = "";
    private int status;
    private String providerCode = "";
    private boolean timeout;
    private boolean connected;
    private String fxCode = "";
    private String reference = "";
    private String state = "";
    private String action = "";
    private String requested = "";
    private String refundable = "";
    private boolean retryable;
    private Throwable cause;

    private Builder(Code code) {
      this.code = code;
    }

    public Builder driver(String v) {
      driver = nz(v);
      return this;
    }

    public Builder message(String v) {
      message = nz(v);
      return this;
    }

    public Builder missing(String v) {
      missing = nz(v);
      return this;
    }

    public Builder operation(String v) {
      operation = nz(v);
      return this;
    }

    public Builder status(int v) {
      status = v;
      return this;
    }

    public Builder providerCode(String v) {
      providerCode = nz(v);
      return this;
    }

    public Builder timeout(boolean v) {
      timeout = v;
      return this;
    }

    public Builder connected(boolean v) {
      connected = v;
      return this;
    }

    public Builder fxCode(String v) {
      fxCode = nz(v);
      return this;
    }

    public Builder reference(String v) {
      reference = nz(v);
      return this;
    }

    public Builder state(String v) {
      state = nz(v);
      return this;
    }

    public Builder action(String v) {
      action = nz(v);
      return this;
    }

    public Builder requested(String v) {
      requested = nz(v);
      return this;
    }

    public Builder refundable(String v) {
      refundable = nz(v);
      return this;
    }

    public Builder retryable(boolean v) {
      retryable = v;
      return this;
    }

    public Builder cause(Throwable v) {
      cause = v;
      return this;
    }

    public EgypayException build() {
      return new EgypayException(this);
    }

    private static String nz(String v) {
      return v == null ? "" : v;
    }
  }

  private static String describe(Builder b) {
    return switch (b.code) {
      case UNKNOWN_DRIVER -> "payment driver `" + b.driver + "` is not registered";
      case NOT_CONFIGURED ->
          "payment driver `" + b.driver + "` is not configured: `" + b.missing + "` is missing";
      case INVALID_REQUEST -> "invalid payment request: " + b.message;
      case UNSUPPORTED ->
          "payment driver `" + b.driver + "` does not support `" + b.operation + "`";
      case PROVIDER ->
          "payment provider `"
              + b.driver
              + "` refused the request"
              + (b.providerCode.isEmpty() ? "" : " (" + b.providerCode + ")")
              + ": "
              + b.message;
      case HTTP -> "payment provider `" + b.driver + "` could not be reached: " + b.message;
      case CIRCUIT_OPEN ->
          "payment driver `" + b.driver + "` is temporarily unavailable (circuit open)";
      case UNAVAILABLE -> "payment driver `" + b.driver + "` is not available: " + b.message;
      case DECODE -> "unexpected response from `" + b.driver + "`: " + b.message;
      case MISSING_SIGNATURE -> "the `" + b.driver + "` callback is not signed";
      case INVALID_SIGNATURE -> "the `" + b.driver + "` callback signature is invalid";
      case STALE_CALLBACK -> "the `" + b.driver + "` callback is too old or from the future";
      case NOT_FOUND -> "payment `" + b.reference + "` was not found";
      case IDEMPOTENCY_CONFLICT ->
          "idempotency key `" + b.message + "` was already used for a different request";
      case REFUND_EXCEEDS_PAID ->
          "cannot refund " + b.requested + ": only " + b.refundable + " is refundable";
      case INVALID_STATE ->
          "payment `" + b.reference + "` is " + b.state + " and cannot be " + b.action;
      case CONFIG -> "egypay is misconfigured: " + b.message;
      case FX -> "currency conversion failed: " + b.fxCode;
      case NOT_ALLOWED ->
          "`"
              + b.driver
              + "` is not allowed for this payment by the routing rules"
              + (b.message.isEmpty() ? "" : " (" + b.message + ")");
      case NO_GATEWAY -> "no gateway can take this payment under the routing rules";
      default -> b.message;
    };
  }

  // ---------------------------------------------------------------------------------------------
  // Accessors

  public Code code() {
    return code;
  }

  public String driver() {
    return driver;
  }

  /** The free-text detail (the message argument), not the full message. */
  public String detail() {
    return detail;
  }

  public String missing() {
    return missing;
  }

  public String operation() {
    return operation;
  }

  /** The provider's HTTP status (0 when unknown). */
  public int status() {
    return status;
  }

  public String providerCode() {
    return providerCode;
  }

  public boolean timeout() {
    return timeout;
  }

  public boolean connected() {
    return connected;
  }

  public String fxCode() {
    return fxCode;
  }

  public String reference() {
    return reference;
  }

  public String state() {
    return state;
  }

  public String action() {
    return action;
  }

  public String requested() {
    return requested;
  }

  public String refundable() {
    return refundable;
  }

  public boolean retryable() {
    return retryable;
  }

  /** Whether this error has the code. */
  public boolean is(Code c) {
    return code == c;
  }

  /** The code as written in vectors and stored rows ({@code fx:<code>} for conversions). */
  public String codeString() {
    return code == Code.FX ? "fx:" + fxCode : code.wire();
  }

  /**
   * The provider may have acted: the attempt stays open and is inquired, never retried elsewhere.
   */
  public boolean isAmbiguous() {
    return switch (code) {
      case HTTP -> connected || timeout;
      case DECODE -> true;
      case PROVIDER -> status != 0 && (status >= 500 || IN_DOUBT_4XX.contains(status));
      default -> false;
    };
  }

  /** The attempt certainly did nothing at the provider: the next gateway may be tried. */
  public boolean allowsFailover() {
    return switch (code) {
      case UNKNOWN_DRIVER,
          NOT_CONFIGURED,
          UNSUPPORTED,
          INVALID_REQUEST,
          CIRCUIT_OPEN,
          FX,
          UNAVAILABLE ->
          true;
      case HTTP -> !connected && !timeout;
      case PROVIDER -> status >= 400 && status < 500 && !IN_DOUBT_4XX.contains(status);
      default -> false;
    };
  }

  /** Counts toward the circuit breaker. */
  public boolean isOutage() {
    return switch (code) {
      case HTTP -> true;
      case PROVIDER -> status >= 500;
      default -> false;
    };
  }

  public boolean isSignatureFailure() {
    return code == Code.MISSING_SIGNATURE
        || code == Code.INVALID_SIGNATURE
        || code == Code.STALE_CALLBACK;
  }

  /** The HTTP status a webhook delivery that failed with this error is answered with. */
  public int webhookStatus() {
    return switch (code) {
      case UNKNOWN_DRIVER, NOT_FOUND -> 404;
      case MISSING_SIGNATURE, INVALID_SIGNATURE, STALE_CALLBACK, NOT_CONFIGURED -> 401;
      case INVALID_REQUEST, DECODE, UNSUPPORTED, UNAVAILABLE -> 400;
      case CIRCUIT_OPEN, HTTP -> 503;
      case FX, NO_GATEWAY -> 422;
      case NOT_ALLOWED -> 403;
      case IDEMPOTENCY_CONFLICT, INVALID_STATE -> 409;
      default -> 500;
    };
  }

  /** Same as {@link #webhookStatus()}: the HTTP status for this error. */
  public int statusCode() {
    return webhookStatus();
  }

  // ---------------------------------------------------------------------------------------------
  // Factories

  /** Any throwable as an egypay error (foreign errors become {@code framework}). */
  public static EgypayException of(Throwable error) {
    if (error instanceof EgypayException e) {
      return e;
    }
    return builder(Code.FRAMEWORK).message(String.valueOf(error.getMessage())).cause(error).build();
  }

  /** Whether a throwable is an egypay error with this code. */
  public static boolean isCode(Throwable error, Code code) {
    return error instanceof EgypayException e && e.code == code;
  }

  public static EgypayException unknownDriver(String driver) {
    return builder(Code.UNKNOWN_DRIVER).driver(driver).build();
  }

  public static EgypayException notConfigured(String driver, String missing) {
    return builder(Code.NOT_CONFIGURED).driver(driver).missing(missing).build();
  }

  public static EgypayException invalidRequest(String message) {
    return builder(Code.INVALID_REQUEST).message(message).build();
  }

  public static EgypayException unsupported(String driver, Operation operation) {
    return unsupported(driver, operation.wire());
  }

  public static EgypayException unsupported(String driver, String operation) {
    return builder(Code.UNSUPPORTED).driver(driver).operation(operation).build();
  }

  public static EgypayException provider(
      String driver, int status, String providerCode, String message) {
    return builder(Code.PROVIDER)
        .driver(driver)
        .status(status)
        .providerCode(providerCode)
        .message(message)
        .build();
  }

  public static EgypayException http(
      String driver, String message, boolean timeout, boolean connected) {
    return builder(Code.HTTP)
        .driver(driver)
        .message(message)
        .timeout(timeout)
        .connected(connected)
        .build();
  }

  public static EgypayException connectionRefused(String driver) {
    return http(driver, "connection refused", false, false);
  }

  public static EgypayException timedOut(String driver) {
    return http(driver, "operation timed out", true, true);
  }

  public static EgypayException circuitOpen(String driver) {
    return builder(Code.CIRCUIT_OPEN).driver(driver).build();
  }

  public static EgypayException unavailable(String driver, String reason) {
    return builder(Code.UNAVAILABLE).driver(driver).message(reason).build();
  }

  public static EgypayException decode(String driver, String message) {
    return builder(Code.DECODE).driver(driver).message(message).build();
  }

  public static EgypayException missingSignature(String driver) {
    return builder(Code.MISSING_SIGNATURE).driver(driver).build();
  }

  public static EgypayException invalidSignature(String driver) {
    return builder(Code.INVALID_SIGNATURE).driver(driver).build();
  }

  public static EgypayException staleCallback(String driver) {
    return builder(Code.STALE_CALLBACK).driver(driver).build();
  }

  public static EgypayException notFound(String reference) {
    return builder(Code.NOT_FOUND).reference(reference).build();
  }

  public static EgypayException idempotencyConflict(String key) {
    return builder(Code.IDEMPOTENCY_CONFLICT).message(key).build();
  }

  public static EgypayException refundExceedsPaid(String requested, String refundable) {
    return builder(Code.REFUND_EXCEEDS_PAID).requested(requested).refundable(refundable).build();
  }

  public static EgypayException invalidState(String reference, String status, String action) {
    return builder(Code.INVALID_STATE).reference(reference).state(status).action(action).build();
  }

  public static EgypayException config(String message) {
    return builder(Code.CONFIG).message(message).build();
  }

  public static EgypayException fx(String fxCode) {
    return builder(Code.FX).fxCode(fxCode).build();
  }

  public static EgypayException notAllowed(String gateway, String reason) {
    return builder(Code.NOT_ALLOWED).driver(gateway).message(reason).build();
  }

  public static EgypayException noGateway() {
    return builder(Code.NO_GATEWAY).build();
  }

  public static EgypayException framework(String message) {
    return builder(Code.FRAMEWORK).message(message).build();
  }

  public static EgypayException framework(String message, Throwable cause) {
    return builder(Code.FRAMEWORK).message(message).cause(cause).build();
  }

  public static EgypayException database(Throwable cause, boolean retryable) {
    return builder(Code.DATABASE)
        .message(cause == null ? "" : String.valueOf(cause.getMessage()))
        .retryable(retryable)
        .cause(cause)
        .build();
  }
}
