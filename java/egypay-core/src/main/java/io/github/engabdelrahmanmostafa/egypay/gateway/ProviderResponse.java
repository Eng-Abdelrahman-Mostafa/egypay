package io.github.engabdelrahmanmostafa.egypay.gateway;

import io.github.engabdelrahmanmostafa.egypay.json.Json;

/**
 * A provider's answer: the status, the body decoded as JSON (a JSON string of the text when it
 * isn't JSON, see {@link #isJson()}), and the text.
 */
public record ProviderResponse(int status, Json body, String text, boolean isJson) {

  public boolean successful() {
    return status >= 200 && status < 300;
  }
}
