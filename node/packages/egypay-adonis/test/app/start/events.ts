import emitter from '@adonisjs/core/services/emitter';
import { PaymentSucceeded } from '../../../src/index.js';

/** The payments the application heard about. */
export const succeeded: string[] = [];

emitter.on(PaymentSucceeded, (event) => {
  succeeded.push(event.payment.reference);
});
