"""Actual local Git + deterministic identity and signing-boundary regressions; no TV/network."""
from pathlib import Path
import ast
import contextlib
import io
import json
import subprocess
import sys
import tempfile
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT/'scripts'))
from source_provenance import build_identity, canonical_source_digest, repository_state, write_identity
from repository_guard import inspect_file, check_repository
from signing_config import require_signing_password
from build_full_android import source_snapshot

checks = 0


def check(ok, label):
    global checks
    if not ok:
        raise AssertionError(label)
    checks += 1


def refuses(action, label):
    try:
        action()
    except (ValueError, RuntimeError):
        check(True, label)
    else:
        raise AssertionError(label)


def git(root, *args):
    return subprocess.run(['git', '-C', str(root), *args], stdout=subprocess.PIPE,
                          stderr=subprocess.PIPE, check=True, timeout=15).stdout


inputs = {'b': '1'*64, 'a': '0'*64}
check(canonical_source_digest(inputs) == canonical_source_digest(dict(reversed(list(inputs.items())))), 'source order is irrelevant')
check(canonical_source_digest(inputs) != canonical_source_digest({'a':'0'*64, 'b':'2'*64}), 'changed source cannot retain its build id')
for value in [{}, [], {'a':'not-a-digest'}, {'a':'A'*64}]:
    refuses(lambda value=value: canonical_source_digest(value), 'invalid input manifest refused')

with tempfile.TemporaryDirectory(prefix='source-identity-') as temporary:
    root = Path(temporary)
    parent = root/'parent'; parent.mkdir()
    check(repository_state(parent) == {'git_present':False,'git_commit':None,'git_dirty':None}, 'no repository is unknown, not clean')
    git(parent, 'init', '-b', 'codex/fixture')
    git(parent, 'config', '--local', 'core.autocrlf', 'false')
    check(repository_state(parent)['git_dirty'] is None, 'unborn repository does not fabricate clean state')
    (parent/'.gitignore').write_bytes((ROOT/'.gitignore').read_bytes())
    (parent/'source.txt').write_text('synthetic reviewed bytes\n', 'utf-8')
    git(parent, 'add', '--', '.gitignore', 'source.txt')
    git(parent, '-c', 'user.name=Local Test', '-c', 'user.email=test@example.invalid',
        '-c', 'commit.gpgsign=false', 'commit', '-m', 'synthetic fixture')
    state = repository_state(parent)
    check(state['git_present'] and state['git_dirty'] is False and len(state['git_commit']) >= 40, 'actual clean commit is bound')
    child = parent/'child'; child.mkdir()
    check(repository_state(child)['git_present'] is False and repository_state(child)['git_commit'] is None, 'parent workspace commit is never borrowed')
    ignored = ['android/build/probe.json', 'android/private/development.p12', 'tools/cache.bin',
               'signing.local.json', '.env', 'trace.log', 'repair.diff', 'old.apk',
               'node_modules/local.js', 'old_patch.py', '_netdisk_fix_backup_local/secret.txt',
               'extensions/catpaw-service/state/movie-private-keys.json',
               'extensions/catpaw-service/state/account-fixture.json']
    for name in ignored:
        target = parent/name; target.parent.mkdir(parents=True, exist_ok=True); target.write_bytes(b'synthetic local-only data')
        check(bool(git(parent, 'check-ignore', '--', name).strip()), 'private/generated path is ignored')
    check(repository_state(parent)['git_dirty'] is False, 'ignored build/signing evidence does not dirty source state')
    check(not any(name.startswith('extensions/catpaw-service/state/') for name in source_snapshot(parent)),
          'private service state is never a source digest input')
    (parent/'new.txt').write_text('new source', 'utf-8')
    check(repository_state(parent)['git_dirty'] is True, 'untracked source prevents clean claim')
    (parent/'new.txt').unlink()
    (parent/'source.txt').write_text('changed reviewed source', 'utf-8')
    check(repository_state(parent)['git_dirty'] is True, 'modified tracked source prevents clean claim')
    staged = parent/'staged_fixture.txt'
    staged.write_bytes(b'ghp_' + b'Z'*36)
    git(parent, 'add', '--', staged.name)
    staged.write_text('clean working file does not erase staged bytes', 'utf-8')
    report = check_repository(parent)
    check(not report['passed'] and any('github_PAT' in row['kinds'] for row in report['findings']),
          'actual staged credential canary cannot be hidden by cleaning working file')
    check('Z'*36 not in json.dumps(report), 'admission findings never export matched values')
    with patch('source_provenance.subprocess.run', side_effect=OSError('fixture missing Git')):
        check(repository_state(parent)['git_dirty'] is None, 'Git failure never becomes clean')
    identity = build_identity(child, inputs)
    out = root/'output/build-identity.json'; write_identity(out, identity)
    check(json.loads(out.read_text('utf-8')) == identity and identity['build_id'].startswith('src-'), 'written identity is deterministic JSON')
    check(identity['source_sha256'] == canonical_source_digest(inputs), 'short id retains full source checksum')
    # Current snapshot must include the actual packaged live catalogue.
    live = child/'shared/live/channels.txt'; live.parent.mkdir(parents=True); live.write_text('synthetic', 'utf-8')
    check('shared/live/channels.txt' in source_snapshot(child), 'live asset cannot evade source fingerprint')

for value in [None, '', 0, False, b'not-a-string']:
    refuses(lambda value=value: require_signing_password({'MARCOMOVIE_KEY_PASSWORD':value}), 'missing signing configuration fails closed')
fixture = {'MARCOMOVIE_KEY_PASSWORD':'synthetic-fixture-only'}
before = dict(fixture)
with contextlib.redirect_stdout(io.StringIO()) as output:
    check(require_signing_password(fixture) == fixture['MARCOMOVIE_KEY_PASSWORD'], 'private supplied signing value preserved')
check(fixture == before and not output.getvalue(), 'credential helper neither changes nor prints private environment')

unsafe = "env.setdefault('MARCOMOVIE_KEY_PASSWORD', 'synthetic-unsafe-fixture')"
check('literal_credential_default' in inspect_file('scripts/unsafe.py', unsafe.encode()), 'semantic credential default detected without values')
check('private_key' in inspect_file('fixture.txt', b'-----BEGIN '+b'PRIVATE KEY-----'), 'private key marker blocked')
check('github_PAT' in inspect_file('fixture.txt', b'ghp_'+b'Z'*36), 'synthetic token format blocked')
for name in ['android/build/helper.json', 'android/private/key.p12', 'signing.local.env', '.env', 'old.apk',
             'extensions/catpaw-service/state/movie-private-keys.json', 'extensions/catpaw-service/state/.movie-private-fixture']:
    check('private_or_generated_file' in inspect_file(name, b''), 'force-added private/generated file still blocked')
for name in ['build_android.py', 'build_tv_gold_login_apk.py', 'build_tv_history_cat_apk.py',
             'build_tv_history_source_probe.py', 'build_tv_search_relogin_apk.py',
             'build_tv_silent_probe.py', 'build_tv_v2_test_apk.py']:
    data = (ROOT/'scripts'/name).read_bytes()
    check('literal_credential_default' not in inspect_file('scripts/'+name, data), 'maintained signing entry has no literal fallback')
print('ALL PASS source_provenance_checks:', checks, '; actual temporary Git, no TV/signing/network commands')
