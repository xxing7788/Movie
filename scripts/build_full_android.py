"""Offline full-source Android build after mandatory verified-code regression gate.

Uses only explicitly selected, pre-populated tools/cache and an existing key.
Never invokes ADB, downloads, regenerates a key, or reuses an old build directory.
"""
from pathlib import Path
import argparse
import datetime
import hashlib
import json
import os
import subprocess
import sys
import zipfile

ROOT = Path(__file__).resolve().parents[1]


def source_snapshot(root):
    files = {}
    for directory in ('android/src/main', 'android/tests', 'shared/java', 'shared/catpaw', 'shared/ui-spec', 'shared/live', 'scripts', 'extensions'):
        for path in (root/directory).rglob('*'):
            if path.relative_to(root).parts[:3] == ('extensions', 'catpaw-service', 'state'):
                continue  # Runtime secrets/accounts are neither source nor build inputs.
            if path.is_file() and '__pycache__' not in path.parts:
                files[path.relative_to(root).as_posix()] = hashlib.sha256(path.read_bytes()).hexdigest()
    for path in (root/'android').glob('*.json'):
        files[path.relative_to(root).as_posix()] = hashlib.sha256(path.read_bytes()).hexdigest()
    return files


def preflight(args):
    from android_build_support import sha, requires_android_dependency
    from android_feature_gate import contract
    from build_python_android import TARGETS, STDLIB, PYTHON_VERSION, PURE_DEPS
    from prepare_catpaw_runtime import ASSETS
    from prepare_android_platform import JAR_SHA256
    checks = []
    def required(path, digest=None):
        path = Path(path)
        ok = path.is_file()
        actual = sha(path) if ok and digest else None
        if digest:
            ok = ok and actual == digest
        checks.append({'path': str(path), 'ok': ok, 'sha256': actual, 'expected_sha256': digest})
    suffix = '.exe' if os.name == 'nt' else ''
    for name in ('java', 'javac', 'keytool'):
        required(args.jdk/'bin'/(name+suffix))
    for name in ('aapt', 'aapt2', 'zipalign'):
        required(args.sdk/(name+suffix))
    for name in ('d8.jar', 'apksigner.jar'):
        required(args.sdk/'lib'/name)
    tc = args.ndk/'toolchains/llvm/prebuilt'/('windows-x86_64' if os.name == 'nt' else 'darwin-x86_64' if sys.platform == 'darwin' else 'linux-x86_64')
    required(args.ndk/'source.properties')
    for name in ('clang', 'llvm-nm'):
        required(tc/'bin'/(name+suffix))
    required(args.dependencies_root/'tools/android-35/android.jar', JAR_SHA256)
    for manifest in ('dependencies.json', 'media-dependencies.json', 'torrent-dependencies.json', 'decoder-dependencies.json'):
        for item in json.loads((ROOT/'android'/manifest).read_text('utf-8')):
            if requires_android_dependency(item, args.include_mobile):
                required(args.dependencies_root/'tools/java-dependencies'/item['url'].rsplit('/', 1)[-1], item['sha256'])
    url, digest = ASSETS['android']
    required(args.dependencies_root/'tools/catpaw'/url.rsplit('/', 1)[-1], digest)
    for abi, (_, digest, _) in TARGETS.items():
        if abi != 'armeabi-v7a' and not args.include_mobile:
            continue
        required(args.dependencies_root/'tools/python-android'/f'target-{PYTHON_VERSION}-{abi}.zip', digest)
    required(args.dependencies_root/'tools/python-android'/f'target-{PYTHON_VERSION}-stdlib-pyc.zip', STDLIB[1])
    for name, _, digest, _, _ in PURE_DEPS:
        required(args.dependencies_root/'tools/python-android/deps'/name, digest)
    for path, digest in contract(ROOT)['tvbox_input_sha256'].items():
        if args.include_mobile or not path.startswith('android/tvbox-native/arm64-v8a/'):
            required(args.dependencies_root/path, digest)
    resources = json.loads((ROOT/'android/source-resource-lock.json').read_text('utf-8'))
    for path, digest in resources['files'].items():
        required(ROOT/path, digest)
    errors = []
    prop = args.ndk/'source.properties'
    if prop.is_file() and '28.2.13676358' not in prop.read_text():
        errors.append('Pinned NDK 28.2.13676358 required')
    for name in ('MARCOMOVIE_ANDROID_RUNTIME_ARCHIVE', 'MARCOMOVIE_ANDROID_RUNTIME_SHA256', 'MARCOMOVIE_RUNTIME_CACHE', 'MARCOMOVIE_QUICKJS_TOOLCHAIN', 'MARCOMOVIE_NDK_TOOLCHAIN'):
        if os.environ.get(name):
            errors.append('Implicit runtime/toolchain override not accepted: '+name)
    return {'complete': all(c['ok'] for c in checks) and not errors, 'checks': checks, 'errors': errors,
            'editions': ['tv', 'mobile'] if args.include_mobile else ['tv'],
            'offline': True, 'downloads': False, 'tv_or_adb_access': False}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ('jdk', 'sdk', 'ndk', 'dependencies-root', 'output'):
        parser.add_argument('--'+name, type=Path, required=True)
    parser.add_argument('--verified', type=Path)
    parser.add_argument('--keystore', type=Path)
    parser.add_argument('--expected-signer-sha256')
    parser.add_argument('--include-mobile', action='store_true', help='Explicitly also build mobile (default: TV only)')
    parser.add_argument('--check-only', action='store_true')
    args = parser.parse_args()
    for name in ('jdk', 'sdk', 'ndk', 'dependencies_root', 'output'):
        setattr(args, name, getattr(args, name).resolve())
    os.environ.update(MARCOMOVIE_BUILD_OUTPUT=str(args.output), MARCOMOVIE_DEPENDENCIES_ROOT=str(args.dependencies_root))
    from android_build_support import build_root, sha
    build_root()  # Reject source/cache overlap BEFORE creating or deleting files.
    if args.output.exists() and any(p.name != 'preflight.json' for p in args.output.iterdir()):
        raise RuntimeError('Use a new isolated output directory; existing artifacts are never erased')
    report = preflight(args)
    args.output.mkdir(parents=True, exist_ok=True)
    (args.output/'preflight.json').write_text(json.dumps(report, indent=2)+'\n', 'utf-8')
    if not report['complete']:
        raise RuntimeError('Offline preflight failed; see '+str(args.output/'preflight.json'))
    print('PASS offline preflight: '+str(len(report['checks']))+' existing pinned artifacts/tools', flush=True)
    if args.check_only:
        return
    if not args.verified or not args.keystore or not args.expected_signer_sha256 or not os.environ.get('MARCOMOVIE_KEY_PASSWORD'):
        parser.error('Build requires --verified, existing --keystore, --expected-signer-sha256 and child environment MARCOMOVIE_KEY_PASSWORD')
    if not args.keystore.is_file():
        raise RuntimeError('Existing signing key required; no auto-generation')
    from build_verified_tv_update import validate_verified
    validate_verified(ROOT, args.verified)
    before = source_snapshot(ROOT)
    from source_provenance import build_identity, write_identity
    identity = build_identity(ROOT, before)
    write_identity(args.output/'build-identity.json', identity)
    (args.output/'source-inputs.json').write_text(json.dumps(before, indent=2)+'\n', 'utf-8')
    with (args.output/'engineering-checks.log').open('w', encoding='utf-8') as log:
        for script in ('android/tests/full_build_checks.py', 'scripts/test_catpaw_runtime_bundle.py'):
            subprocess.run([sys.executable, '-X', 'utf8', str(ROOT/script)],
                           cwd=ROOT, stdout=log, stderr=subprocess.STDOUT, check=True, timeout=120)
    env = dict(os.environ)
    env.update(MARCOMOVIE_JDK=str(args.jdk), MARCOMOVIE_BUILD_TOOLS=str(args.sdk),
               MARCOMOVIE_ANDROID_JAR=str(args.dependencies_root/'tools/android-35/android.jar'),
               ANDROID_NDK_HOME=str(args.ndk), MARCOMOVIE_BUILD_ONLINE='0',
               MARCOMOVIE_DIST_OUTPUT=str(args.output/'dist'), MARCOMOVIE_RELEASE='1',
               MARCOMOVIE_SIGNING_KEY=str(args.keystore.resolve()),
               MARCOMOVIE_EXPECTED_SIGNER_SHA256=args.expected_signer_sha256,
               MARCOMOVIE_INCLUDE_MOBILE='1' if args.include_mobile else '0')
    with (args.output/'build.log').open('w', encoding='utf-8') as log:
        process = subprocess.run([sys.executable, '-X', 'utf8', '-u', str(ROOT/'scripts/build_android.py')],
                                 cwd=ROOT, env=env, stdout=log, stderr=subprocess.STDOUT, timeout=1800)
    if process.returncode:
        raise RuntimeError('Full build failed without a release success record; see '+str(args.output/'build.log'))
    # Check the actual newly generated classes, not just the verified old JAR.
    subprocess.run([sys.executable, str(ROOT/'android/tests/run_api23_callback_checks.py'), str(args.output/'classes.jar')], check=True, cwd=ROOT)
    if before != source_snapshot(ROOT):
        raise RuntimeError('Build inputs changed during build; candidate must not be released')
    validate_verified(ROOT, args.verified)
    result = json.loads((args.output/'build-validation.json').read_text('utf-8'))
    if result.get('build_identity') != identity:
        raise RuntimeError('Build identity changed during build; candidate must not be released')
    editions = ['tv', 'mobile'] if args.include_mobile else ['tv']
    if result.get('editions') != editions or set(result.get('features', {})) != set(editions):
        raise RuntimeError('Build edition does not match the requested scope')
    for name in ('apk', 'mobile_apk') if args.include_mobile else ('apk',):
        with zipfile.ZipFile(args.output/'dist'/result[name]) as archive:
            if json.loads(archive.read('assets/build-identity.json')) != identity:
                raise RuntimeError('Packaged source identity differs from verified build inputs')
    result.update(verification_report=str(args.verified/'verification.json'),
                  verification_report_sha256=sha(args.verified/'verification.json'),
                  source_inputs_sha256=sha(args.output/'source-inputs.json'),
                  generated_jar_sha256=sha(args.output/'classes.jar'),
                  engineering_checks_log_sha256=sha(args.output/'engineering-checks.log'),
                  generated_dex_sha256={p.name:sha(p) for p in sorted((args.output/'dex').glob('*.dex'))},
                  local_full_build_complete=True, overall_optimization_complete=False)
    (args.output/'release-validation.json').write_text(json.dumps(result, indent=2)+'\n', 'utf-8')
    print('PASS strict full-source build; no TV installation. Record: '+str(args.output/'release-validation.json'))


if __name__ == '__main__':
    main()
