package io.github.engabdelrahmanmostafa.egypay.testing;

import io.github.engabdelrahmanmostafa.egypay.EgypayEvent;
import io.github.engabdelrahmanmostafa.egypay.EventDispatcher;
import io.github.engabdelrahmanmostafa.egypay.gateway.Ctx;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Records the events egypay dispatches. It is an {@link EventDispatcher}; {@link #failOn} makes it
 * fail events of a class, to test redelivery.
 */
public final class Recorder implements EventDispatcher {
  private final List<EgypayEvent> events = new ArrayList<>();
  private final Map<Class<?>, RuntimeException> fail = new ConcurrentHashMap<>();

  @Override
  public void dispatch(EgypayEvent event, Ctx ctx) {
    for (Map.Entry<Class<?>, RuntimeException> e : fail.entrySet()) {
      if (e.getKey().isInstance(event)) {
        throw e.getValue();
      }
    }
    synchronized (events) {
      events.add(event);
    }
  }

  /** Make events of type fail with error (null stops failing them). */
  public void failOn(Class<? extends EgypayEvent> type, RuntimeException error) {
    if (error == null) {
      fail.remove(type);
    } else {
      fail.put(type, error);
    }
  }

  /** Every recorded event, in order. */
  public List<EgypayEvent> all() {
    synchronized (events) {
      return List.copyOf(events);
    }
  }

  /** Forget the recorded events. */
  public void reset() {
    synchronized (events) {
      events.clear();
    }
  }

  /** The recorded events of type. */
  public <T extends EgypayEvent> List<T> of(Class<T> type) {
    List<T> out = new ArrayList<>();
    for (EgypayEvent e : all()) {
      if (type.isInstance(e)) {
        out.add(type.cast(e));
      }
    }
    return out;
  }

  /** How many events of type were recorded. */
  public int count(Class<? extends EgypayEvent> type) {
    return of(type).size();
  }
}
