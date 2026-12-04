'use strict';
// Static transformation only. Never require/evaluate the imported service program.
const fs = require('node:fs');
const path = require('node:path');
const crypto = require('node:crypto');
const acorn = require('internal/deps/acorn/acorn/dist/acorn');
const walk = require('internal/deps/acorn/acorn-walk/dist/walk');
const { fingerprint } = require('../extensions/catpaw-service/private-key-store.cjs');
const ROOT = path.resolve(__dirname, '..');
const sha = value => crypto.createHash('sha256').update(value).digest('hex');
const marker = /-----BEGIN (?:RSA |EC |OPENSSH )?PRIVATE KEY-----/;

function transform(source, expectedHash, helper) {
  if (!/^[a-f0-9]{64}$/.test(expectedHash || '') || sha(source) !== expectedHash)
    throw Error('source_hash_mismatch');
  if (Buffer.byteLength(source, 'utf8') > 16 * 1024 * 1024) throw Error('source_limit');
  const ast = acorn.parse(source, { ecmaVersion: 'latest', sourceType: 'script',
    allowReturnOutsideFunction: true, allowHashBang: true });
  const keys = [], references = [], identifiers = new Set();
  walk.fullAncestor(ast, (node, ancestors) => {
    if (node.type === 'Identifier') identifiers.add(node.name);
    if (node.type !== 'TemplateLiteral' || node.expressions.length !== 0) return;
    const value = node.quasis.map(q => q.value.cooked).join('');
    if (!marker.test(value)) return;
    const parent = ancestors[ancestors.length - 2];
    if (parent?.type !== 'VariableDeclarator' || parent.id.type !== 'Identifier')
      throw Error('unsupported_key_declaration');
    keys.push({ node, value, identifier: parent.id.name });
  });
  if (keys.length !== 1) throw Error('expected_one_private_key');
  const key = keys[0];
  const publicKeyFingerprint = fingerprint(key.value);
  const reader = '__moviePrivateKeyStore_v1';
  if (identifiers.has(reader)) throw Error('injected_symbol_collision');
  walk.fullAncestor(ast, (node, ancestors) => {
    if (node.type !== 'Identifier' || node.name !== key.identifier) return;
    const parent = ancestors[ancestors.length - 2];
    if (parent?.type === 'VariableDeclarator' && parent.id === node) return;
    const call = [...ancestors].reverse().find(n => n.type === 'CallExpression');
    if (parent?.type !== 'Property' || parent.value !== node
        || parent.key.type !== 'Identifier' || parent.key.name !== 'key'
        || call?.callee.type !== 'MemberExpression'
        || call.callee.property.name !== 'privateDecrypt')
      throw Error('unsupported_key_reference');
    references.push(node);
  });
  if (references.length !== 1) throw Error('expected_one_private_decrypt_reference');
  let insertion = source.startsWith('#!') ? source.indexOf('\n') + 1 : 0;
  for (const statement of ast.body) {
    if (statement.type === 'ExpressionStatement' && typeof statement.directive === 'string')
      insertion = statement.end;
    else break;
  }
  const config = JSON.stringify({ legacyProgramHash: expectedHash,
    publicKeyFingerprint, slot: 'response-envelope-v1' });
  const injection = '\nconst ' + reader + '=(()=>{const module={exports:{}};' +
    '(function(module,exports,require){\n' + helper +
    '\n})(module,module.exports,require);return module.exports.createStore(' +
    'Object.assign(' + config + ',{bundleDirectory:__dirname}));})();\n';
  const patches = [
    { start: key.node.start, end: key.node.end, replacement: '()=>'+reader+'.read()' },
    { start: references[0].start, end: references[0].end, replacement: key.identifier+'()' },
    { start: insertion, end: insertion, replacement: injection }
  ].sort((a, b) => a.start - b.start);
  let at = 0, output = '';
  for (const patch of patches) {
    if (patch.start < at) throw Error('overlapping_patches');
    output += source.slice(at, patch.start) + patch.replacement;
    at = patch.end;
  }
  output += source.slice(at);
  acorn.parse(output, { ecmaVersion: 'latest', sourceType: 'script',
    allowReturnOutsideFunction: true, allowHashBang: true });
  const privateKey = crypto.createPrivateKey(key.value);
  const der = privateKey.export({ type: 'pkcs8', format: 'der' });
  if (marker.test(output) || output.includes(key.value.trim())
      || output.includes(der.toString('base64')))
    throw Error('private_key_material_remaining');
  return { code: output, manifest: {
    schema: 1, original_program_sha256: expectedHash, program_sha256: sha(output),
    bytes: Buffer.byteLength(output, 'utf8'), key_slot: 'response-envelope-v1',
    public_key_fingerprint_sha256: publicKeyFingerprint,
    helper_sha256: sha(helper), private_key_value_included: false,
    key_access: 'lazy_bundle_private_configuration',
    legacy_migration: 'exact_same_parent_predecessor_hash_and_public_key_fingerprint_only',
    imported_program_executed: false, non_key_business_bytes_preserved: true,
    patch_count: patches.length
  }};
}

function main() {
  const [input, output, expected] = process.argv.slice(2);
  if (!input || !output || !expected) throw Error('input_output_and_expected_hash_required');
  const destination = path.resolve(output);
  const allowed = path.join(ROOT, 'android', 'build') + path.sep;
  if (!destination.startsWith(allowed) || fs.existsSync(destination))
    throw Error('new_ignored_build_output_required');
  const source = fs.readFileSync(input, 'utf8');
  const helper = fs.readFileSync(path.join(ROOT, 'extensions/catpaw-service/private-key-store.cjs'), 'utf8');
  const result = transform(source, expected, helper);
  fs.mkdirSync(destination, { recursive: true });
  fs.writeFileSync(path.join(destination, 'index.cjs'), result.code, { flag: 'wx' });
  fs.writeFileSync(path.join(destination, 'service-manifest.json'),
    JSON.stringify(result.manifest, null, 2) + '\n', { flag: 'wx' });
  console.log('PASS static key removal; other privacy review and runtime acceptance remain pending');
}

module.exports = { transform };
if (require.main === module) {
  try { main(); } catch (_) {
    // Parser errors can contain source snippets. Never print imported-program exceptions.
    console.error('STOP service preparation rejected; no private program values output');
    process.exitCode = 1;
  }
}
