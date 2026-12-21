/** Container bindings egypay adds. */
import type { Egypay } from '@eng-abdelrahman-mostafa/egypay';

declare module '@adonisjs/core/types' {
  interface ContainerBindings {
    egypay: Egypay;
  }
}

export type { Egypay };
