import { isObject } from './json.js';

export const MethodKind = {
  Card: 'card',
  Wallet: 'wallet',
  FawryReference: 'fawry_reference',
  Kiosk: 'kiosk',
  Bnpl: 'bnpl',
  BankInstallments: 'bank_installments',
  Meeza: 'meeza',
  ApplePay: 'apple_pay',
  InstaPay: 'instapay',
  PayPal: 'paypal',
  GooglePay: 'google_pay',
  Link: 'link',
  Other: 'other',
} as const;

export const methodKinds: readonly string[] = Object.values(MethodKind);
export const walletProviders: readonly string[] = ['vodafone_cash', 'orange_cash', 'etisalat_cash', 'we_pay', 'any'];
export const kioskNetworks: readonly string[] = ['aman', 'masary', 'any'];
export const bnplProviders: readonly string[] = ['valu', 'souhoola', 'shahry', 'sympl', 'halan', 'contact', 'any'];

/**
 * A payment method: a tagged value. Wallets and BNPL carry a provider, kiosks a network, `other`
 * a free value.
 */
export interface Method {
  readonly type: string;
  readonly provider?: string;
  readonly network?: string;
  readonly value?: string;
}

export const card: Method = { type: 'card' };
export const wallet = (provider: string): Method => ({ type: 'wallet', provider });
export const kiosk = (network: string): Method => ({ type: 'kiosk', network });
export const bnpl = (provider: string): Method => ({ type: 'bnpl', provider });
export const otherMethod = (value: string): Method => ({ type: 'other', value });
export const simpleMethod = (kind: string): Method => ({ type: kind });

/** A Fawry reference code or a kiosk: paid later at a counter. */
export function isReferenceCode(m: Method): boolean {
  return m.type === 'fawry_reference' || m.type === 'kiosk';
}

/** `wallet:vodafone_cash`, `kiosk:aman`, `other:x`, `card`. */
export function methodString(m: Method): string {
  switch (m.type) {
    case 'other':
      return 'other:' + (m.value ?? '');
    case 'wallet':
    case 'bnpl':
      return m.type + ':' + (m.provider ?? '');
    case 'kiosk':
      return 'kiosk:' + (m.network ?? '');
  }
  return m.type;
}

/** The method's JSON form: only the fields its type carries. */
export function methodJson(m: Method): Record<string, string> {
  const out: Record<string, string> = { type: m.type };
  switch (m.type) {
    case 'wallet':
    case 'bnpl':
      out.provider = m.provider ?? '';
      break;
    case 'kiosk':
      out.network = m.network ?? '';
      break;
    case 'other':
      out.value = m.value ?? '';
      break;
  }
  return out;
}

/** Normalize a method to its canonical shape (only the fields its type carries). */
export function normalizeMethod(m: Method): Method {
  return methodJson(m) as unknown as Method;
}

/** Parse a method's JSON form; throws on an unknown type, provider or network. */
export function parseMethod(value: unknown): Method {
  if (!isObject(value)) throw new Error('a payment method must be an object');
  const type = typeof value.type === 'string' ? value.type : '';
  const provider = typeof value.provider === 'string' ? value.provider : '';
  const network = typeof value.network === 'string' ? value.network : '';
  const v = typeof value.value === 'string' ? value.value : '';
  if (!methodKinds.includes(type)) throw new Error(`unknown payment method type "${type}"`);
  switch (type) {
    case 'wallet':
      if (!walletProviders.includes(provider)) throw new Error(`unknown wallet provider "${provider}"`);
      return { type, provider };
    case 'bnpl':
      if (!bnplProviders.includes(provider)) throw new Error(`unknown bnpl provider "${provider}"`);
      return { type, provider };
    case 'kiosk':
      if (!kioskNetworks.includes(network)) throw new Error(`unknown kiosk network "${network}"`);
      return { type, network };
    case 'other':
      return { type, value: v };
  }
  return { type };
}

/** Parse `wallet:vodafone_cash`, `kiosk:aman`, `card`... (the stored string form). */
export function parseMethodString(text: string): Method | undefined {
  const [kind, rest] = text.includes(':') ? [text.slice(0, text.indexOf(':')), text.slice(text.indexOf(':') + 1)] : [text, ''];
  try {
    switch (kind) {
      case 'wallet':
      case 'bnpl':
        return parseMethod({ type: kind, provider: rest });
      case 'kiosk':
        return parseMethod({ type: kind, network: rest });
      case 'other':
        return parseMethod({ type: kind, value: rest });
    }
    return parseMethod({ type: kind });
  } catch {
    return undefined;
  }
}

/** Whether two methods are the same. */
export function methodEquals(a: Method, b: Method): boolean {
  return methodString(a) === methodString(b);
}
