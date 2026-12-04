'use strict';
// Generated synthetic keys only. No imported program execution, network, ADB or real key output.
const fs = require('node:fs');
const path = require('node:path');
const crypto = require('node:crypto');
const assert = require('node:assert/strict');
const { createStore, fingerprint } = require('../extensions/catpaw-service/private-key-store.cjs');
const project = path.resolve(__dirname, '..');
const output = fs.mkdtempSync(path.join(project, 'android/build/cat-private-key-checks-'));
const makeKey = () => crypto.generateKeyPairSync('rsa', {
  modulusLength: 2048, publicKeyEncoding: { type: 'spki', format: 'pem' },
  privateKeyEncoding: { type: 'pkcs8', format: 'pem' }
});
const first = makeKey(), second = makeKey();
const sha = text => crypto.createHash('sha256').update(text).digest('hex');
let checks = 0, sequence = 0;
function check(value, label) { assert.ok(value, label); checks++; }
function rejects(code, action) {
  assert.throws(action, error => {
    assert.equal(error.code, code);
    assert.ok(!String(error).includes(first.privateKey.slice(40, 90)));
    assert.ok(!String(error).includes(output));
    return true;
  });
  checks++;
}
function fixture(extra = {}) {
  const root = path.join(output, String(sequence++));
  const bundleDirectory = path.join(root, 'new-bundle');
  fs.mkdirSync(bundleDirectory, { recursive: true });
  const source = 'const generatedSyntheticKey = `' + first.privateKey + '`;';
  const legacyProgramHash = sha(source);
  const legacy = path.join(root, legacyProgramHash);
  const state = path.join(bundleDirectory, 'state');
  const file = path.join(state, 'movie-private-keys.json');
  const options = { bundleDirectory, legacyProgramHash,
    publicKeyFingerprint: fingerprint(first.privateKey), slot: 'response-envelope-v1', ...extra };
  function writeConfig(key = first.privateKey, fields = {}) {
    fs.mkdirSync(state, { recursive: true });
    fs.writeFileSync(file, JSON.stringify({ version: 1,
      keys: { [options.slot]: key }, ...fields }));
  }
  function writeLegacy(text = source) {
    fs.mkdirSync(legacy, { recursive: true });
    fs.writeFileSync(path.join(legacy, 'index.cjs'), text);
  }
  return { root, source, legacy, state, file, options, writeConfig, writeLegacy };
}

check(fingerprint(first.privateKey) === sha(crypto.createPublicKey(first.privateKey)
  .export({ type: 'spki', format: 'der' })), 'public SPKI fingerprint, not private key bytes');
rejects('movie_private_key_invalid', () => fingerprint('not-a-key'));
rejects('movie_private_key_invalid', () => fingerprint('x'.repeat(16385)));
const ec = crypto.generateKeyPairSync('ec', { namedCurve: 'prime256v1',
  privateKeyEncoding: { type: 'pkcs8', format: 'pem' } });
rejects('movie_private_key_invalid', () => fingerprint(ec.privateKey));
for (const bad of [{}, { bundleDirectory: 'relative' }, { slot: '../escape' },
  { legacyProgramHash: 'bad' }, { publicKeyFingerprint: 'bad' }]) {
  const f = fixture();
  rejects('movie_private_config_options', () => createStore(Object.keys(bad).length
    ? { ...f.options, ...bad } : null));
}
{
  const f = fixture(), store = createStore(f.options);
  check(!fs.existsSync(f.state), 'constructing provider does not read/write key configuration');
  rejects('movie_private_key_missing', () => store.read());
  check(!fs.existsSync(f.state), 'missing-key failure creates no partial state');
}
{
  const f = fixture(); f.writeConfig(); f.writeLegacy('deliberately invalid legacy fixture');
  const before = fs.readFileSync(f.file);
  check(createStore(f.options).read() === first.privateKey, 'configured key wins without touching legacy');
  check(fs.readFileSync(f.file).equals(before), 'existing configuration is not rewritten');
}
{
  const f = fixture(); f.writeConfig(second.privateKey);
  rejects('movie_private_key_mismatch', () => createStore(f.options).read());
}
{
  const f = fixture(); f.writeConfig(7);
  rejects('movie_private_key_invalid', () => createStore(f.options).read());
}
for (const invalid of ['{malformed', JSON.stringify({ version: 2, keys: {} }),
  JSON.stringify({ version: 1, keys: [] }), 'x'.repeat(32769)]) {
  const f = fixture(); fs.mkdirSync(f.state); fs.writeFileSync(f.file, invalid);
  rejects('movie_private_config_invalid', () => createStore(f.options).read());
}
{
  const f = fixture(); f.writeConfig(first.privateKey, { keys: {} });
  rejects('movie_private_key_missing', () => createStore(f.options).read());
}
{
  const f = fixture(); f.writeLegacy();
  const original = fs.readFileSync(path.join(f.legacy, 'index.cjs'));
  const account = path.join(f.options.bundleDirectory, 'account-fixture.json');
  fs.writeFileSync(account, '{"synthetic":"unchanged"}');
  check(createStore(f.options).read() === first.privateKey, 'exact predecessor migration');
  check(createStore(f.options).read() === first.privateKey, 'migration can be reopened');
  check(fs.readFileSync(path.join(f.legacy, 'index.cjs')).equals(original), 'legacy program unchanged');
  check(fs.readFileSync(account, 'utf8') === '{"synthetic":"unchanged"}', 'unrelated state preserved');
  check(!fs.readdirSync(f.state).some(n => n.startsWith('.movie-private-')), 'staging file removed');
  const plain = Buffer.from('synthetic roundtrip');
  const encrypted = crypto.publicEncrypt(first.publicKey, plain);
  check(crypto.privateDecrypt(createStore(f.options).read(), encrypted).equals(plain),
    'configured key is usable RSA material (OAEP test; not provider protocol acceptance)');
}
{
  const f = fixture(); f.writeLegacy(f.source + '\n// tampered');
  rejects('movie_private_legacy_program_mismatch', () => createStore(f.options).read());
  check(!fs.existsSync(f.state), 'tampered legacy does not publish configuration');
}
{
  const f = fixture({ publicKeyFingerprint: fingerprint(second.privateKey) }); f.writeLegacy();
  rejects('movie_private_key_mismatch', () => createStore(f.options).read());
}
{
  const f = fixture(), other = path.join(f.root, 'unrelated-bundle'); fs.mkdirSync(other);
  fs.writeFileSync(path.join(other, 'index.cjs'), f.source);
  rejects('movie_private_key_missing', () => createStore(f.options).read());
}
{
  const f = fixture(); f.writeLegacy();
  const original = fs.linkSync;
  let observed = false;
  fs.linkSync = (temporary, target) => {
    check(!fs.existsSync(target), 'target absent until atomic publication');
    check(JSON.parse(fs.readFileSync(temporary, 'utf8')).version === 1, 'staging JSON complete');
    observed = true; return original(temporary, target);
  };
  try { check(createStore(f.options).read() === first.privateKey, 'atomic migration completes'); }
  finally { fs.linkSync = original; }
  check(observed, 'atomic no-replace path actually exercised');
}
{
  const f = fixture(); f.writeLegacy(); const original = fs.linkSync;
  const existing = { version: 1, keys: { [f.options.slot]: first.privateKey }, owner: 'synthetic-other-writer' };
  fs.linkSync = () => { fs.writeFileSync(f.file, JSON.stringify(existing));
    const error = Error('synthetic race'); error.code = 'EEXIST'; throw error; };
  try { check(createStore(f.options).read() === first.privateKey, 'concurrent publication reads winner'); }
  finally { fs.linkSync = original; }
  check(JSON.parse(fs.readFileSync(f.file, 'utf8')).owner === existing.owner, 'concurrent configuration preserved');
  check(!fs.readdirSync(f.state).some(n => n.startsWith('.movie-private-')), 'race staging removed');
}
{
  const f = fixture(), other = path.join(f.root, 'junction-target'); fs.mkdirSync(other);
  fs.symlinkSync(other, f.state, process.platform === 'win32' ? 'junction' : 'dir');
  rejects('movie_private_config_invalid', () => createStore(f.options).read());
}
{
  const f = fixture(); f.writeLegacy(); const original = fs.openSync;
  fs.openSync = (file, ...args) => {
    if (path.basename(String(file)).startsWith('.movie-private-')) {
      const error = Error('synthetic denial'); error.code = 'EACCES'; throw error;
    }
    return original(file, ...args);
  };
  try { rejects('movie_private_config_write_failed', () => createStore(f.options).read()); }
  finally { fs.openSync = original; }
  check(!fs.existsSync(f.file), 'write failure has no final key file');
}

const result = { passed: true, checks, synthetic_keys_only: true,
  imported_program_executed: false, network_or_TV_access: false,
  real_key_output_or_persistence: false, fixture_directory: output };
fs.writeFileSync(path.join(output, 'result.json'), JSON.stringify(result, null, 2) + '\n');
console.log('ALL PASS CatPawPrivateKeyStoreChecks:', checks,
  '; synthetic keys only; no imported program/network/TV execution');
