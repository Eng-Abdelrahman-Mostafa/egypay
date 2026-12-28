package io.github.engabdelrahmanmostafa.egypay.gateway;

/**
 * A request that got no answer: refused, DNS, timeout, reset. {@code connected}: the connection
 * was established, so the provider may have acted.
 */
public final class TransportException extends Exception {
  private static final long serialVersionUID = 1L;

  private final boolean timeout;
  private final boolean connected;

  public TransportException(String message, boolean timeout, boolean connected) {
    super(message);
    this.timeout = timeout;
    this.connected = connected;
  }

  public TransportException(String message) {
    this(message, false, false);
  }

  public boolean timeout() {
    return timeout;
  }

  public boolean connected() {
    return connected;
  }
}
