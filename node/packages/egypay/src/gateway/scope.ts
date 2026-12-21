import { errConfig } from './errors.js';

/** Which owner's payments an API call acts on: the current one, central, or a tenant. */
export class Scope {
  private constructor(
    readonly kind: 'current' | 'central' | 'tenant',
    readonly tenant: string = '',
  ) {}

  static readonly current = new Scope('current');
  static readonly central = new Scope('central');

  static tenant(id: string): Scope {
    return new Scope('tenant', id);
  }

  /** Parse `central`, `current` (or empty) or `tenant:<id>`. */
  static parse(value: string): Scope {
    const v = value.trim();
    if (v === 'central') return Scope.central;
    if (v === 'current' || v === '') return Scope.current;
    if (v.startsWith('tenant:') && v.slice(7).trim() !== '') return Scope.tenant(v.slice(7).trim());
    throw errConfig(`unknown scope \`${v}\` (central, current or tenant:<id>)`);
  }

  isCurrent(): boolean {
    return this.kind === 'current';
  }

  isCentral(): boolean {
    return this.kind === 'central';
  }

  /** The tenant id, when this is a tenant scope. */
  tenantId(): string | undefined {
    return this.kind === 'tenant' ? this.tenant : undefined;
  }

  toString(): string {
    return this.kind === 'tenant' ? 'tenant:' + this.tenant : this.kind;
  }
}

/** The owner of a row, as stored in `tenant_id`: '' for central. */
export type Owner = string;
export const CENTRAL_OWNER: Owner = '';
