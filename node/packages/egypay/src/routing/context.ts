/**
 * What rules are evaluated against: the RoutingContext an application builds for a checkout, and
 * the customer's country resolved from CountrySignals.
 *
 * egypay never reads request headers on its own: the application passes what it knows. An IP
 * country header is only worth something behind the edge that sets it, and only when the origin
 * accepts traffic from that edge alone (countrySignalsFromHeaders).
 */
import type { CheckoutRequest } from '../gateway/checkout.js';
import { errInvalidRequest } from '../gateway/errors.js';
import { JsonNumber, isObject, toValue, type Json } from '../gateway/json.js';
import { parseCurrency, type Money } from '../gateway/money.js';
import { asciiEqualFold, asciiLower, asciiUpper, byteLength, dict, hasKey, parseInt64, sortedSet } from './ascii.js';

/** The signals a customer's country is resolved from. */
export interface CountrySignals {
  /** What the application knows (a profile setting, verified KYC). */
  explicit: string | null;
  /** The billing address's country. */
  billing: string | null;
  /** A trusted edge's IP country header (XX = unknown and T1 = Tor count as absent). */
  ip: string | null;
  /** An E.164 phone number (+20… → EG) or a country code. */
  phone: string | null;
}

/** No signals. */
export function emptyCountrySignals(): CountrySignals {
  return { explicit: null, billing: null, ip: null, phone: null };
}

/** An edge (CDN) that sets a country header. */
export type TrustedEdge = 'cloudflare' | 'vercel' | 'cloudfront';

/** Sets CF-IPCountry. */
export const EdgeCloudflare: TrustedEdge = 'cloudflare';
/** Sets X-Vercel-IP-Country. */
export const EdgeVercel: TrustedEdge = 'vercel';
/** Sets CloudFront-Viewer-Country. */
export const EdgeCloudFront: TrustedEdge = 'cloudfront';

/** The header the edge sets (lower case). */
export function trustedEdgeHeader(e: TrustedEdge): string {
  switch (e) {
    case EdgeVercel:
      return 'x-vercel-ip-country';
    case EdgeCloudFront:
      return 'cloudfront-viewer-country';
  }
  return 'cf-ipcountry';
}

/**
 * Reads the IP country from the one header edge sets. Call it only when the application runs
 * behind that edge and its origin accepts traffic from the edge alone: anyone reaching the origin
 * directly can send the header. headers are (name, value) pairs.
 */
export function countrySignalsFromHeaders(headers: readonly (readonly [string, string])[], edge: TrustedEdge): CountrySignals {
  const wanted = trustedEdgeHeader(edge);
  for (const [name, value] of headers) {
    if (asciiEqualFold(name, wanted)) return { ...emptyCountrySignals(), ip: value };
  }
  return emptyCountrySignals();
}

/** Which signal decided customer.country. */
export type CountrySource = 'explicit' | 'billing' | 'phone' | 'ip';

export const SourceExplicit: CountrySource = 'explicit';
export const SourceBilling: CountrySource = 'billing';
export const SourcePhone: CountrySource = 'phone';
export const SourceIP: CountrySource = 'ip';

/** Parses a wire name. */
export function parseCountrySource(text: string): CountrySource | undefined {
  switch (text) {
    case SourceExplicit:
    case SourceBilling:
    case SourcePhone:
    case SourceIP:
      return text;
  }
  return undefined;
}

/** The default precedence: explicit, billing, phone, IP. */
export const DefaultPrecedence: readonly CountrySource[] = [SourceExplicit, SourceBilling, SourcePhone, SourceIP];

/** The resolved country and where it came from; signals are kept as country codes only. */
export interface CountryResolution {
  /** customer.country, when any signal was well-formed. */
  value: string | null;
  /** The signal it came from. */
  source: CountrySource | null;
  /** Each signal, normalised (null when missing or malformed). */
  signals: Record<string, string | null>;
  /** The IP signal was T1 (Tor). */
  ip_anonymous: boolean;
}

/** An ISO 3166-1 alpha-2 code, upper-cased, or undefined when malformed or XX. */
export function normalizeCountry(text: string): string | undefined {
  const code = asciiUpper(text.trim());
  if (!/^[A-Z]{2}$/.test(code) || code === 'XX') return undefined;
  return code;
}

/**
 * The country of an E.164 number for calling codes that name one country (+1 is shared, so it is
 * never derived). A two-letter code is taken as it is.
 */
export function phoneCountry(phone: string): string | undefined {
  const trimmed = phone.trim();
  if (byteLength(trimmed) === 2) return normalizeCountry(trimmed);
  let rest: string;
  if (trimmed.startsWith('+')) rest = trimmed.slice(1);
  else if (trimmed.startsWith('00')) rest = trimmed.slice(2);
  else return undefined;
  const d = rest.replace(/[^0-9]/g, '');
  if (d.length < 7) return undefined;
  // Longest prefix first: three-digit codes, then two, then one.
  for (const length of [3, 2, 1]) {
    const prefix = d.slice(0, length);
    for (const [cc, country] of callingCodes) if (cc === prefix) return country;
  }
  return undefined;
}

/** Calling codes that belong to one country (ITU-T E.164 assignments). */
const callingCodes: readonly (readonly [string, string])[] = [
  ['20', 'EG'], ['212', 'MA'], ['213', 'DZ'], ['216', 'TN'], ['218', 'LY'], ['249', 'SD'],
  ['27', 'ZA'], ['30', 'GR'], ['31', 'NL'], ['32', 'BE'], ['33', 'FR'], ['34', 'ES'],
  ['36', 'HU'], ['39', 'IT'], ['40', 'RO'], ['41', 'CH'], ['43', 'AT'], ['44', 'GB'],
  ['45', 'DK'], ['46', 'SE'], ['47', 'NO'], ['48', 'PL'], ['49', 'DE'], ['52', 'MX'],
  ['55', 'BR'], ['60', 'MY'], ['61', 'AU'], ['62', 'ID'], ['63', 'PH'], ['64', 'NZ'],
  ['65', 'SG'], ['66', 'TH'], ['81', 'JP'], ['82', 'KR'], ['84', 'VN'], ['86', 'CN'],
  ['90', 'TR'], ['91', 'IN'], ['92', 'PK'], ['234', 'NG'], ['254', 'KE'], ['351', 'PT'],
  ['353', 'IE'], ['358', 'FI'], ['961', 'LB'], ['962', 'JO'], ['963', 'SY'], ['964', 'IQ'],
  ['965', 'KW'], ['966', 'SA'], ['967', 'YE'], ['968', 'OM'], ['970', 'PS'], ['971', 'AE'],
  ['973', 'BH'], ['974', 'QA'],
];

/** Resolves customer.country: the first well-formed signal in precedence wins. */
export function resolveCountry(signals: CountrySignals, precedence: readonly CountrySource[]): CountryResolution {
  const ipRaw = signals.ip !== null ? asciiUpper(signals.ip.trim()) : null;
  const resolution: CountryResolution = { value: null, source: null, signals: dict(), ip_anonymous: ipRaw === 'T1' };
  const values = new Map<CountrySource, string | null>();
  if (ipRaw !== null && ipRaw !== 'T1') values.set(SourceIP, normalizeCountry(ipRaw) ?? null);
  if (signals.explicit !== null) values.set(SourceExplicit, normalizeCountry(signals.explicit) ?? null);
  if (signals.billing !== null) values.set(SourceBilling, normalizeCountry(signals.billing) ?? null);
  if (signals.phone !== null) values.set(SourcePhone, phoneCountry(signals.phone) ?? null);
  for (const source of DefaultPrecedence) resolution.signals[source] = values.get(source) ?? null;
  for (const source of precedence) {
    const v = values.get(source);
    if (v != null) {
      resolution.value = v;
      resolution.source = source;
      break;
    }
  }
  return resolution;
}

/** Everything a rule can test about a checkout. */
export interface RoutingContext {
  /** The base amount (the intent's). */
  amount: Money;
  /** The requested method kinds (empty: any). */
  methods: string[];
  country_signals: CountrySignals;
  /** The signal precedence (null: explicit, billing, phone, IP). */
  country_precedence: CountrySource[] | null;
  /** customer.id. */
  customer_id: string | null;
  /** customer.groups (a set: sorted, unique). */
  groups: string[];
  /** customer.returning. */
  returning: boolean | null;
  /** The owner key ("" = central); filled by egypay. */
  scope: string | null;
  /** tenant.id, tenant.plan, tenant.type. */
  tenant: Record<string, string>;
  /** web, mobile, pos, api, admin, …. */
  channel: string | null;
  /** course, subscription, top_up, …. */
  purpose: string | null;
  on_behalf_of: boolean | null;
  /** metadata.<key> (string values only). */
  metadata: Record<string, string>;
}

/** A context for a base amount. */
export function newContext(amount: Money): RoutingContext {
  return {
    amount,
    methods: [],
    country_signals: emptyCountrySignals(),
    country_precedence: null,
    customer_id: null,
    groups: [],
    returning: null,
    scope: null,
    tenant: dict(),
    channel: null,
    purpose: null,
    on_behalf_of: null,
    metadata: dict(),
  };
}

/**
 * The context a checkout request implies: its amount, methods, customer id and country (as the
 * explicit signal), on-behalf-of and string metadata.
 */
export function contextFromRequest(request: CheckoutRequest): RoutingContext {
  const c = newContext(request.amount);
  for (const method of request.methods) c.methods.push(method.type);
  const customer = request.customer;
  if (customer.id !== null && customer.id !== '') c.customer_id = customer.id;
  if (customer.country !== null && customer.country !== '') c.country_signals.explicit = customer.country;
  if (request.on_behalf_of !== null) c.on_behalf_of = request.on_behalf_of !== '';
  c.metadata = stringMetadata(request.metadata);
  return c;
}

/** The string values of request metadata (others are absent to rules). */
export function stringMetadata(metadata: Record<string, unknown> | null | undefined): Record<string, string> {
  const out = dict<string>();
  if (!metadata) return out;
  for (const [k, v] of Object.entries(metadata)) if (typeof v === 'string') out[k] = v;
  return out;
}

/**
 * Parses the language-neutral context document (spec/schemas/routing-context.schema.json: amounts
 * as {"minor": "100000", "currency": "EGP"}, customer, tenant, metadata); invalid_request when it
 * doesn't match the schema.
 */
export function contextFromSpec(value: unknown): RoutingContext {
  const invalid = (what: string) => errInvalidRequest(`routing context: ${what}`);
  if (!isObject(value)) throw invalid('not an object');
  const object = value as Record<string, unknown>;
  if (!hasKey(object, 'amount')) throw invalid('`amount` is required');
  const amount = object.amount;
  const amountObject = isObject(amount) ? (amount as Record<string, unknown>) : {};
  const rawMinor = hasKey(amountObject, 'minor') ? amountObject.minor : undefined;
  let minor: bigint | undefined;
  if (typeof rawMinor === 'string') {
    minor = parseInt64(rawMinor);
    if (minor === undefined) throw invalid('bad `amount.minor`');
  } else if (rawMinor instanceof JsonNumber || typeof rawMinor === 'number' || typeof rawMinor === 'bigint') {
    minor = parseInt64(rawMinor instanceof JsonNumber ? rawMinor.text : String(rawMinor));
    if (minor === undefined) throw invalid('bad `amount.minor`');
  } else {
    throw invalid('`amount.minor` is required');
  }
  const code = hasKey(amountObject, 'currency') ? amountObject.currency : undefined;
  if (typeof code !== 'string') throw invalid('`amount.currency` is required');
  const c = newContext({ minor, currency: parseCurrency(code) });
  const strs = (v: unknown): string[] => (Array.isArray(v) ? v.filter((item): item is string => typeof item === 'string') : []);
  const text = (v: unknown): string | null => (typeof v === 'string' ? v : null);
  const boolean = (v: unknown): boolean | null => (typeof v === 'boolean' ? v : null);
  const field = (m: unknown, key: string): unknown =>
    isObject(m) && hasKey(m, key) ? (m as Record<string, unknown>)[key] : undefined;
  const get = (key: string): unknown => (hasKey(object, key) ? object[key] : undefined);
  c.methods = strs(get('methods'));
  if (hasKey(object, 'country_signals')) {
    const signals = object.country_signals;
    c.country_signals = {
      explicit: text(field(signals, 'explicit')),
      billing: text(field(signals, 'billing')),
      ip: text(field(signals, 'ip')),
      phone: text(field(signals, 'phone')),
    };
  }
  if (hasKey(object, 'country_precedence')) {
    const list: CountrySource[] = [];
    for (const name of strs(object.country_precedence)) {
      const source = parseCountrySource(name);
      if (source === undefined) throw invalid('unknown country signal `' + name + '`');
      list.push(source);
    }
    c.country_precedence = list;
  }
  if (hasKey(object, 'customer')) {
    const customer = object.customer;
    c.customer_id = text(field(customer, 'id'));
    c.groups = sortedSet(strs(field(customer, 'groups')));
    c.returning = boolean(field(customer, 'returning'));
  }
  c.scope = text(get('scope'));
  const tenant = get('tenant');
  if (isObject(tenant)) c.tenant = stringMetadata(tenant as Record<string, unknown>);
  c.channel = text(get('channel'));
  c.purpose = text(get('purpose'));
  c.on_behalf_of = boolean(get('on_behalf_of'));
  const metadata = get('metadata');
  if (isObject(metadata)) c.metadata = stringMetadata(metadata as Record<string, unknown>);
  return c;
}

/** Sets the country signals. */
export function withCountrySignals(c: RoutingContext, signals: CountrySignals): RoutingContext {
  c.country_signals = signals;
  return c;
}

/** Sets the explicit country. */
export function withCountry(c: RoutingContext, country: string): RoutingContext {
  c.country_signals = { ...c.country_signals, explicit: country };
  return c;
}

/** Sets the signal precedence. */
export function withCountryPrecedence(c: RoutingContext, ...precedence: CountrySource[]): RoutingContext {
  c.country_precedence = [...precedence];
  return c;
}

/** Adds a customer group. */
export function withGroup(c: RoutingContext, group: string): RoutingContext {
  c.groups = sortedSet([...c.groups, group]);
  return c;
}

/** Sets customer.returning. */
export function withReturning(c: RoutingContext, returning: boolean): RoutingContext {
  c.returning = returning;
  return c;
}

/** Sets channel. */
export function withChannel(c: RoutingContext, channel: string): RoutingContext {
  c.channel = channel;
  return c;
}

/** Sets purpose. */
export function withPurpose(c: RoutingContext, purpose: string): RoutingContext {
  c.purpose = purpose;
  return c;
}

/** Sets the requested method kinds. */
export function withMethods(c: RoutingContext, ...methods: string[]): RoutingContext {
  c.methods = [...methods];
  return c;
}

/**
 * Sets a free attribute: tenant.plan, tenant.type, tenant.id, customer.id, channel, purpose or
 * metadata.<key>.
 */
export function withAttribute(c: RoutingContext, name: string, value: string): RoutingContext {
  if (name.startsWith('tenant.')) {
    c.tenant[name.slice('tenant.'.length)] = value;
  } else if (name.startsWith('metadata.')) {
    c.metadata[name.slice('metadata.'.length)] = value;
  } else {
    switch (name) {
      case 'customer.id':
        c.customer_id = value;
        break;
      case 'channel':
        c.channel = value;
        break;
      case 'purpose':
        c.purpose = value;
        break;
    }
  }
  return c;
}

/** The context's resolved country. */
export function contextResolveCountry(c: RoutingContext): CountryResolution {
  return resolveCountry(c.country_signals, c.country_precedence ?? DefaultPrecedence);
}

/** A normalised attribute value. */
export type AttrValue =
  | { kind: 'text'; text: string }
  | { kind: 'bool'; flag: boolean }
  | { kind: 'set'; set: string[] }
  | { kind: 'money'; money: Money };

const textValue = (s: string | null | undefined): AttrValue | null => (s == null ? null : { kind: 'text', text: s });
const boolValue = (b: boolean | null): AttrValue | null => (b === null ? null : { kind: 'bool', flag: b });

/**
 * The attribute's value, normalised for comparison (country and currency codes upper-cased;
 * methods, channel and purpose lower-cased; everything else exact). null = missing.
 */
export function contextValue(c: RoutingContext, attribute: string, country: CountryResolution): AttrValue | null {
  const lower = (s: string | null): AttrValue | null =>
    s === null || s === '' ? null : { kind: 'text', text: asciiLower(s.trim()) };
  const signal = (name: string) => textValue(hasKey(country.signals, name) ? country.signals[name] : null);
  switch (attribute) {
    case 'customer.country':
      return textValue(country.value);
    case 'billing.country':
      return signal('billing');
    case 'ip.country':
      return signal('ip');
    case 'phone.country':
      return signal('phone');
    case 'ip.anonymous':
      return { kind: 'bool', flag: country.ip_anonymous };
    case 'customer.id':
      return textValue(c.customer_id);
    case 'customer.groups':
      return c.groups.length === 0 ? null : { kind: 'set', set: sortedSet(c.groups) };
    case 'customer.returning':
      return boolValue(c.returning);
    case 'currency':
      return { kind: 'text', text: c.amount.currency };
    case 'amount':
      return { kind: 'money', money: c.amount };
    case 'methods': {
      const set: string[] = [];
      for (const raw of c.methods) {
        const m = asciiLower(raw.trim());
        if (m !== '') set.push(m);
      }
      return set.length === 0 ? null : { kind: 'set', set: sortedSet(set) };
    }
    case 'scope':
      return textValue(c.scope);
    case 'tenant.id':
    case 'tenant.plan':
    case 'tenant.type': {
      const key = attribute.slice('tenant.'.length);
      return hasKey(c.tenant, key) ? { kind: 'text', text: c.tenant[key] } : null;
    }
    case 'channel':
      return lower(c.channel);
    case 'purpose':
      return lower(c.purpose);
    case 'on_behalf_of':
      return boolValue(c.on_behalf_of);
  }
  if (attribute.startsWith('metadata.')) {
    const key = attribute.slice('metadata.'.length);
    if (hasKey(c.metadata, key)) return { kind: 'text', text: c.metadata[key] };
  }
  return null;
}

/**
 * The context as stored on an intent: the customer id, metadata and raw signals are dropped (the
 * trace keeps only the attribute names conditions referenced and country codes).
 */
export function contextRedacted(c: RoutingContext): Record<string, Json> {
  const country = contextResolveCountry(c);
  const out: Record<string, Json> = {
    amount: toValue(c.amount),
    currency: c.amount.currency,
  };
  if (country.value !== null) out['customer.country'] = country.value;
  if (c.methods.length > 0) out.methods = [...c.methods];
  if (c.groups.length > 0) out['customer.groups'] = sortedSet(c.groups);
  if (c.channel !== null) out.channel = c.channel;
  if (c.purpose !== null) out.purpose = c.purpose;
  for (const [k, v] of Object.entries(c.tenant)) out['tenant.' + k] = v;
  return out;
}

/** The attributes a rule may name (metadata.<key> aside). */
export const Attributes: readonly string[] = [
  'customer.country',
  'customer.id',
  'customer.groups',
  'customer.returning',
  'billing.country',
  'ip.country',
  'ip.anonymous',
  'phone.country',
  'currency',
  'amount',
  'methods',
  'scope',
  'tenant.id',
  'tenant.plan',
  'tenant.type',
  'channel',
  'purpose',
  'on_behalf_of',
  'now',
];

/** Attributes known only after the provider reports them: never routing inputs. */
export const PostHocAttributes: readonly string[] = ['card.bin_country', 'payer.country'];

/** Whether attribute is in the vocabulary. */
export function isAttribute(attribute: string): boolean {
  if (Attributes.includes(attribute)) return true;
  if (!attribute.startsWith('metadata.')) return false;
  const key = attribute.slice('metadata.'.length);
  return key !== '' && key.length <= 64 && /^[A-Za-z0-9_.-]+$/.test(key);
}

/** Country attributes' operands are upper-cased country codes. */
export function isCountryAttribute(attribute: string): boolean {
  switch (attribute) {
    case 'customer.country':
    case 'billing.country':
    case 'ip.country':
    case 'phone.country':
      return true;
  }
  return false;
}

/** Attributes compared lower-cased. */
export function isLowercaseAttribute(attribute: string): boolean {
  return attribute === 'methods' || attribute === 'channel' || attribute === 'purpose';
}

/** Attributes whose actual value the trace never records. */
export function isRedactedAttribute(attribute: string): boolean {
  return attribute === 'customer.id' || attribute.startsWith('metadata.');
}
