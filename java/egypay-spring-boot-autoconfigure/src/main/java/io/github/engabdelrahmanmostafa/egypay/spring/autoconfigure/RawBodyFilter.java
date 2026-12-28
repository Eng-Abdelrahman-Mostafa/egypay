package io.github.engabdelrahmanmostafa.egypay.spring.autoconfigure;

import io.github.engabdelrahmanmostafa.egypay.Routes;
import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

/**
 * Reads the raw body of every request to egypay's routes before any other filter can (a filter
 * calling getParameter on a form POST would consume it), so webhook signatures are checked over the
 * exact bytes the provider sent. Later readers see the same bytes.
 */
public final class RawBodyFilter implements Filter {
  /** The request attribute holding the raw body. */
  public static final String ATTRIBUTE = RawBodyFilter.class.getName() + ".body";

  @Override
  public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
      throws IOException, ServletException {
    if (!(request instanceof HttpServletRequest http) || http.getAttribute(ATTRIBUTE) != null) {
      chain.doFilter(request, response);
      return;
    }
    byte[] body = read(http.getInputStream());
    http.setAttribute(ATTRIBUTE, body);
    chain.doFilter(new Cached(http, body), response);
  }

  /** The raw body of request: the bytes this filter kept, else read now. */
  public static byte[] body(HttpServletRequest request) throws IOException {
    if (request.getAttribute(ATTRIBUTE) instanceof byte[] body) {
      return body;
    }
    byte[] body = read(request.getInputStream());
    request.setAttribute(ATTRIBUTE, body);
    return body;
  }

  /** At most one byte more than egypay reads, so an oversized body is never buffered whole. */
  private static byte[] read(InputStream in) throws IOException {
    return in.readNBytes(Routes.MAX_BODY + 1);
  }

  private static final class Cached extends HttpServletRequestWrapper {
    private final byte[] body;

    Cached(HttpServletRequest request, byte[] body) {
      super(request);
      this.body = body;
    }

    @Override
    public ServletInputStream getInputStream() {
      ByteArrayInputStream in = new ByteArrayInputStream(body);
      return new ServletInputStream() {
        @Override
        public int read() {
          return in.read();
        }

        @Override
        public int read(byte[] b, int off, int len) {
          return in.read(b, off, len);
        }

        @Override
        public boolean isFinished() {
          return in.available() == 0;
        }

        @Override
        public boolean isReady() {
          return true;
        }

        @Override
        public void setReadListener(ReadListener listener) {
          throw new UnsupportedOperationException("egypay's cached body is read synchronously");
        }
      };
    }

    @Override
    public BufferedReader getReader() {
      String encoding = getCharacterEncoding();
      return new BufferedReader(
          new InputStreamReader(
              new ByteArrayInputStream(body),
              encoding == null
                  ? StandardCharsets.UTF_8
                  : java.nio.charset.Charset.forName(encoding)));
    }
  }
}
