/**
 * The egypay service provider: the `Egypay` singleton (container binding `egypay`, class
 * `Egypay`) on the application's database, events and logger, and egypay's routes.
 */
import type { ApplicationService } from '@adonisjs/core/types';
import knexFactory, { type Knex } from 'knex';
import { Database, Egypay } from '@eng-abdelrahman-mostafa/egypay';
import { type EmitterLike, type LoggerLike, emitterDispatcher, loggerBridge } from '../bridge.js';
import { type DatabaseOption, type EgypayConfig, current, resolveConfig, setResolved } from '../define_config.js';
import { admittedActor, bodyparserEncodings, registerEgypayRoutes } from '../routes.js';
import '../types.js';

/** What egypay needs of Lucid's database service. */
interface LucidLike {
  connection(name?: string): { getWriteClient(): Knex };
}

export default class EgypayProvider {
  #owned: Knex | null = null;

  constructor(protected app: ApplicationService) {}

  #settings(): EgypayConfig {
    return this.app.config.get<EgypayConfig>('egypay', {});
  }

  register(): void {
    const settings = this.#settings();
    const config = resolveConfig(settings);
    setResolved(settings, config);
    this.app.container.singleton(Egypay, async (resolver) => {
      const e = new Egypay(config);
      const knex = await this.#database(settings.database, resolver);
      if (knex !== null) e.setDatabase(new Database(knex));
      if (settings.events !== false) e.setEvents(emitterDispatcher((await resolver.make('emitter')) as unknown as EmitterLike));
      if (settings.logger !== false) e.setLogger(loggerBridge((await resolver.make('logger')) as unknown as LoggerLike));
      if (settings.tenancy !== undefined) e.setTenancy(settings.tenancy);
      if (settings.credentials !== undefined) e.resolveCredentialsWith(settings.credentials);
      if (settings.queue !== undefined) e.setQueue(settings.queue);
      // The routing admin routes admit the actor the route's authorize hook named.
      e.setRoutingAdminGate((_request, ctx) => admittedActor(ctx));
      await settings.configure?.(e, this.app);
      return e;
    });
    this.app.container.alias('egypay', Egypay);
  }

  async #database(option: DatabaseOption | undefined, resolver: { make(binding: string): Promise<unknown> }): Promise<Knex | null> {
    if (option === false) return null;
    if (option !== undefined && 'knex' in option) {
      const k = option.knex;
      if (typeof k === 'function') return k as Knex;
      this.#owned = knexFactory(k as Knex.Config);
      return this.#owned;
    }
    const container = this.app.container as unknown as { hasBinding(name: string): boolean };
    if (!container.hasBinding('lucid.db')) return null;
    const db = (await resolver.make('lucid.db')) as LucidLike;
    return db.connection(option?.connection).getWriteClient();
  }

  async boot(): Promise<void> {
    const parsers = this.app.config.get<Record<string, { encoding?: string } | undefined>>('bodyparser', {});
    for (const section of ['json', 'form', 'raw']) {
      const encoding = parsers[section]?.encoding;
      if (typeof encoding === 'string') bodyparserEncodings.set(section, encoding);
    }
  }

  async start(): Promise<void> {
    const resolved = current();
    if (resolved === null || resolved.settings.routes === false || !resolved.config.routes) return;
    registerEgypayRoutes(await this.app.container.make('router'), resolved.settings.routes ?? {});
  }

  async shutdown(): Promise<void> {
    const owned = this.#owned;
    this.#owned = null;
    if (owned !== null) await owned.destroy();
  }
}
