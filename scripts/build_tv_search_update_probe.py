"""Build same-signed temporary acceptance instrumentation offline; never invokes ADB.
Production classes are checked, but only probe classes are packaged. Signing
password must be supplied in the child-process environment, not CLI or logs.
"""
from pathlib import Path
import argparse
import hashlib
import json
import os
import re
import subprocess
import sys
import zipfile

from build_verified_tv_update import validate_verified
from tv_update import EXPECTED_SIGNER, signer_digest

ROOT = Path(__file__).resolve().parents[1]
DEFAULT_TOOLS = Path(os.environ.get('MARCOMOVIE_PROBE_TOOLS', 'missing-probe-tools'))
DEFAULT_DEPS = Path(os.environ.get('MARCOMOVIE_DEPENDENCIES_ROOT', 'missing-dependency-root'))


def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def merge_for_check(production, probe, output):
    """Check-only union, not packaged. Reject probe shadowing production classes."""
    names = set()
    with zipfile.ZipFile(output, 'x') as merged:
        for path in (production, probe):
            with zipfile.ZipFile(path) as source:
                for item in source.infolist():
                    if item.is_dir():
                        continue
                    if item.filename in names:
                        raise RuntimeError('Probe shadows production entry: '+item.filename)
                    names.add(item.filename)
                    merged.writestr(item, source.read(item.filename))


def cached_dependencies(root, destination):
    """Recheck manifest hashes, extract AAR classes locally. No network fallback."""
    paths, evidence = [], {}
    destination.mkdir()
    for filename in ('dependencies.json', 'media-dependencies.json',
                     'torrent-dependencies.json', 'decoder-dependencies.json'):
        for item in json.loads((ROOT/'android'/filename).read_text('utf-8')):
            if item.get('java_classes') is False:
                continue
            path = root/'tools/java-dependencies'/item['url'].rsplit('/', 1)[1]
            digest = sha(path)
            if digest != item['sha256']:
                raise RuntimeError('Cached dependency changed: '+path.name)
            if path.name in evidence:
                if evidence[path.name]['sha256'] != digest:
                    raise RuntimeError('Ambiguous cached dependency name')
                continue
            entry = {'sha256':digest}
            if path.suffix == '.jar':
                paths.append(path)
            elif path.suffix == '.aar':
                with zipfile.ZipFile(path) as archive:
                    content = archive.read('classes.jar')
                jar = destination/(path.stem+'.jar')
                with jar.open('xb') as stream:
                    stream.write(content)
                entry['classes_sha256'] = sha(jar)
                paths.append(jar)
            else:
                raise RuntimeError('Unsupported Java dependency type: '+path.name)
            evidence[path.name] = entry
    return paths, evidence


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--verified', type=Path, required=True)
    parser.add_argument('--class-name', default='TvSearchUpdateProbe')
    parser.add_argument('--instrumentation', action='append', default=[], help='Additional entry class from --extra-source')
    parser.add_argument('--test-package', default='com.pilipala.marcomovie.searchupdatetest')
    parser.add_argument('--out', type=Path, required=True, help='New, exclusive evidence directory')
    parser.add_argument('--extra-source', type=Path, action='append', default=[])
    parser.add_argument('--sdk', type=Path, default=DEFAULT_TOOLS/'bt35')
    parser.add_argument('--jdk', type=Path, default=DEFAULT_TOOLS/'jdk')
    parser.add_argument('--dependencies-root', type=Path, default=DEFAULT_DEPS)
    parser.add_argument('--android-jar', type=Path)
    parser.add_argument('--keystore', type=Path)
    parser.add_argument('--key-alias', default='marcomovie')
    parser.add_argument('--password-env', default='MARCOMOVIE_KEY_PASSWORD')
    args = parser.parse_args(argv)
    names = [args.class_name, *args.instrumentation]
    if len(set(names)) != len(names) or any(not re.fullmatch(r'[A-Za-z][A-Za-z0-9_]*', name) for name in names):
        parser.error('Unique simple Java entry class names required')
    if not re.fullmatch(r'com\.pilipala\.marcomovie\.[a-z0-9]+', args.test_package):
        parser.error('Explicit temporary test package required')
    if not args.password_env.isidentifier() or not os.environ.get(args.password_env):
        parser.error('Signing password must be supplied in the named child-process environment')
    out = args.out.resolve()
    if out.exists() or not out.is_relative_to(ROOT/'android/build'):
        parser.error('Choose a new output directory under android/build; existing evidence is never overwritten')
    verified = args.verified.resolve()
    validate_verified(ROOT, verified)
    sources = [ROOT/'android/tests/device'/(args.class_name+'.java'),
               *(source.resolve() for source in args.extra_source)]
    if len(set(sources)) != len(sources) or any(not source.is_file() or source.suffix != '.java' for source in sources):
        parser.error('Unique existing Java probe sources required')
    if not set(names).issubset({source.stem for source in sources}):
        parser.error('Every instrumentation entry must have an explicit source')
    android = (args.android_jar or args.dependencies_root/'tools/android-35/android.jar').resolve()
    keystore = (args.keystore or args.dependencies_root/'android/private/development.p12').resolve()
    suffix = '.exe' if os.name == 'nt' else ''
    aapt, align = args.sdk/('aapt2'+suffix), args.sdk/('zipalign'+suffix)
    java, javac = args.jdk/'bin'/('java'+suffix), args.jdk/'bin'/('javac'+suffix)
    for path in (android, keystore, aapt, align, java, javac, args.sdk/'lib/d8.jar', args.sdk/'lib/apksigner.jar'):
        if not path.is_file():
            raise RuntimeError('Missing local build input: '+str(path))
    out.mkdir(parents=True, exist_ok=False)
    record = {'complete':False, 'adb_executed':False, 'downloads':False,
              'production_apk_changed':False, 'device_acceptance_performed':False,
              'package':args.test_package, 'instrumentation':names,
              'source_sha256':{str(source):sha(source) for source in sources},
              'production_jar_sha256':sha(verified/'production-classes.jar'),
              'verification_report_sha256':sha(verified/'verification.json')}

    def run(name, command):
        result = subprocess.run(list(map(str, command)), capture_output=True, timeout=180)
        output = (result.stdout+result.stderr).decode('utf-8', errors='replace')
        (out/(name+'.log')).write_text(output, 'utf-8')
        if result.returncode:
            raise RuntimeError(name+' failed; see local probe log')
        print('PASS '+name, flush=True)
        return output

    try:
        dependencies, record['dependencies'] = cached_dependencies(args.dependencies_root, out/'dependencies')
        classpath = [verified/'production-classes.jar', *dependencies]
        manifest = out/'AndroidManifest.xml'
        manifest.write_text('<manifest xmlns:android="http://schemas.android.com/apk/res/android" '
            f'package="{args.test_package}"><uses-sdk android:minSdkVersion="23" android:targetSdkVersion="28"/>'
            '<application android:label="MarcoMovie temporary acceptance"/>'
            + ''.join(f'<instrumentation android:name="com.pilipala.marcomovie.{name}" '
                      'android:targetPackage="com.pilipala.marcomovie"/>' for name in names)+'</manifest>', 'utf-8')
        run('resources', [aapt, 'link', '-o', out/'resources.apk', '--manifest', manifest, '-I', android])
        classes = out/'classes'; classes.mkdir()
        run('compile', [javac, '-encoding', 'UTF-8', '-source', '8', '-target', '8', '-Xlint:-options',
            '-cp', os.pathsep.join(map(str, [android, *classpath])), '-d', classes, *sources])
        jar = out/'classes.jar'
        with zipfile.ZipFile(jar, 'x') as archive:
            for path in sorted(classes.rglob('*.class')):
                archive.write(path, path.relative_to(classes).as_posix())
        with zipfile.ZipFile(jar) as archive:
            compiled = set(archive.namelist())
        if any('com/pilipala/marcomovie/'+name+'.class' not in compiled for name in names):
            raise RuntimeError('Instrumentation entry not compiled')
        union = out/'api23-check-only.jar'
        merge_for_check(verified/'production-classes.jar', jar, union)
        run('api23', [sys.executable, ROOT/'android/tests/run_api23_callback_checks.py', union])
        dex = out/'dex'; dex.mkdir()
        output = run('dex', [java, '-cp', args.sdk/'lib/d8.jar', 'com.android.tools.r8.D8', '--min-api', '23',
            '--lib', android, *[value for path in classpath for value in ('--classpath', path)], '--output', dex, jar])
        if 'required for default or static interface methods desugaring' in output:
            raise RuntimeError('Incomplete interface classpath; refusing unsafe probe APK')
        with zipfile.ZipFile(out/'resources.apk') as old, zipfile.ZipFile(out/'unsigned.apk', 'x', zipfile.ZIP_DEFLATED) as new:
            for entry in old.infolist():
                new.writestr(entry, old.read(entry.filename))
            for path in sorted(dex.glob('*.dex')):
                new.write(path, path.name)
        run('align', [align, '4', out/'unsigned.apk', out/'aligned.apk'])
        apk = out/'search-update-probe.apk'
        run('sign', [java, '-jar', args.sdk/'lib/apksigner.jar', 'sign', '--ks', keystore,
            '--ks-key-alias', args.key_alias, '--ks-pass', 'env:'+args.password_env, '--out', apk, out/'aligned.apk'])
        output = run('verify-signature', [java, '-jar', args.sdk/'lib/apksigner.jar', 'verify', '--verbose', '--print-certs', apk])
        if signer_digest(output) != EXPECTED_SIGNER:
            raise RuntimeError('Probe signer differs from authorized project signer')
        run('verify-alignment', [align, '-c', '4', apk])
        validate_verified(ROOT, verified)
        if record['source_sha256'] != {str(source):sha(source) for source in sources}:
            raise RuntimeError('Probe sources changed during build')
        record.update(complete=True, apk=str(apk), sha256=sha(apk), signer_sha256=EXPECTED_SIGNER,
                      classes_sha256=sha(jar), dex_sha256={path.name:sha(path) for path in sorted(dex.glob('*.dex'))})
    except Exception as error:
        record['failure_type'] = type(error).__name__
        raise
    finally:
        (out/'build-record.json').write_text(json.dumps(record, ensure_ascii=False, indent=2)+'\n', 'utf-8')
    print('Temporary test APK ready; no TV command executed: '+str(apk))
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
