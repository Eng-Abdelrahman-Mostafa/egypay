package io.github.engabdelrahmanmostafa.egypay.gateway;

/** Sends provider requests. Replace it in tests (see {@code testing.FakeTransport}). */
@FunctionalInterface
public interface Transport {
  TransportResponse send(Ctx ctx, OutgoingRequest request) throws TransportException;
}
