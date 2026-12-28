package io.github.engabdelrahmanmostafa.egypay.gateway;

import java.time.Duration;
import java.util.List;

/** A request egypay sends to a provider ({@code body} null when there is none). */
public record OutgoingRequest(
    String method,
    String url,
    List<Header> headers,
    byte[] body,
    String contentType,
    Duration timeout) {}
