package io.github.engabdelrahmanmostafa.egypay.spring.autoconfigure.app;

import io.github.engabdelrahmanmostafa.egypay.EgypayEvent;
import io.github.engabdelrahmanmostafa.egypay.spring.autoconfigure.EgypayCustomizer;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.event.EventListener;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.stereotype.Component;

/** An application using the starter, as an application would. */
@SpringBootApplication(proxyBeanMethods = false)
public class TestApplication {

  /** Two users: one may use the routing admin routes, one may not. */
  @Bean
  InMemoryUserDetailsManager users() {
    return new InMemoryUserDetailsManager(
        User.withUsername("admin").password("{noop}secret").roles("EGYPAY_ADMIN").build(),
        User.withUsername("user").password("{noop}secret").roles("USER").build());
  }

  /** A form-encoded test gateway next to the built-in drivers. */
  @Bean
  EgypayCustomizer formGateway() {
    return e -> e.extendAs(FormGateway.NAME, new FormGateway());
  }

  /** Records the egypay events the application receives as Spring events. */
  @Component
  public static class Events {
    public final List<EgypayEvent> seen = new CopyOnWriteArrayList<>();
    public final AtomicBoolean failNext = new AtomicBoolean();

    @EventListener
    public void on(EgypayEvent.PaymentSucceeded event) {
      if (failNext.compareAndSet(true, false)) {
        throw new IllegalStateException("listener down");
      }
      seen.add(event);
    }

    public long succeeded(String reference) {
      return seen.stream()
          .filter(
              e ->
                  e instanceof EgypayEvent.PaymentSucceeded s
                      && s.payment().reference().equals(reference))
          .count();
    }
  }
}
