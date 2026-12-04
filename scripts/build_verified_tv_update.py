"""Offline code-only TV update from a self-contained verified baseline, without repair chains."""
from pathlib import Path
import argparse
import hashlib
import json
import os
import re
import subprocess
import zipfile

ROOT = Path(__file__).resolve().parents[1]


def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def validate_verified(root, verified):
    report = json.loads((verified / 'verification.json').read_text('utf-8'))
    if not report.get('complete') or not report.get('dex_generated'):
        raise RuntimeError('Complete verification with DEX required')
    sources = {p.relative_to(root).as_posix(): sha(p)
               for folder in ('android/src/main/java', 'shared/java')
               for p in (root / folder).rglob('*.java')}
    if not sources or sources != report.get('source_sha256'):
        raise RuntimeError('Source set differs from verified input')
    if sha(verified / 'production-classes.jar') != report.get('production_jar_sha256'):
        raise RuntimeError('Verified production JAR changed')
    dexes = sorted((verified / 'dex').glob('*.dex'))
    if not dexes or {p.name: sha(p) for p in dexes} != report.get('dex_sha256'):
        raise RuntimeError('Verified DEX set changed')
    for result in report.get('results', {}).values():
        expected = result.get('expected_failure')
        if expected:
            if result['exit_code'] == 0 or expected not in Path(result['log']).read_text('utf-8'):
                raise RuntimeError('Negative control evidence missing')
        elif result['exit_code'] != 0:
            raise RuntimeError('Positive verification failed')
    required = ('test-TvUpdateChecks','test-MaintainedUpdateChecks','test-CatPawPrivateKeyStoreChecks','test-OwnedCatPawServiceChecks','test-BitmapAllocationTallyChecks','test-AccountTaskChecks','test-AccountTransportChecks','test-AccountDialogFlowChecks','test-LiveResourceChecks','test-LiveControllerFlowChecks','test-BridgeNetworkChecks','test-ArtworkProducerOwnershipChecks','test-ArtworkTasksChecks','test-HdArtworkFlowChecks','test-MetadataOwnershipChecks','test-MetadataFlowChecks','test-MetadataHttpChecks','test-ScopedCompletionRaceChecks','test-DohBudgetChecks','test-DohScopeChecks','test-RequestCloseSchedulerChecks','test-PlaybackResolveSchedulerChecks','test-ResolveUiFlowChecks','test-CategoryListingCacheChecks','test-HomeCategoryFlowChecks','test-HomeRefreshChecks','compile-production', 'api23-callback-check', 'dex-production',
                'test-PlaybackRepairChecks', 'test-LocalProxyRangeChecks',
                'test-GoldReloginChecks', 'test-GoldCategoryPagingFlowChecks', 'test-WallpaperLifecycleFlowChecks', 'test-HdFixtureQuiescenceChecks', 'test-DanmuEngineChecks',
                'test-CatPawUpdaterFlowChecks', 'test-ResourceLifecycleChecks', 'test-ArtworkFlowChecks',
                'test-ActivityWorkSchedulerChecks', 'test-StartupPrewarmChecks', 'test-StartupPrewarmFlowChecks',
                'test-GoldAccountRepositoryChecks', 'test-GoldAccountBoundaryChecks',
                'test-CatSubscriptionRepositoryChecks', 'test-PlaybackSessionChecks', 'test-PlaybackPublicationChecks',
                'test-GoldTransportChecks', 'test-GoldLoginConnectionsChecks', 'test-GoldMediaCookieGateChecks', 'test-GoldUiGuardChecks', 'test-GoldScopedMediaChecks', 'test-GoldAuthenticatedPrefetchChecks', 'test-source-provenance', 'test-GoldReplyCloseChecks', 'test-ChunkedRangeHeaderChecks', 'test-CatPawBiliDurlHostChecks', 'test-ApplicationHttpCookiesChecks')
    if any(name not in report.get('results', {}) or report['results'][name]['exit_code'] != 0
           or report['results'][name].get('expected_failure') for name in required):
        raise RuntimeError('Required regression suite missing')
    for item in report.get('runtime_assets', {}).values():
        if sha(root / item['source']) != item['sha256']:
            raise RuntimeError('Runtime asset changed after verification')
    for name, marker in (
        ('baseline-maintained-updater', 'one maintained artifact; no mirror/original fallback'),
        ('baseline-chunk-range-header', 'resumed Media3 OkHttp request must carry exactly one Range header'),
        ('baseline-gold-reply-close-direct', 'Gold response close must not race an active body read'),
        ('baseline-gold-reply-close-scope-first', 'Gold cancelled response close must await reader unwind')):
        result = report.get('results', {}).get(name, {})
        if result.get('exit_code', 0) == 0 or result.get('expected_failure') != marker:
            raise RuntimeError('Required Gold response-close negative control missing')
    durl=report.get('results',{}).get('baseline-catpaw-bili-durl',{})
    if durl.get('exit_code',0)==0 or durl.get('expected_failure')!='Bili successful single-durl must survive DASH-only service':
        raise RuntimeError('Required Bili durl negative control missing')
    cdn=report.get('results',{}).get('baseline-catpaw-bili-cdn',{})
    if cdn.get('exit_code',0)==0 or cdn.get('expected_failure')!='Bili API-provided CDN and port must not be rejected':
        raise RuntimeError('Required Bili CDN negative control missing')
    return report, dexes


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--verified', type=Path, required=True)
    parser.add_argument('--base-apk', type=Path, required=True)
    parser.add_argument('--expected-base-sha256', required=True)
    parser.add_argument('--sdk', type=Path, required=True)
    parser.add_argument('--jdk', type=Path, required=True)
    parser.add_argument('--keystore', type=Path, required=True)
    parser.add_argument('--key-alias', required=True)
    parser.add_argument('--password-env', default='MARCOMOVIE_KEY_PASSWORD')
    parser.add_argument('--out', type=Path, required=True)
    parser.add_argument('--apk-name', default='MarcoMovie-0.6.1-resource-phase1.apk')
    args = parser.parse_args()
    if not args.password_env.isidentifier() or not os.environ.get(args.password_env):
        parser.error('Signing password must be supplied in the named child-process environment')
    if Path(args.apk_name).name != args.apk_name or not args.apk_name.endswith('.apk'):
        parser.error('APK name must be a filename')
    if sha(args.base_apk) != args.expected_base_sha256.lower():
        raise RuntimeError('Baseline APK hash mismatch')
    report, dexes = validate_verified(ROOT, args.verified)
    out = args.out.resolve(); out.mkdir(parents=True, exist_ok=True)

    def run(name, command):
        result = subprocess.run(list(map(str, command)), capture_output=True, timeout=180)
        output = (result.stdout + result.stderr).decode('utf-8', errors='replace')
        (out / (name + '.log')).write_text(output, 'utf-8')
        if result.returncode:
            raise RuntimeError(name + ' failed; see local log')
        return output

    def kept(name):
        upper = name.upper()
        return not re.fullmatch(r'classes(?:\d+)?\.dex', name) and not (
            upper.startswith('META-INF/') and (upper == 'META-INF/MANIFEST.MF'
                or upper.endswith(('.SF', '.RSA', '.DSA', '.EC')) or upper.startswith('META-INF/SIG-')))

    unsigned, aligned, final = out/'unsigned.apk', out/'aligned.apk', out/args.apk_name
    with zipfile.ZipFile(args.base_apk) as old, zipfile.ZipFile(unsigned, 'w') as new:
        for entry, item in report.get('runtime_assets', {}).items():
            if hashlib.sha256(old.read(entry)).hexdigest() != item['sha256']:
                raise RuntimeError('Baseline asset differs; explicit resource rebuild required: ' + entry)
        for entry in old.infolist():
            if kept(entry.filename): new.writestr(entry, old.read(entry.filename))
        for dex in dexes: new.write(dex, dex.name, compress_type=zipfile.ZIP_DEFLATED)
    suffix = '.exe' if os.name == 'nt' else ''
    run('align', [args.sdk/('zipalign'+suffix), '-f', '4', unsigned, aligned])
    signer = [args.jdk/'bin'/('java'+suffix), '-jar', args.sdk/'lib/apksigner.jar']
    run('sign', [*signer, 'sign', '--ks', args.keystore, '--ks-key-alias', args.key_alias,
                 '--ks-pass', 'env:'+args.password_env, '--out', final, aligned])
    old_sig = run('baseline-signature', [*signer, 'verify', '--verbose', '--print-certs', args.base_apk])
    new_sig = run('signature', [*signer, 'verify', '--verbose', '--print-certs', final])
    cert = lambda value: re.search(r'certificate SHA-256 digest:\s*([a-fA-F0-9]{64})', value).group(1).lower()
    if cert(old_sig) != cert(new_sig): raise RuntimeError('Signer mismatch')
    run('alignment', [args.sdk/('zipalign'+suffix), '-c', '4', final])
    with zipfile.ZipFile(args.base_apk) as old, zipfile.ZipFile(final) as new:
        if new.testzip() is not None or len(new.namelist()) != len(set(new.namelist())):
            raise RuntimeError('APK archive validation failed')
        if any(old.read(name) != new.read(name) for name in old.namelist() if kept(name)):
            raise RuntimeError('Resource, manifest, native library or asset unexpectedly changed')
        for dex in dexes:
            if new.read(dex.name) != dex.read_bytes(): raise RuntimeError('Verified DEX omitted')
        libs = sum(name.startswith('lib/') and not name.endswith('/') for name in new.namelist())
    state = {'apk':str(final), 'sha256':sha(final), 'bytes':final.stat().st_size,
             'base_apk_sha256':args.expected_base_sha256.lower(), 'same_signer':True,
             'manifest_resources_native_assets_unchanged':True, 'native_entries':libs,
             'verification_report_sha256':sha(args.verified/'verification.json'),
             'verification_report':str(args.verified/'verification.json'),
             'installed_on_tv':False, 'downloads':False, 'historical_repair_chain_required':False}
    (out/'apk-validation.json').write_text(json.dumps(state, ensure_ascii=False, indent=2), 'utf-8')
    print(json.dumps(state, ensure_ascii=False, indent=2))


if __name__ == '__main__': main()
