package io.github.engabdelrahmanmostafa.egypay.gateway;

import io.github.engabdelrahmanmostafa.egypay.json.Json;
import io.github.engabdelrahmanmostafa.egypay.json.JsonEncodable;

/** What the frontend does next after a checkout. */
public sealed interface Action extends JsonEncodable
    permits Action.Redirect,
        Action.Iframe,
        Action.HostedSession,
        Action.Lightbox,
        Action.ReferenceCode,
        Action.AwaitApproval {

  /** The action's type name. */
  String type();

  /** Send the payer to a URL. */
  record Redirect(String url) implements Action {
    @Override
    public String type() {
      return "redirect";
    }

    @Override
    public Json toJson() {
      return Json.obj("type", type(), "url", url);
    }
  }

  /** Embed a URL in an iframe. */
  record Iframe(String url) implements Action {
    @Override
    public String type() {
      return "iframe";
    }

    @Override
    public Json toJson() {
      return Json.obj("type", type(), "url", url);
    }
  }

  /** A provider-hosted session the frontend opens with a script. */
  record HostedSession(String sessionId, String url, String scriptUrl, String publicKey)
      implements Action {
    @Override
    public String type() {
      return "hosted_session";
    }

    @Override
    public Json toJson() {
      return Json.obj(
          "type", type(),
          "session_id", sessionId,
          "url", url,
          "script_url", scriptUrl,
          "public_key", publicKey);
    }
  }

  /** A provider lightbox opened by a script with parameters. */
  record Lightbox(String scriptUrl, Json.Obj params) implements Action {
    @Override
    public String type() {
      return "lightbox";
    }

    @Override
    public Json toJson() {
      return Json.obj("type", type(), "script_url", scriptUrl, "params", params);
    }
  }

  /** A code the payer pays at a counter or in an app. */
  record ReferenceCode(String code, String network, String expiresAt, String qrCode)
      implements Action {
    @Override
    public String type() {
      return "reference_code";
    }

    @Override
    public Json toJson() {
      return Json.obj(
          "type", type(),
          "code", code,
          "network", network,
          "expires_at", expiresAt,
          "qr_code", qrCode);
    }
  }

  /** The payer approves on another channel (a wallet app, a text message). */
  record AwaitApproval(String channel, String qrCode) implements Action {
    @Override
    public String type() {
      return "await_approval";
    }

    @Override
    public Json toJson() {
      return Json.obj("type", type(), "channel", channel, "qr_code", qrCode);
    }
  }

  static Action redirect(String url) {
    return new Redirect(url);
  }

  static Action iframe(String url) {
    return new Iframe(url);
  }

  static Action hostedSession(String sessionId, String url, String scriptUrl, String publicKey) {
    return new HostedSession(sessionId, url, scriptUrl, publicKey);
  }

  static Action lightbox(String scriptUrl, Json.Obj params) {
    return new Lightbox(scriptUrl, params);
  }

  static Action referenceCode(String code, String network, String expiresAt, String qrCode) {
    return new ReferenceCode(code, network, expiresAt, qrCode);
  }

  static Action awaitApproval(String channel, String qrCode) {
    return new AwaitApproval(channel, qrCode);
  }

  /** The URL the payer goes to, for redirect, iframe and hosted session actions; else null. */
  default String link() {
    return switch (this) {
      case Redirect r -> r.url();
      case Iframe i -> i.url();
      case HostedSession h -> h.url();
      default -> null;
    };
  }

  /** Parse an action's JSON form. */
  static Action parse(Json value) {
    if (!(value instanceof Json.Obj o)) {
      throw new IllegalArgumentException("an action must be an object");
    }
    String type = o.string("type", "");
    return switch (type) {
      case "redirect" -> new Redirect(o.string("url", ""));
      case "iframe" -> new Iframe(o.string("url", ""));
      case "hosted_session" ->
          new HostedSession(
              o.string("session_id", ""),
              o.string("url", ""),
              o.string("script_url"),
              o.string("public_key"));
      case "lightbox" -> new Lightbox(o.string("script_url", ""), o.objectOrEmpty("params"));
      case "reference_code" ->
          new ReferenceCode(
              o.string("code", ""),
              o.string("network", ""),
              o.string("expires_at"),
              o.string("qr_code"));
      case "await_approval" -> new AwaitApproval(o.string("channel", ""), o.string("qr_code"));
      default -> throw new IllegalArgumentException("unknown checkout action \"" + type + "\"");
    };
  }
}
