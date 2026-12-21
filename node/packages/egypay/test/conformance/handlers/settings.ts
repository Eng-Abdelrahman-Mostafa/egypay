/** The settings operations: Laravel Crypt, PHP serialization and settings-backed credentials. */
import { readFileSync } from 'node:fs';
import { isObject, type DriverConfig, type JsonObject } from '../../../src/index.js';
import {
  CredentialMap,
  Credentials,
  MemoryProvider,
  OrderedMap,
  decodeOrderedJson,
  looksEncrypted,
  newCrypt,
  serialize,
  unserialize,
} from '../../../src/settings/index.js';
import { errorJson, obj, registerHandlers, str, type Case } from '../vectors.js';

/** A config with its secrets exposed (test values). */
function configJson(config: DriverConfig): JsonObject {
  const credentials: JsonObject = {};
  for (const [k, v] of config.credentials) credentials[k] = v.expose();
  return {
    name: config.name,
    driver: config.driver,
    mode: config.mode,
    credentials,
    options: Object.fromEntries(config.options),
  };
}

/** Run f; an egypay error becomes its vector form. */
function attempt(f: () => JsonObject): JsonObject {
  try {
    return f();
  } catch (error) {
    return errorJson(error);
  }
}

function cryptDecrypt(_ctx: unknown, c: Case): JsonObject {
  const crypt = newCrypt(str(c.input, 'app_key'));
  const payload = str(c.input, 'payload');
  return attempt(() => ({
    value: (c.input.serialized === true ? crypt.decrypt(payload) : crypt.decryptString(payload)) as JsonObject,
  }));
}

const ordered = new Map<string, Map<string, OrderedMap>>();

/**
 * Input key of c, decoded from the suite file with object key order kept (the loaded input lost
 * it, and the serialized form keeps it).
 */
function orderedInput(c: Case, key: string): unknown {
  let inputs = ordered.get(c.suite.path);
  if (inputs === undefined) {
    inputs = new Map();
    const suite = decodeOrderedJson(readFileSync(c.suite.path));
    const cases = suite instanceof OrderedMap ? suite.get('cases').value : undefined;
    for (const item of Array.isArray(cases) ? cases : []) {
      if (!(item instanceof OrderedMap)) continue;
      const id = item.get('id').value;
      const input = item.get('input').value;
      if (typeof id === 'string' && input instanceof OrderedMap) inputs.set(id, input);
    }
    ordered.set(c.suite.path, inputs);
  }
  const input = inputs.get(c.id);
  if (input === undefined) throw new Error(`case ${c.id} has no input in ${c.suite.path}`);
  return input.get(key).value;
}

function phpSerialize(_ctx: unknown, c: Case): JsonObject {
  const value = orderedInput(c, 'value');
  return attempt(() => ({ serialized: serialize(value) }));
}

function phpUnserialize(_ctx: unknown, c: Case): JsonObject {
  return attempt(() => ({ value: unserialize(str(c.input, 'serialized')) as JsonObject }));
}

function credentialMap(value: JsonObject): CredentialMap {
  const m = new CredentialMap(str(value, 'group'));
  for (const f of Array.isArray(value.fields) ? value.fields : []) {
    const field = isObject(f) ? f : {};
    const key = str(field, 'key');
    const property = str(field, 'property');
    const kind = str(field, 'kind');
    switch (kind) {
      case 'option':
        m.field(key, property);
        break;
      case 'secret':
        m.secret(key, property);
        break;
      case 'encrypted':
        m.encrypted(key, property);
        break;
      case 'maybe_encrypted':
        m.maybeEncrypted(key, property);
        break;
      default:
        throw new Error('unknown field kind ' + kind);
    }
  }
  if (typeof value.mode === 'string') m.modeField(value.mode);
  if (typeof value.enabled === 'string') m.enabledField(value.enabled);
  if (typeof value.driver === 'string') m.driver(value.driver);
  return m;
}

async function credentials(ctx: Parameters<Credentials['read']>[0], c: Case): Promise<JsonObject> {
  const provider = new MemoryProvider();
  for (const r of Array.isArray(c.input.rows) ? c.input.rows : []) {
    const row = isObject(r) ? r : {};
    let value: unknown;
    try {
      value = decodeOrderedJson(str(row, 'payload'));
    } catch (error) {
      throw new Error(`payload is not JSON: ${(error as Error).message}`, { cause: error });
    }
    const owner = typeof row.owner === 'string' ? row.owner : '';
    provider.set(owner, str(row, 'group'), str(row, 'name'), { value, locked: row.locked === true });
  }
  const crypt = newCrypt(str(c.input, 'app_key'));
  const name = str(c.input, 'name');
  const reader = new Credentials(provider)
    .map(name, credentialMap(obj(c.input, 'map')))
    .withCrypt(crypt)
    .inheritCentral(c.input.inherit_central === true);
  const owner = typeof c.input.owner === 'string' ? c.input.owner : '';
  try {
    return { result: configJson(await reader.read(ctx, owner, name)) };
  } catch (error) {
    return errorJson(error);
  }
}

registerHandlers({
  'crypt.decrypt': cryptDecrypt,
  'php.serialize': phpSerialize,
  'php.unserialize': phpUnserialize,
  'settings.looks_encrypted': (_ctx, c) => ({ encrypted: looksEncrypted(str(c.input, 'value')) }),
  'settings.credentials': credentials,
});
