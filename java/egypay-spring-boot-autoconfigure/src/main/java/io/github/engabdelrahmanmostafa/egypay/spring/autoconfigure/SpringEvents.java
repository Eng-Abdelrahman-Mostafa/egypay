package io.github.engabdelrahmanmostafa.egypay.spring.autoconfigure;

import io.github.engabdelrahmanmostafa.egypay.EgypayEvent;
import io.github.engabdelrahmanmostafa.egypay.EventDispatcher;
import io.github.engabdelrahmanmostafa.egypay.gateway.Ctx;
import java.util.List;
import java.util.Set;
import org.springframework.context.ApplicationEventPublisher;

/**
 * Dispatches egypay's events to the application's {@link EventDispatcher} beans, then publishes
 * each one as a Spring application event (the event object itself: listen with
 * {@code @EventListener void on(EgypayEvent.PaymentSucceeded event)}). Payment events arrive after
 * the transaction that changed the payment committed; a listener's exception makes egypay's outbox
 * deliver the event again later.
 */
public final class SpringEvents implements EventDispatcher {
  private final List<EventDispatcher> dispatchers;
  private final ApplicationEventPublisher publisher;
  private final boolean publish;
  private final Set<String> excluded;

  public SpringEvents(
      List<EventDispatcher> dispatchers,
      ApplicationEventPublisher publisher,
      boolean publish,
      Set<String> excluded) {
    this.dispatchers = List.copyOf(dispatchers);
    this.publisher = publisher;
    this.publish = publish;
    this.excluded = Set.copyOf(excluded);
  }

  @Override
  public void dispatch(EgypayEvent event, Ctx ctx) {
    for (EventDispatcher d : dispatchers) {
      d.dispatch(event, ctx);
    }
    if (publish && !excluded.contains(event.name())) {
      publisher.publishEvent(event);
    }
  }
}
