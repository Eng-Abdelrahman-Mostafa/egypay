package io.github.engabdelrahmanmostafa.egypay.gateway;

/** What the transport got back. */
public record TransportResponse(int status, byte[] body) {}
