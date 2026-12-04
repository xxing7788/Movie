'use strict';

// App/service-owned key configuration. No key value or default key is distributed.
const fs = require('node:fs');
const path = require('node:path');
const crypto = require('node:crypto');

function fail(code) {
  const error = new Error(code);
  error.code = code;
  return error;
}

function fingerprint(pem) {
  try {
    if (typeof pem !== 'string' || Buffer.byteLength(pem, 'utf8') > 16384)
      throw Error();
    const key = crypto.createPrivateKey(pem);
    if (key.asymmetricKeyType !== 'rsa') throw Error();
    return crypto.createHash('sha256')
      .update(crypto.createPublicKey(key).export({ type: 'spki', format: 'der' }))
      .digest('hex');
  } catch (_) { throw fail('movie_private_key_invalid'); }
}

function readRegular(file, limit) {
  let stat;
  try { stat = fs.lstatSync(file); }
  catch (error) {
    if (error.code === 'ENOENT') return null;
    throw fail('movie_private_config_unreadable');
  }
  if (!stat.isFile() || stat.isSymbolicLink() || stat.size < 1 || stat.size > limit)
    throw fail('movie_private_config_invalid');
  try {
    const value = fs.readFileSync(file);
    if (value.length > limit) throw Error();
    return value;
  } catch (_) { throw fail('movie_private_config_unreadable'); }
}

function createStore(options) {
  if (!options || !path.isAbsolute(options.bundleDirectory || '')
      || !/^[a-f0-9]{64}$/.test(options.legacyProgramHash || '')
      || !/^[a-f0-9]{64}$/.test(options.publicKeyFingerprint || '')
      || !/^[a-z][a-z0-9-]{0,63}$/.test(options.slot || ''))
    throw fail('movie_private_config_options');
  const directory = path.resolve(options.bundleDirectory);
  const state = path.join(directory, 'state');
  const target = path.join(state, 'movie-private-keys.json');

  function directoryExists(folder) {
    try {
      const stat = fs.lstatSync(folder);
      if (!stat.isDirectory() || stat.isSymbolicLink())
        throw fail('movie_private_config_invalid');
      return true;
    } catch (error) {
      if (error.code === 'ENOENT') return false;
      throw fail('movie_private_config_invalid');
    }
  }

  function checked(pem) {
    if (fingerprint(pem) !== options.publicKeyFingerprint)
      throw fail('movie_private_key_mismatch');
    return pem;
  }

  function readConfigured() {
    if (!directoryExists(directory)) throw fail('movie_private_config_invalid');
    if (!directoryExists(state)) return null;
    const data = readRegular(target, 32768);
    if (data === null) return null;
    let config;
    try { config = JSON.parse(data.toString('utf8')); }
    catch (_) { throw fail('movie_private_config_invalid'); }
    if (!config || config.version !== 1 || !config.keys
        || typeof config.keys !== 'object' || Array.isArray(config.keys))
      throw fail('movie_private_config_invalid');
    if (!Object.prototype.hasOwnProperty.call(config.keys, options.slot))
      throw fail('movie_private_key_missing');
    return checked(config.keys[options.slot]);
  }

  function readLegacy() {
    const legacyDirectory = path.join(path.dirname(directory), options.legacyProgramHash);
    if (!directoryExists(legacyDirectory)) return null;
    const data = readRegular(path.join(legacyDirectory, 'index.cjs'), 16 * 1024 * 1024);
    if (data === null) return null;
    if (crypto.createHash('sha256').update(data).digest('hex') !== options.legacyProgramHash)
      throw fail('movie_private_legacy_program_mismatch');
    // Only the one exact, locally installed predecessor is considered. No discovery scan.
    const matches = data.toString('utf8').match(
      /-----BEGIN (?:RSA )?PRIVATE KEY-----[\s\S]+?-----END (?:RSA )?PRIVATE KEY-----/g);
    if (!matches || matches.length !== 1) throw fail('movie_private_legacy_key_invalid');
    return checked(matches[0].replace(/\\r\\n|\\n|\\r/g, '\n').trim() + '\n');
  }

  function saveMigrated(pem) {
    // The service directory is Android app-internal storage, not an external export.
    let temporary = null;
    let created = false;
    try {
      fs.mkdirSync(state, { recursive: true, mode: 0o700 });
      const stat = fs.lstatSync(state);
      if (!stat.isDirectory() || stat.isSymbolicLink()) throw Error();
      const payload = JSON.stringify({ version: 1, keys: { [options.slot]: pem } });
      // Exclusive create: an existing setting or concurrent migration is never overwritten.
      temporary = path.join(state, '.movie-private-' + crypto.randomBytes(16).toString('hex'));
      const handle = fs.openSync(temporary, 'wx', 0o600);
      created = true;
      try { fs.writeFileSync(handle, payload, 'utf8'); fs.fsyncSync(handle); }
      finally { fs.closeSync(handle); }
      // Atomic no-replace publication: readers never see a partially written JSON file.
      fs.linkSync(temporary, target);
    } catch (error) {
      if (error.code === 'EEXIST') return readConfigured();
      throw fail('movie_private_config_write_failed');
    } finally {
      if (created) {
        try { fs.unlinkSync(temporary); } catch (_) { /* only our unique staging file */ }
      }
    }
    return pem;
  }

  return Object.freeze({
    read() {
      // Lazy by design: missing private configuration must not stop unrelated providers.
      const configured = readConfigured();
      if (configured !== null) return configured;
      const migrated = readLegacy();
      if (migrated === null) throw fail('movie_private_key_missing');
      return saveMigrated(migrated);
    }
  });
}

module.exports = { createStore, fingerprint };
