package io.github.engabdelrahmanmostafa.egypay.gateway;

/** The HTTP response a provider expects after a webhook. */
public record WebhookAck(int status, String contentType, String body) {

  /** {@code 200 application/json {"received":true}}. */
  public static WebhookAck defaults() {
    return new WebhookAck(200, "application/json", "{\"received\":true}");
  }
}
