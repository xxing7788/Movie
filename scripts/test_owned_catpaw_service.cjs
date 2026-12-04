'use strict';
// Run with --expose-internals. Only synthetic service fixtures are executed.
const fs = require('node:fs');
const path = require('node:path');
const crypto = require('node:crypto');
const vm = require('node:vm');
const assert = require('node:assert/strict');
const { transform } = require('./prepare_owned_catpaw_service.cjs');
const root = path.resolve(__dirname, '..');
const helper = fs.readFileSync(path.join(root, 'extensions/catpaw-service/private-key-store.cjs'), 'utf8');
const output = fs.mkdtempSync(path.join(root, 'android/build/owned-service-checks-'));
const keys = crypto.generateKeyPairSync('rsa', { modulusLength: 2048,
  privateKeyEncoding: { type: 'pkcs8', format: 'pem' } });
const sha = text => crypto.createHash('sha256').update(text).digest('hex');
let checks = 0;
function check(value, label) { assert.ok(value, label); checks++; }
function rejects(action, label) { assert.throws(action); checks++; }
const original = '"use strict";\n' +
  'globalThis.__syntheticServiceBooted=true;\n' +
  'const secretSlot=`' + keys.privateKey + '`;\n' +
  'function decodeReply(e){return ap.default.privateDecrypt({key:secretSlot,' +
  'padding:ap.default.constants.RSA_PKCS1_PADDING},' +
  'Buffer.from(String(e||""),"base64")).toString("utf8")}\n' +
  'function unrelatedProvider(){return "synthetic-provider-ok";}\n';
const hash = sha(original), transformed = transform(original, hash, helper);
check(globalThis.__syntheticServiceBooted === undefined, 'transform never executes input');
check(!transformed.code.includes(keys.privateKey.trim()), 'real-shaped generated key removed');
check(!transformed.code.includes(crypto.createPrivateKey(keys.privateKey)
  .export({ type: 'pkcs8', format: 'der' }).toString('base64')), 'DER key encoding removed');
check(transformed.manifest.patch_count === 3, 'only key slot, reference and isolated helper patched');
check(transformed.manifest.private_key_value_included === false, 'manifest never includes a private key');
check(transformed.manifest.program_sha256 === sha(transformed.code), 'published program hash exact');
check(transformed.code.startsWith('"use strict";'), 'original directive remains a directive');
rejects(() => transform(original, 'a'.repeat(64), helper), 'wrong source refused');
const without = original.replace(keys.privateKey, 'not-a-key');
rejects(() => transform(without, sha(without), helper), 'missing key slot refused');
const multiple = original + '\nconst anotherSlot=`' + keys.privateKey + '`;';
rejects(() => transform(multiple, sha(multiple), helper), 'multiple private slots refused');
const otherUse = original + '\nfunction leak(){return secretSlot;}';
rejects(() => transform(otherUse, sha(otherUse), helper), 'unknown key consumer refused');
const collision = original + '\nconst __moviePrivateKeyStore_v1=1;';
rejects(() => transform(collision, sha(collision), helper), 'injected identifier collision refused');
const malformed = original + '\nconst =';
rejects(() => transform(malformed, sha(malformed), helper), 'syntax failure refused');

function runFixture(name, legacy) {
  const parent = path.join(output, name), current = path.join(parent, 'current');
  fs.mkdirSync(current, { recursive: true });
  if (legacy) {
    const previous = path.join(parent, hash); fs.mkdirSync(previous);
    fs.writeFileSync(path.join(previous, 'index.cjs'), original);
  }
  let calls = 0;
  const context = { Buffer, require, __dirname: current, ap: { default: {
    constants: { RSA_PKCS1_PADDING: 1 },
    privateDecrypt(options, data) {
      check(options.key === keys.privateKey, 'private decrypt uses local key value, not a function or compiled key');
      check(options.padding === 1, 'provider padding parameter unchanged');
      check(data.toString() === 'synthetic-envelope', 'base64 input decoding unchanged');
      calls++; return Buffer.from('synthetic-plaintext');
    }
  } } };
  vm.createContext(context);
  new vm.Script(transformed.code).runInContext(context, { timeout: 2000 });
  check(context.__syntheticServiceBooted === true, 'synthetic fixture starts');
  check(!fs.existsSync(path.join(current, 'state')), 'startup never reads/migrates the key');
  check(context.unrelatedProvider() === 'synthetic-provider-ok', 'unrelated provider stays available');
  const input = Buffer.from('synthetic-envelope').toString('base64');
  if (legacy) {
    check(context.decodeReply(input) === 'synthetic-plaintext', 'legacy state injection supports decrypt path');
    check(calls === 1, 'one decrypt call, no polling/retry loop');
    const before = fs.readFileSync(path.join(current, 'state/movie-private-keys.json'));
    check(context.decodeReply(input) === 'synthetic-plaintext', 'reopen reads migrated configuration');
    check(fs.readFileSync(path.join(current, 'state/movie-private-keys.json')).equals(before),
      'reopen does not rewrite user configuration');
  } else {
    let rejected = false;
    try { context.decodeReply(input); }
    catch (error) { rejected = error.code === 'movie_private_key_missing';
      check(!String(error).includes(keys.privateKey.slice(40, 90)), 'missing-key error redacts data'); }
    check(rejected && calls === 0, 'only dependent path fails clearly without a configured key');
    check(context.unrelatedProvider() === 'synthetic-provider-ok', 'missing key does not take down other providers');
  }
}
runFixture('without-legacy', false);
runFixture('with-legacy', true);
const published = fs.readFileSync(path.join(root, 'extensions/catpaw-service/index.cjs'), 'utf8');
const manifest = JSON.parse(fs.readFileSync(path.join(root, 'extensions/catpaw-service/service-manifest.json'), 'utf8'));
check(manifest.program_sha256 === sha(published), 'distributed program exact hash');
check(manifest.bytes === Buffer.byteLength(published, 'utf8'), 'distributed program exact byte count');
check(manifest.helper_sha256 === sha(helper), 'distributed program uses current checked key reader');
check(manifest.private_key_value_included === false, 'distributed manifest declares no private key');
check(!/-----BEGIN (?:RSA |EC |OPENSSH )?PRIVATE KEY-----/.test(published), 'distributed program contains no complete PEM key header');
check(/^[a-f0-9]{64}$/.test(manifest.public_key_fingerprint_sha256), 'public fingerprint metadata only');
check(published.includes('catServerFactory') && published.includes('catDartServerPort'), 'existing service entry protocol remains present');
require('internal/deps/acorn/acorn/dist/acorn').parse(published,
  { ecmaVersion: 'latest', allowReturnOutsideFunction: true });
check(true, 'distributed service parses without executing it');
const result = { passed: true, checks, synthetic_service_execution_only: true,
  imported_real_program_executed: false, real_private_key_output_or_persistence: false,
  network_or_TV_access: false };
fs.writeFileSync(path.join(output, 'result.json'), JSON.stringify(result, null, 2) + '\n');
console.log('ALL PASS OwnedCatPawServiceChecks:', checks,
  '; only synthetic fixtures executed; actual provider/runtime acceptance pending');
