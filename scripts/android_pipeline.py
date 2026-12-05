"""One local/CI entry: engineering checks -> offline preflight -> regressions -> full build.

Configuration contains paths and the PUBLIC expected signer digest, never key
passwords or application accounts. Signing password is child environment only.
No installation, ADB or dependency download is part of this entry.
"""
from pathlib import Path
import argparse
import json
import os
import re
import subprocess
import sys

ROOT = Path(__file__).resolve().parents[1]
BASELINES = ('baseline-zip', 'general-baseline-zip', 'search-baseline-root', 'cat-baseline-root',
             'hls-prefetch-baseline-root', 'hls-streaming-handoff-baseline-root',
             'cat-update-baseline-root', 'resource-baseline-root',
             'scheduler-baseline-root', 'account-baseline-root', 'playback-session-baseline-root',
             'gold-lifecycle-baseline-root', 'category-cache-baseline-root', 'resolve-budget-baseline-root', 'doh-budget-baseline-root', 'metadata-baseline-root', 'artwork-jobs-baseline-root', 'bridge-network-baseline-root', 'live-scope-baseline-root', 'account-dialog-baseline-root', 'device-entry-baseline-root', 'artwork-rebind-baseline-root')


def verify_arguments(config):
    result = []
    unknown = set(config.get('baselines', {}))-set(BASELINES)
    if unknown:
        raise ValueError('Unknown baseline options: '+', '.join(sorted(unknown)))
    for name, path in config.get('baselines', {}).items():
        if not isinstance(path, str) or not Path(path).exists():
            raise ValueError('Baseline does not exist: '+name)
        result += ['--'+name, path]
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--config', type=Path, required=True)
    parser.add_argument('--include-mobile', action='store_true', help='Explicitly also build mobile (default: TV only)')
    parser.add_argument('--check-only', action='store_true')
    args = parser.parse_args()
    config = json.loads(args.config.read_text('utf-8-sig'))
    allowed = {'jdk','sdk','ndk','dependencies_root','output','keystore','expected_signer_sha256','baselines'}
    if set(config)-allowed:
        raise ValueError('Unknown configuration keys (no secrets accepted)')
    for name in ('jdk','sdk','ndk','dependencies_root','output'):
        if not isinstance(config.get(name), str):
            raise ValueError('Required path: '+name)
    baseline_args = verify_arguments(config)
    output = Path(config['output']).resolve()
    os.environ.update(MARCOMOVIE_BUILD_OUTPUT=str(output), MARCOMOVIE_DEPENDENCIES_ROOT=config['dependencies_root'])
    from android_build_support import build_root, sha
    build_root()
    output.mkdir(parents=True, exist_ok=False)
    def run(label, arguments, timeout):
        with (output/(label+'.log')).open('w', encoding='utf-8') as log:
            done = subprocess.run([sys.executable, '-X','utf8','-u',*map(str,arguments)],
                                  cwd=ROOT, stdout=log, stderr=subprocess.STDOUT, timeout=timeout)
        if done.returncode:
            raise RuntimeError(label+' failed: '+str(output/(label+'.log')))
        print('PASS '+label, flush=True)
        return (output/(label+'.log')).read_text('utf-8')
    run('engineering', [ROOT/'android/tests/full_build_checks.py'], 120)
    full = [ROOT/'scripts/build_full_android.py']
    for key in ('jdk','sdk','ndk','dependencies_root'):
        full += ['--'+key.replace('_','-'), config[key]]
    full += ['--output', output/'full']
    if args.include_mobile:
        full.append('--include-mobile')
    run('preflight', [*full,'--check-only'], 180)
    if args.check_only:
        print('CHECK ONLY: no Java regression or build/install performed')
        return
    required = ('keystore','expected_signer_sha256')
    if not all(config.get(k) for k in required) or not os.environ.get('MARCOMOVIE_KEY_PASSWORD'):
        raise ValueError('Signing paths/public digest and child environment password required for full pipeline')
    verified_output = run('verification', [ROOT/'scripts/verify_playback_repair.py','--jdk',config['jdk'],
        '--dependencies-root',config['dependencies_root'],'--d8-jar',Path(config['sdk'])/'lib/d8.jar',*baseline_args],1800)
    match = re.search(r'^ALL PASS\. Verification report: (.+)$', verified_output, re.MULTILINE)
    if not match:
        raise RuntimeError('Verifier did not publish a complete report')
    report = Path(match.group(1).strip()).resolve()
    if not report.is_relative_to(ROOT/'android/build'):
        raise RuntimeError('Verification report outside expected output')
    run('full-build', [*full,'--verified',report.parent,'--keystore',config['keystore'],
        '--expected-signer-sha256',config['expected_signer_sha256']],1800)
    release = output/'full/release-validation.json'
    result = {'complete':True,'verification':str(report),'release_validation':str(release),
              'release_validation_sha256':sha(release),'downloads':False,'tv_or_adb_access':False,
              'device_acceptance_complete':False}
    (output/'pipeline-validation.json').write_text(json.dumps(result,indent=2)+'\n','utf-8')
    print('PASS pipeline; device acceptance still pending: '+str(output/'pipeline-validation.json'))


if __name__ == '__main__':
    main()
