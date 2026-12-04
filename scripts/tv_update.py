"""Offline-first TV release validation, opt-in same-signature upgrade and sampling.

Default mode=plan never invokes ADB. Every device command requires a confirmed
window and one explicit address. No scan, retry loop, uninstall, data clearing,
installation-policy changes, playback launch or audio change is implemented.
"""
from pathlib import Path
import argparse
import datetime
import hashlib
import ipaddress
import json
import os
import re
import shutil
import subprocess
import zipfile

from android_build_support import sha
from build_full_android import source_snapshot
from build_verified_tv_update import validate_verified
from collect_tv_resource_snapshot import collect, validate_sampling

ROOT = Path(__file__).resolve().parents[1]
PACKAGE = 'com.pilipala.marcomovie'
EXPECTED_SIGNER = '7fa0b67512ddc7bfc75af7c45d5290d893b9bac899e961ab6990a4dd3ff55be2'
SCENARIOS = ('home_idle', 'category_roundtrip', 'search_roundtrip', 'playback_steady_exo',
             'playback_steady_ijk', 'playback_steady_mpv', 'playback_steady_system',
             'playback_paused', 'seek_recovery_exo', 'live_steady_exo',
             'background_return', 'private_roundtrip', 'account_cancel_retry')


def read(path):
    return json.loads(Path(path).read_text('utf-8-sig'))


def write_new(path, value):
    with Path(path).open('x', encoding='utf-8') as stream:
        json.dump(value, stream, ensure_ascii=False, indent=2)
        stream.write('\n')


def device_address(value):
    match = re.fullmatch(r'(\d{1,3}(?:\.\d{1,3}){3}):(\d{1,5})', value or '')
    if not match or not 1 <= int(match[2]) <= 65535:
        raise ValueError('One explicit IPv4:port TV address is required')
    address = ipaddress.IPv4Address(match[1])
    if not any(address in ipaddress.IPv4Network(block) for block in ('10.0.0.0/8','172.16.0.0/12','192.168.0.0/16')):
        raise ValueError('TV address must be an explicit private LAN address')
    return str(address)+':'+str(int(match[2]))


def digest(value):
    if not isinstance(value, str) or not re.fullmatch(r'[a-fA-F0-9]{64}', value):
        raise ValueError('An explicit SHA-256 digest is required')
    return value.lower()


def require_window(mode, confirmed, device, adb):
    if mode == 'plan':
        return None
    if not confirmed:
        raise ValueError('Confirm a suitable TV window before ANY ADB command')
    selected = device_address(device)
    if adb is None or not Path(adb).is_file():
        raise ValueError('Existing ADB executable required; no download attempted')
    return selected


def output_directory(path, root=ROOT, protected=()):
    path = Path(path).resolve()
    if path == root or root.is_relative_to(path) or any(path.is_relative_to(root/n) for n in
            ('android/src', 'android/tests', 'shared', 'scripts', 'tools', 'docs', '.git')):
        raise ValueError('Output must be an isolated, new artifact directory')
    for item in protected:
        item = Path(item).resolve()
        if path == item or item.is_relative_to(path) or path.is_relative_to(item):
            raise ValueError('Output must not overlap release inputs')
    if path.exists():
        raise ValueError('Existing output is never overwritten; choose a new directory')
    return path


def package_info(text):
    rows = re.findall(r"^package: name='([^']+)' versionCode='(\d+)' versionName='([^']*)'", text, re.M)
    sdk = re.findall(r"^sdkVersion:'(\d+)'", text, re.M)
    if len(rows) != 1 or len(sdk) != 1 or rows[0][0] != PACKAGE:
        raise RuntimeError('Unexpected APK package/minimum SDK metadata')
    return {'package': rows[0][0], 'version_code': int(rows[0][1]), 'version': rows[0][2], 'min_sdk': int(sdk[0])}


def signer_digest(text):
    values = re.findall(r'^Signer #\d+ certificate SHA-256 digest:\s*([a-fA-F0-9]{64})\s*$', text, re.M)
    if len(values) != 1:
        raise RuntimeError('A single verified APK signer is required')
    return values[0].lower()


class LocalTools:
    def __init__(self, sdk, jdk, output):
        suffix = '.exe' if os.name == 'nt' else ''
        self.aapt = Path(sdk)/('aapt'+suffix)
        self.align = Path(sdk)/('zipalign'+suffix)
        self.java = Path(jdk)/'bin'/('java'+suffix)
        self.signer = Path(sdk)/'lib/apksigner.jar'
        self.output = Path(output)
        if not all(path.is_file() for path in (self.aapt, self.align, self.java, self.signer)):
            raise ValueError('Existing local SDK/JDK tools required; no download attempted')

    def run(self, name, arguments, cwd=None):
        result = subprocess.run(list(map(str, arguments)), cwd=cwd, capture_output=True, timeout=90)
        text = (result.stdout+result.stderr).decode('utf-8', errors='replace')
        # These tools only inspect public APK metadata; no signing secrets supplied.
        (self.output/(name+'.log')).write_text(text, 'utf-8')
        if result.returncode:
            raise RuntimeError('Local APK verification failed: '+name)
        return text

    def inspect(self, path, name, alignment=False):
        path = Path(path).resolve()
        if not re.fullmatch(r'[a-z0-9-]+', name):
            raise ValueError('An internal ASCII inspection label is required')
        if not re.fullmatch(r'[A-Za-z0-9][A-Za-z0-9._-]*\.apk', path.name):
            # Older Windows aapt/zipalign cannot open a Unicode argv path. Use
            # an English relative filename, with Unicode cwd passed via the OS.
            # Only APK bytes are copied, exclusively; no credentials are involved.
            expected = sha(path)
            alias = self.output/(name+'-input.apk')
            with path.open('rb') as source, alias.open('xb') as destination:
                shutil.copyfileobj(source, destination, 1024*1024)
            if sha(alias) != expected:
                raise RuntimeError('APK changed during public inspection copy')
            path = alias.resolve()
        result = package_info(self.run(name+'-badging', [self.aapt, 'dump', 'badging', path.name], cwd=path.parent))
        result['signer_sha256'] = signer_digest(self.run(name+'-signature',
            [self.java, '-jar', self.signer, 'verify', '--verbose', '--print-certs', path.name], cwd=path.parent))
        if alignment:
            self.run(name+'-alignment', [self.align, '-c', '4', path.name], cwd=path.parent)
        return result


def candidate(root, pipeline_path, apk_path, tools):
    pipeline_path = Path(pipeline_path).resolve()
    pipeline = read(pipeline_path)
    if pipeline.get('complete') is not True:
        raise RuntimeError('Complete local build pipeline required')
    release_path = Path(pipeline['release_validation']).resolve()
    if sha(release_path) != pipeline['release_validation_sha256']:
        raise RuntimeError('Release receipt hash changed')
    release = read(release_path)
    if any(release.get(key) is not True for key in ('local_full_build_complete', 'signature_verified',
            'zipalign_verified', 'full_function_gate', 'offline')) or release.get('package') != PACKAGE:
        raise RuntimeError('Strict, full-function offline build receipt required')
    if release.get('signer_sha256') != EXPECTED_SIGNER:
        raise RuntimeError('Release signer differs from project signer')
    full = release_path.parent
    inputs = full/'source-inputs.json'
    if sha(inputs) != release.get('source_inputs_sha256') or read(inputs) != source_snapshot(root):
        raise RuntimeError('Current full source/build inputs differ from the verified build')
    verified_path = Path(pipeline['verification']).resolve()
    if verified_path != Path(release['verification_report']).resolve() or sha(verified_path) != release.get('verification_report_sha256'):
        raise RuntimeError('Verification report binding changed')
    verification, _ = validate_verified(root, verified_path.parent)
    if sha(full/'classes.jar') != release.get('generated_jar_sha256'):
        raise RuntimeError('Full-build JAR changed')
    actual_dex = {path.name:sha(path) for path in (full/'dex').glob('*.dex')}
    if not actual_dex or actual_dex != release.get('generated_dex_sha256'):
        raise RuntimeError('Full-build DEX changed')
    if actual_dex != verification.get('dex_sha256'):
        raise RuntimeError('Full-build DEX differs from the regression-tested DEX')
    if sha(full/'engineering-checks.log') != release.get('engineering_checks_log_sha256'):
        raise RuntimeError('Engineering evidence changed')
    # Install exactly the TV artifact, never a mobile APK with a matching package.
    built = full/'dist'/release['apk']
    if Path(release['apk']).name != release['apk'] or not str(release['apk']).endswith('.apk'):
        raise RuntimeError('Invalid TV artifact filename')
    apk = Path(apk_path).resolve() if apk_path else built
    if sha(built) != release['sha256'] or sha(apk) != release['sha256'] or apk.stat().st_size != release['bytes']:
        raise RuntimeError('TV APK differs from full-build receipt')
    with zipfile.ZipFile(apk) as archive:
        names = archive.namelist()
        if len(names) != len(set(names)) or archive.testzip() is not None:
            raise RuntimeError('Invalid or duplicate APK entries')
        if {name:hashlib.sha256(archive.read(name)).hexdigest() for name in names if re.fullmatch(r'classes(?:\d+)?\.dex', name)} != actual_dex:
            raise RuntimeError('Packaged DEX differs from full build')
        native = {name:hashlib.sha256(archive.read(name)).hexdigest() for name in names if name.startswith('lib/') and name.endswith('.so')}
        if not native or native != release['features']['tv']['native_sha256']:
            raise RuntimeError('Packaged native features differ from full build')
    meta = tools.inspect(apk, 'candidate', alignment=True)
    if any(meta[key] != release[key] for key in ('package', 'version_code', 'version', 'min_sdk', 'signer_sha256')):
        raise RuntimeError('Actual APK metadata differs from receipt')
    return {'apk':str(apk), 'sha256':sha(apk), 'bytes':apk.stat().st_size, **meta,
            'pipeline':str(pipeline_path), 'pipeline_sha256':sha(pipeline_path),
            'verification_report':str(verified_path), 'verification_report_sha256':sha(verified_path),
            'source_inputs_sha256':sha(inputs), 'local_jobs':len(verification['results']),
            'device_acceptance_complete':False}


class Device:
    def __init__(self, executable, address):
        self.executable = str(executable)
        self.address = device_address(address)

    def run(self, *arguments, timeout=20):
        return subprocess.run([self.executable, '-s', self.address, *map(str, arguments)],
                              capture_output=True, timeout=timeout)

    def text(self, *arguments, timeout=20):
        result = self.run(*arguments, timeout=timeout)
        if result.returncode:
            raise RuntimeError('Specified TV command failed: '+arguments[0])
        return result.stdout.decode('utf-8', errors='replace').strip()

    def ready(self, connect_once=False):
        if connect_once:
            self.text('connect', self.address, timeout=25)
        if self.text('get-state') != 'device':
            raise RuntimeError('Specified TV is not online; no scan or automatic retry')

    def package(self):
        paths = self.text('shell', 'pm', 'path', PACKAGE).splitlines()
        if len(paths) != 1 or not paths[0].startswith('package:'):
            raise RuntimeError('Existing single-base application required; split/absent package refused')
        path = paths[0][len('package:'):]
        if not re.fullmatch(r'/data/app/[A-Za-z0-9_~+=./-]+\.apk', path) or '..' in path.split('/'):
            raise RuntimeError('Unexpected installed APK path')
        raw = self.text('shell', 'dumpsys', 'package', PACKAGE)
        uid = re.findall(r'^\s*userId=(\d+)\s*$', raw, re.M)
        version = re.findall(r'^\s*versionCode=(\d+)(?:\s|$)', raw, re.M)
        if len(uid) != 1 or len(version) != 1:
            raise RuntimeError('Installed package UID/version are ambiguous')
        return {'path':path, 'uid':int(uid[0]), 'version_code':int(version[0]), 'sha256':self.file_digest(path)}

    def file_digest(self, path):
        # Android shell arguments must be safe even on ADB implementations that
        # concatenate argv. Path is validated; no user expression enters shell.
        value = self.text('shell', 'sha256sum', path)
        match = re.fullmatch(r'([a-fA-F0-9]{64})\s+\*?'+re.escape(path), value)
        if not match:
            raise RuntimeError('Unrecognized installed APK checksum response')
        return match[1].lower()


def install(device, selected, tools, output, state, save):
    before = device.package()
    state['before'] = before
    save()
    if before['version_code'] > selected['version_code']:
        raise RuntimeError('Downgrade refused; no -d/uninstall/data-clear fallback')
    sdk = device.text('shell', 'getprop', 'ro.build.version.sdk')
    abis = device.text('shell', 'getprop', 'ro.product.cpu.abilist')
    if not abis:
        abis = device.text('shell', 'getprop', 'ro.product.cpu.abi')
    if not sdk.isdigit() or int(sdk) < selected['min_sdk'] or 'armeabi-v7a' not in abis.split(','):
        raise RuntimeError('TV SDK/ABI cannot run this ARM32 candidate')
    backup = Path(output)/'installed-before.apk'
    if backup.exists():
        raise RuntimeError('Existing installed APK backup must not be overwritten')
    result = device.run('pull', before['path'], backup, timeout=180)
    if result.returncode or not backup.is_file() or sha(backup) != before['sha256']:
        raise RuntimeError('Installed APK backup failed or changed during pull')
    old = tools.inspect(backup, 'installed-before')
    state['backup'] = {'apk':str(backup), 'sha256':sha(backup), **old,
                       'ordinary_reinstall_rollback_same_version':old['version_code'] == selected['version_code']}
    save()
    if old['signer_sha256'] != selected['signer_sha256'] or old['signer_sha256'] != EXPECTED_SIGNER:
        raise RuntimeError('Installed signer differs; refusing to risk user data')
    if old['version_code'] != before['version_code']:
        raise RuntimeError('Installed package metadata changed during backup')
    if device.package() != before or sha(Path(selected['apk'])) != selected['sha256']:
        raise RuntimeError('TV/local package changed before upgrade; no install attempted')
    # Journal before the only mutating ADB command. A timeout is an unknown
    # outcome, never success or an excuse for an automatic retry/rollback.
    state['install_attempted'] = True
    state['install_outcome'] = 'pending_or_unknown'
    save()
    result = device.run('install', '-r', selected['apk'], timeout=240)
    text = (result.stdout+result.stderr).decode('utf-8', errors='replace')
    if result.returncode or not re.search(r'^Success\s*$', text, re.M):
        state['install_outcome'] = 'failed_or_unconfirmed'
        save()
        raise RuntimeError('Normal overlay install failed/unconfirmed; no policy override or data-destructive fallback')
    state['install_outcome'] = 'package_manager_success_not_yet_verified'
    save()
    after = device.package()
    state['after'] = after
    if after['uid'] != before['uid'] or after['sha256'] != selected['sha256'] or after['version_code'] != selected['version_code']:
        raise RuntimeError('Post-install UID/hash/version verification failed; no automatic rollback')
    state['install_outcome'] = 'installed_hash_uid_version_verified'
    state['installed'] = True
    state['account_settings_preservation'] = 'same UID and no data-clear/uninstall commands; actual in-app content still needs functional verification'
    save()


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--mode', choices=('plan', 'install', 'sample'), default='plan')
    parser.add_argument('--pipeline', type=Path, required=True)
    parser.add_argument('--apk', type=Path)
    parser.add_argument('--sdk', type=Path, required=True)
    parser.add_argument('--jdk', type=Path, required=True)
    parser.add_argument('--out', type=Path, required=True)
    parser.add_argument('--adb', type=Path)
    parser.add_argument('--device')
    parser.add_argument('--confirm-tv-available', action='store_true')
    parser.add_argument('--connect-once', action='store_true')
    parser.add_argument('--sample-role', choices=('baseline', 'candidate'))
    parser.add_argument('--expected-baseline-sha256')
    parser.add_argument('--scenario', choices=SCENARIOS, help='Built-in non-private scenario ID; never a URL/title/token')
    parser.add_argument('--samples', type=int, default=10)
    parser.add_argument('--interval', type=float, default=2)
    args = parser.parse_args(argv)
    try:
        address = require_window(args.mode, args.confirm_tv_available, args.device, args.adb)
        if args.mode == 'plan' and args.connect_once:
            raise ValueError('Offline plan does not connect; omit --connect-once')
        if args.mode == 'sample':
            validate_sampling(args.samples, args.interval)
            if not args.sample_role or args.scenario not in SCENARIOS:
                raise ValueError('Sampling requires an explicit role and non-private scenario label')
            if args.sample_role == 'baseline':
                digest(args.expected_baseline_sha256)
        output = output_directory(args.out, protected=(args.pipeline.parent, args.sdk, args.jdk))
    except ValueError as invalid:
        parser.error(str(invalid))
    output.mkdir(parents=True)
    state = {'mode':args.mode, 'complete':False, 'installed':False, 'install_attempted':False,
             'tv_commands_started':False, 'downloads':False, 'device_acceptance_complete':False,
             'started_utc':datetime.datetime.now(datetime.timezone.utc).isoformat(),
             'device':address, 'no_uninstall_or_data_clear':True, 'no_policy_audio_launch_or_playback_changes':True}

    def save():
        temporary = output/'operation.tmp'
        temporary.write_text(json.dumps(state, ensure_ascii=False, indent=2)+'\n', 'utf-8')
        os.replace(temporary, output/'operation.json')

    save()
    try:
        tools = LocalTools(args.sdk, args.jdk, output)
        selected = candidate(ROOT, args.pipeline, args.apk, tools)
        state['candidate'] = selected
        save()
        if args.mode != 'plan':
            device = Device(args.adb, address)
            state['tv_commands_started'] = True
            save()
            device.ready(args.connect_once)
            if args.mode == 'install':
                install(device, selected, tools, output, state, save)
            else:
                before = device.package()
                expected = selected['sha256'] if args.sample_role == 'candidate' else digest(args.expected_baseline_sha256)
                if before['sha256'] != expected:
                    raise RuntimeError('Actual installed APK does not match requested sampling role')
                report = collect(device.run, args.samples, args.interval, address)
                after = device.package()
                if before != after:
                    report.update(complete=False, installed_package_changed=True)
                report.update(scenario=args.scenario, sample_role=args.sample_role, installed_package=before,
                              installed_package_after=after, candidate_sha256=selected['sha256'])
                write_new(output/'resource-samples.json', report)
                state['sampling_complete'] = report['complete']
                state['complete'] = report['complete']
        if args.mode != 'sample':
            state['complete'] = True
        state['finished_utc'] = datetime.datetime.now(datetime.timezone.utc).isoformat()
        save()
        print(('PASS ' if state['complete'] else 'INCOMPLETE ')+args.mode+'; device functional/performance acceptance is not implied. Record: '+str(output/'operation.json'))
        return 0 if state['complete'] else 1
    except Exception as failed:
        state['error_type'] = type(failed).__name__
        # Do not export dumpsys/logcat/account data or command stdout on failure.
        state['error'] = str(failed)[:500]
        save()
        raise


if __name__ == '__main__':
    raise SystemExit(main())
