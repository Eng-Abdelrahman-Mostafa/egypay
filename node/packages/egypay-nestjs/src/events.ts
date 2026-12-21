/** egypay's events and logs in Nest: the options' callback, @nestjs/event-emitter and Nest's Logger. */
import { Logger as NestLogger } from '@nestjs/common';
import type { ModuleRef } from '@nestjs/core';
import type { Ctx, EgypayEvent, EventDispatcher, Logger } from '@eng-abdelrahman-mostafa/egypay';
import type { EgypayModuleOptions } from './options.js';

/** The event name an egypay event is emitted under (`egypay.PaymentSucceeded`…). */
export function eventName(event: EgypayEvent | string): string {
  return 'egypay.' + (typeof event === 'string' ? event : event.name);
}

interface Emitter {
  emitAsync(event: string, ...values: unknown[]): Promise<unknown[]>;
}

/**
 * Sends every event to the options' callback, then emits it through EventEmitter2 (when
 * @nestjs/event-emitter is installed and its module imported). A failing listener fails the
 * dispatch, so the outbox delivers the event again later.
 */
export class NestEventDispatcher implements EventDispatcher {
  readonly #callback: EventDispatcher | null;
  readonly #moduleRef: ModuleRef | null;
  #emitter: Emitter | null | undefined;

  constructor(options: EgypayModuleOptions, moduleRef: ModuleRef | null) {
    const events = options.events;
    this.#callback = events === undefined ? null : typeof events === 'function' ? { dispatch: events } : events;
    this.#moduleRef = options.eventEmitter === false ? null : moduleRef;
    this.#emitter = options.eventEmitter === false ? null : undefined;
  }

  async dispatch(event: EgypayEvent, ctx: Ctx): Promise<void> {
    if (this.#callback !== null) await this.#callback.dispatch(event, ctx);
    const emitter = await this.#resolveEmitter();
    if (emitter !== null) await emitter.emitAsync(eventName(event), event, ctx);
  }

  /** EventEmitter2 from the application, looked up once (null when it is not there). */
  async #resolveEmitter(): Promise<Emitter | null> {
    if (this.#emitter !== undefined) return this.#emitter;
    let emitter: Emitter | null = null;
    if (this.#moduleRef !== null) {
      try {
        const { EventEmitter2 } = await import('@nestjs/event-emitter');
        emitter = this.#moduleRef.get(EventEmitter2, { strict: false }) as Emitter;
      } catch {
        emitter = null;
      }
    }
    this.#emitter = emitter;
    return emitter;
  }
}

/** egypay's logger on Nest's Logger. */
export function nestLogger(context = 'Egypay'): Logger {
  const logger = new NestLogger(context);
  const text = (message: string, attrs?: Record<string, unknown>) =>
    attrs === undefined || Object.keys(attrs).length === 0 ? message : `${message} ${JSON.stringify(attrs, (_key, value: unknown) => (typeof value === 'bigint' ? value.toString() : value))}`;
  return {
    debug: (message, attrs) => logger.debug(text(message, attrs)),
    info: (message, attrs) => logger.log(text(message, attrs)),
    warn: (message, attrs) => logger.warn(text(message, attrs)),
    error: (message, attrs) => logger.error(text(message, attrs)),
  };
}
