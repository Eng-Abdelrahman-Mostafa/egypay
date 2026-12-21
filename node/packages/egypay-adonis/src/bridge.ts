/** egypay's events and logs into the application's emitter and logger. */
import type { EgypayEvent, EventDispatcher, Logger } from '@eng-abdelrahman-mostafa/egypay';

/** What egypay needs of the Adonis emitter. */
export interface EmitterLike {
  emit(event: abstract new (...args: never[]) => unknown, data: unknown): Promise<void>;
}

/** What egypay needs of the Adonis logger. */
export interface LoggerLike {
  debug(attrs: object, message: string): void;
  info(attrs: object, message: string): void;
  warn(attrs: object, message: string): void;
  error(attrs: object, message: string): void;
}

/**
 * Emits each egypay event on the emitter under its class (`emitter.on(PaymentSucceeded, …)`). A
 * listener's error propagates, so the outbox delivers the event again later; an emitter onError
 * handler that swallows errors makes every event count as delivered.
 */
export function emitterDispatcher(emitter: EmitterLike): EventDispatcher {
  return {
    async dispatch(event: EgypayEvent) {
      await emitter.emit(event.constructor as abstract new (...args: never[]) => unknown, event);
    },
  };
}

/** egypay's logger writing to logger. */
export function loggerBridge(logger: LoggerLike): Logger {
  return {
    debug: (message, attrs) => logger.debug(attrs ?? {}, message),
    info: (message, attrs) => logger.info(attrs ?? {}, message),
    warn: (message, attrs) => logger.warn(attrs ?? {}, message),
    error: (message, attrs) => logger.error(attrs ?? {}, message),
  };
}
