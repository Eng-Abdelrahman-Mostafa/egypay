import type { ConfigKeys, Gateway } from '../gateway/index.js';
import { constructors as fake } from './fake.js';
import { constructors as fawaterak } from './fawaterak.js';
import { constructors as fawry } from './fawry.js';
import { constructors as geidea } from './geidea.js';
import { constructors as kashier } from './kashier.js';
import { constructors as myfatoorah } from './myfatoorah.js';
import { constructors as opay } from './opay.js';
import { constructors as paymob } from './paymob.js';
import { constructors as paypal } from './paypal.js';
import { constructors as paysky } from './paysky.js';
import { constructors as paytabs } from './paytabs.js';
import { constructors as stripe } from './stripe.js';
import { constructors as xpay } from './xpay.js';

/** The built-in drivers, in the order they are listed. */
export const driverNames: string[] = [
  'paymob', 'paymob_legacy', 'fawry', 'kashier', 'geidea', 'paysky', 'opay', 'fawaterak',
  'paytabs', 'xpay', 'myfatoorah', 'stripe', 'paypal', 'fake',
];

const registry = new Map<string, () => Gateway>(
  Object.entries({
    ...paymob, ...fawry, ...kashier, ...geidea, ...paysky, ...opay, ...fawaterak, ...paytabs,
    ...xpay, ...myfatoorah, ...stripe, ...paypal, ...fake,
  }),
);

/** Register a custom driver (or replace a built-in one). */
export function registerDriver(name: string, build: () => Gateway): void {
  registry.set(name, build);
  if (!driverNames.includes(name)) driverNames.push(name);
}

/** Every registered driver, in order. */
export function builtInDrivers(): Gateway[] {
  return driverNames.flatMap((name) => {
    const build = registry.get(name);
    return build ? [build()] : [];
  });
}

/** A driver by name. */
export function lookupDriver(name: string): Gateway | undefined {
  return registry.get(name)?.();
}

/** The config keys a driver reads. */
export function driverConfigKeys(name: string): ConfigKeys {
  return lookupDriver(name)?.configKeys() ?? { secrets: [], options: [], required: [] };
}
