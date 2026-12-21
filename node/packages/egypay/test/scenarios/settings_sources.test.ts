/** Port of go/settings_sources_test.go. */
import { describe, expect, it } from 'vitest';
import { defaultConfig } from '../../src/config.js';
import { SettingsGroup } from '../../src/egypay-settings.js';
import { background } from '../../src/gateway/ctx.js';
import { valueText } from '../../src/gateway/json.js';
import { CENTRAL_OWNER } from '../../src/gateway/scope.js';
import { Egypay } from '../../src/manager.js';
import { StaticTenants } from '../../src/scope.js';
import { MemoryProvider, newMemoryProvider, type Provider, type Values } from '../../src/settings/credentials.js';
import { envSettingsFrom, newCachedSettings } from '../../src/settings-sources.js';

describe('settings sources', () => {
  it('env settings read central, locked and tenant values', async () => {
    const env = envSettingsFrom({
      EGYPAY__CURRENCY: 'SAR',
      EGYPAY__LOCKED__MODE: 'live',
      EGYPAY__MODE: 'sandbox',
      EGYPAY__ROUTE: '["paymob","kashier"]',
      EGYPAY__TENANT_ACME__FEE: '15',
      EGYPAY_DEFAULT: 'paymob',
      OTHER__CURRENCY: 'USD',
    });
    const ctx = background;
    const central = await env.load(ctx, CENTRAL_OWNER, 'egypay');
    expect(central.get('currency')).toEqual({ value: 'SAR', locked: false });
    expect(central.get('mode'), 'a locked value wins over the plain one').toEqual({ value: 'live', locked: true });
    const route = central.get('route')?.value;
    expect(Array.isArray(route) && route.length === 2, 'JSON values are parsed').toBe(true);
    expect(central.has('tenant_acme__fee'), 'tenant values stay out of central values').toBe(false);
    expect(central.size, 'configuration variables stay out of central values').toBe(3);
    const acme = await env.load(ctx, 'acme', 'egypay');
    expect(acme.size).toBe(1);
    expect(valueText(acme.get('fee')?.value)).toBe('15');
  });

  it('tenant data is the default settings provider under tenancy', async () => {
    const e = new Egypay(defaultConfig());
    expect(e.settingsProviders().length, 'without tenancy there is no default provider').toBe(0);
    e.setTenancy(new StaticTenants({ acme: { default: 'kashier' } }));
    const providers = e.settingsProviders();
    expect(providers.length).toBe(1);
    const ctx = background;
    const values = await providers[0]!.load(ctx, 'acme', SettingsGroup);
    expect(values.get('default')?.value).toBe('kashier');
    expect((await providers[0]!.load(ctx, CENTRAL_OWNER, SettingsGroup)).size, 'central lookups get nothing').toBe(0);
    expect((await providers[0]!.load(ctx, 'nobody', SettingsGroup)).size, 'an unknown tenant has nothing').toBe(0);
    expect((await providers[0]!.load(ctx, 'acme', 'shop')).size, 'other groups get nothing').toBe(0);
    e.setSettingsProviders(newMemoryProvider());
    expect(e.settingsProviders().length).toBe(1);
    expect(e.settingsProviders()[0], 'registered providers replace the default').toBeInstanceOf(MemoryProvider);
  });

  it('cached settings reuse answers until forgotten', async () => {
    let loads = 0;
    const inner: Provider = {
      load(): Values {
        loads++;
        return new Map([['mode', { value: 'live', locked: false }]]);
      },
    };
    const cached = newCachedSettings(inner);
    const ctx = background;
    for (let i = 0; i < 3; i++) {
      const v = await cached.load(ctx, 'acme', 'egypay');
      expect(v.get('mode')?.value).toBe('live');
    }
    expect(loads).toBe(1);
    await cached.load(ctx, CENTRAL_OWNER, 'egypay');
    cached.forget('acme');
    await cached.load(ctx, 'acme', 'egypay');
    await cached.load(ctx, CENTRAL_OWNER, 'egypay');
    expect(loads, 'forgetting one owner keeps the others').toBe(3);
    cached.ttl(1);
    await new Promise((resolve) => setTimeout(resolve, 5));
    await cached.load(ctx, CENTRAL_OWNER, 'egypay');
    expect(loads, 'an expired answer is reloaded').toBe(4);
    cached.forgetAll();
  });
});
