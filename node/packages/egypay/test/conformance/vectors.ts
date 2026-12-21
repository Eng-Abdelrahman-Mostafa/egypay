/**
 * The conformance vector runner's shared pieces: loading suites, comparing JSON values, the
 * vector encodings (money minors as strings, bytes, errors) and the operation registry.
 */
import { readdirSync, readFileSync, statSync } from 'node:fs';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import {
  EgypayError,
  JsonNumber,
  asError,
  decodeJson,
  encodeJson,
  isObject,
  moneyFromJson,
  toValue,
  type Ctx,
  type Json,
  type JsonObject,
  type Money,
} from '../../src/index.js';

/** The repository root. */
export const REPO = resolve(dirname(fileURLToPath(import.meta.url)), '..', '..', '..', '..', '..');
export const SPEC = join(REPO, 'spec');

export interface Case {
  id: string;
  operation: string;
  profile: string;
  input: JsonObject;
  expected: Json;
  suite: Suite;
}

export interface Suite {
  path: string;
  name: string;
  operation: string;
  raw: JsonObject;
  cases: Case[];
}

/** Thrown by a handler for a case this run can't execute (an engine not configured). */
export class NotPorted extends Error {
  constructor(message = 'not ported yet') {
    super(message);
    this.name = 'NotPorted';
  }
}

function walk(dir: string, out: string[]): void {
  for (const name of readdirSync(dir).sort()) {
    if (name.startsWith('._')) continue;
    const path = join(dir, name);
    if (statSync(path).isDirectory()) walk(path, out);
    else if (name.endsWith('.json')) out.push(path);
  }
}

export function loadFile(path: string): Suite {
  const raw = decodeJson(readFileSync(path)) as JsonObject;
  const suite: Suite = {
    path,
    name: String(raw.suite ?? ''),
    operation: typeof raw.operation === 'string' ? raw.operation : '',
    raw,
    cases: [],
  };
  const profile = typeof raw.profile === 'string' ? raw.profile : 'core';
  for (const item of (raw.cases as Json[]) ?? []) {
    const m = item as JsonObject;
    suite.cases.push({
      id: String(m.id),
      operation: typeof m.operation === 'string' ? m.operation : suite.operation,
      profile: typeof m.profile === 'string' ? m.profile : profile,
      input: isObject(m.input) ? m.input : {},
      expected: m.expected ?? null,
      suite,
    });
  }
  return suite;
}

/** Every suite under spec/vectors, sorted by path. */
export function loadSuites(): Suite[] {
  const paths: string[] = [];
  walk(join(SPEC, 'vectors'), paths);
  return paths.map(loadFile);
}

// ---------------------------------------------------------------------------------------------
// Comparison

function decimalKey(text: string): string {
  // Normalize a JSON number's text to a canonical rational form: sign, digits, exponent.
  const m = /^(-?)(\d+)(?:\.(\d+))?(?:[eE]([+-]?\d+))?$/.exec(text);
  if (!m) return text;
  const [, sign, whole, frac = '', exp = '0'] = m;
  let digits = (whole + frac).replace(/^0+/, '');
  let exponent = Number(exp) - frac.length;
  if (digits === '') return '0';
  while (digits.endsWith('0')) {
    digits = digits.slice(0, -1);
    exponent++;
  }
  return `${sign}${digits}e${exponent}`;
}

/** JSON equality: key order irrelevant, arrays ordered, numbers compared as rationals. */
export function jsonEqual(a: unknown, b: unknown): boolean {
  if (a instanceof JsonNumber || b instanceof JsonNumber) {
    if (!(a instanceof JsonNumber) || !(b instanceof JsonNumber)) return false;
    return decimalKey(a.text) === decimalKey(b.text);
  }
  if (Array.isArray(a)) {
    return Array.isArray(b) && a.length === b.length && a.every((v, i) => jsonEqual(v, b[i]));
  }
  if (isObject(a)) {
    if (!isObject(b)) return false;
    const ka = Object.keys(a);
    const kb = Object.keys(b);
    return ka.length === kb.length && ka.every((k) => Object.prototype.hasOwnProperty.call(b, k) && jsonEqual(a[k], b[k]));
  }
  return a === b;
}

export function diff(actual: Json, expected: Json): string {
  if (jsonEqual(actual, expected)) return '';
  return `expected ${encodeJson(expected)}\n     got ${encodeJson(actual)}`;
}

// ---------------------------------------------------------------------------------------------
// Encodings

function isMoneyShape(m: JsonObject): boolean {
  const keys = Object.keys(m);
  return keys.length === 2 && 'minor' in m && typeof m.currency === 'string';
}

/** A result in vector form: raw payloads dropped, money minors as strings. */
export function toVector(value: unknown): Json {
  return strip(toValue(value));
}

function strip(value: Json): Json {
  if (Array.isArray(value)) return value.map(strip);
  if (isObject(value)) {
    for (const key of ['raw', 'raw_request', 'raw_response']) delete value[key];
    if (isMoneyShape(value)) {
      if (value.minor instanceof JsonNumber) value.minor = value.minor.text;
      return value;
    }
    for (const k of Object.keys(value)) value[k] = strip(value[k]);
    return value;
  }
  return value;
}

/** An error in vector form. */
export function errorJson(error: unknown): JsonObject {
  const e = asError(error);
  const out: JsonObject = { error: e.codeString() };
  switch (e.code) {
    case 'not_configured':
      out.missing = e.missing;
      break;
    case 'unsupported':
      out.operation = e.operation;
      break;
    case 'provider':
      out.status = e.status !== 0 ? new JsonNumber(String(e.status)) : null;
      break;
  }
  return out;
}

/** `{"result": …}` or the error, from a promise. */
export async function resultJson(promise: Promise<unknown>): Promise<JsonObject> {
  try {
    return { result: toVector(await promise) };
  } catch (error) {
    if (!(error instanceof EgypayError)) throw error;
    return errorJson(error);
  }
}

/** Bytes from `{"utf8": …}`, `{"base64": …}` or a base64 string. */
export function bytes(value: unknown): Buffer {
  if (typeof value === 'string') return Buffer.from(value, 'base64');
  if (isObject(value)) {
    if (typeof value.utf8 === 'string') return Buffer.from(value.utf8, 'utf8');
    if (typeof value.base64 === 'string') return Buffer.from(value.base64, 'base64');
  }
  throw new Error(`bytes need \`utf8\` or \`base64\`: ${encodeJson(value)}`);
}

/** Bytes in vector form: utf8 when valid, else base64. */
export function bytesJson(b: Buffer): JsonObject {
  const text = b.toString('utf8');
  if (Buffer.from(text, 'utf8').equals(b)) return { utf8: text };
  return { base64: b.toString('base64') };
}

export function str(m: JsonObject, key: string): string {
  const v = m[key];
  if (typeof v !== 'string') throw new Error(`\`${key}\` is not a string in ${encodeJson(m)}`);
  return v;
}

export function optStr(m: JsonObject, key: string): string | undefined {
  const v = m[key];
  return typeof v === 'string' ? v : undefined;
}

export function int(m: JsonObject, key: string): bigint {
  const v = m[key];
  if (typeof v === 'string') return BigInt(v.trim());
  if (v instanceof JsonNumber) {
    const b = v.toBigInt();
    if (b !== undefined) return b;
  }
  throw new Error(`\`${key}\` is not an integer: ${encodeJson(v)}`);
}

export function obj(m: JsonObject, key: string): JsonObject {
  const v = m[key];
  return isObject(v) ? v : {};
}

export function money(value: unknown): Money {
  return moneyFromJson(value);
}

export function moneyJson(m: Money): JsonObject {
  return { minor: m.minor.toString(), currency: m.currency };
}

/** String values of an object. */
export function stringMap(input: JsonObject, key: string): Record<string, string> {
  const out: Record<string, string> = {};
  for (const [k, v] of Object.entries(obj(input, key))) {
    if (typeof v !== 'string') throw new Error(`\`input.${key}.${k}\` must be a string`);
    out[k] = v;
  }
  return out;
}

// ---------------------------------------------------------------------------------------------
// The registry

export type Handler = (ctx: Ctx, c: Case) => Promise<unknown> | unknown;

const handlers = new Map<string, Handler>();

/** Register operation handlers. */
export function registerHandlers(table: Record<string, Handler>): void {
  for (const [op, h] of Object.entries(table)) handlers.set(op, h);
}

export type Func = (input: JsonObject) => Promise<JsonObject> | JsonObject;

const funcs = new Map<string, Map<string, Func>>();

/**
 * Register `input.function` dispatch tables (`signature.<driver>`, `status_map.<driver>`). An
 * egypay error thrown by a function becomes `{"error": code}`.
 */
export function registerFuncs(operation: string, table: Record<string, Func>): void {
  let m = funcs.get(operation);
  if (!m) {
    m = new Map();
    funcs.set(operation, m);
    handlers.set(operation, async (_ctx, c) => {
      const name = str(c.input, 'function');
      const f = funcs.get(operation)?.get(name);
      if (!f) throw new Error(`${operation}: no function \`${name}\``);
      try {
        return await f(c.input);
      } catch (error) {
        if (error instanceof EgypayError) return { error: error.codeString() };
        throw error;
      }
    });
  }
  for (const [k, v] of Object.entries(table)) m.set(k, v);
}

export function allHandlers(): Map<string, Handler> {
  return handlers;
}

/** Run one case: '' when it passes, else the failure. NotPorted propagates. */
export async function runCase(ctx: Ctx, c: Case): Promise<string> {
  const handler = handlers.get(c.operation);
  if (!handler) return `no operation \`${c.operation}\` in the Node dispatcher`;
  const actual = await handler(ctx, c);
  return diff(toValue(actual), c.expected);
}

/** A string result value or a signature with the key, like the drivers' signing helpers. */
export function signed(message: string, input: JsonObject, sign: (key: string, message: string) => string): JsonObject {
  const out: JsonObject = { message };
  if (typeof input.key === 'string') out.signature = sign(input.key, message);
  return out;
}
