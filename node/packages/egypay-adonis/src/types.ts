/** Container bindings egypay adds. */
import type { Egypay } from 'egypay';

declare module '@adonisjs/core/types' {
  interface ContainerBindings {
    egypay: Egypay;
  }
}

export type { Egypay };
