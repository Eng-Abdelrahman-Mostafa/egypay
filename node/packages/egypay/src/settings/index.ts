/**
 * Reads driver credentials the way a Laravel application stores them with
 * spatie/laravel-settings: one row per property of a settings group, some payloads encrypted with
 * Laravel's Crypt facade.
 *
 * It holds the pure parts of the reader: Laravel encryption ({@link Crypt}), PHP serialization
 * ({@link serialize}, {@link unserialize}) and the mapping of settings rows to a driver config
 * ({@link Credentials}, {@link CredentialMap}). The rows themselves come from a {@link Provider}.
 */
export {
  Cipher,
  Crypt,
  cipherKeySize,
  cryptFromEnv,
  generateKey,
  newCrypt,
  newCryptWithCipher,
  parseCipher,
} from './crypt.js';
export { serialize, unserialize } from './php.js';
export { OrderedMap, decodeOrderedJson, jsonText } from './json.js';
export {
  BaseConfigs,
  CredentialMap,
  Credentials,
  MemoryProvider,
  looksEncrypted,
  newCredentialMap,
  newCredentials,
  newMemoryProvider,
  settingText,
  type Base,
  type Provider,
  type Value,
  type Values,
} from './credentials.js';
