"""Compile and test player repairs OFFLINE. No ADB, TV, downloads, signing or APK overwrite.

Requires an already populated original toolchain via --dependencies-root and --jdk.
All HTTP tests use synthetic data on 127.0.0.1; allow loopback sockets if sandboxed.
"""
from pathlib import Path
import argparse
import datetime
import hashlib
import json
import os
import re
import subprocess
import sys
import zipfile

ROOT = Path(__file__).resolve().parents[1]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--jdk', type=Path, default=os.environ.get('MARCOMOVIE_JDK', os.environ.get('JAVA_HOME')))
    parser.add_argument('--dependencies-root', type=Path, default=ROOT)
    parser.add_argument('--d8-jar', type=Path)
    parser.add_argument('--baseline-zip', type=Path)
    parser.add_argument('--general-baseline-zip', type=Path, help='Previous delivery for additional non-player regressions')
    parser.add_argument('--search-baseline-root', type=Path, help='Pre-fix source root for search negative controls')
    parser.add_argument('--cat-baseline-root', type=Path, help='Pre-fix source root for CatPaw compatibility negative control')
    parser.add_argument('--hls-prefetch-baseline-root', type=Path, help='Previous Gold-only prefetch source for compatibility negative controls')
    parser.add_argument('--hls-streaming-handoff-baseline-root', type=Path, help='Original formal TV HLS sources for slow-tail and adjacent-rate-limit negative controls')
    parser.add_argument('--cat-update-baseline-root', type=Path, help='Previous updater source for scope and partial-directory negative controls')
    parser.add_argument('--resource-baseline-root',type=Path,help='Previous artwork loader source for resource ownership negative controls')
    parser.add_argument('--scheduler-baseline-root',type=Path,help='Previous Activity pool declarations for idle and shutdown negative controls')
    parser.add_argument('--account-baseline-root',type=Path,help='Previous GoldEngine for account-space, same-token and cancellation regressions')
    parser.add_argument('--playback-session-baseline-root',type=Path,help='Previous controller for discarded/rejected player publication controls')
    parser.add_argument('--gold-lifecycle-baseline-root',type=Path,help='Previous Gold transport and UI entry for lifecycle isolation controls')
    parser.add_argument('--category-cache-baseline-root',type=Path,help='Previous HomeScreen State for the unbounded category cache control')
    parser.add_argument('--resolve-budget-baseline-root',type=Path,help='Previous resolver pool, scope and loading timer for resource controls')
    parser.add_argument('--doh-budget-baseline-root',type=Path,help='Previous CMS DoH and RequestScope closer for cancellation/idle controls')
    parser.add_argument('--metadata-baseline-root',type=Path,help='Previous metadata producer and HTTP helpers for lifecycle/merge compatibility controls')
    parser.add_argument('--artwork-jobs-baseline-root',type=Path,help='Previous cached-wide blur consumer for stale-result controls')
    parser.add_argument('--bridge-network-baseline-root',type=Path,help='Previous Spider host DNS/batch/client for managed-network cancellation controls')
    parser.add_argument('--live-scope-baseline-root',type=Path,help='Previous live controller for directory/owner/config/EPG controls')
    parser.add_argument('--account-dialog-baseline-root',type=Path,help='Previous AList/Emby dialog and transport for late-save/cancel controls')
    parser.add_argument('--device-entry-baseline-root',type=Path,help='Previous read-only sampler for process/metric identity controls')
    parser.add_argument('--artwork-rebind-baseline-root',type=Path,help='Previous poster entry for blank-source stale image/subscriber controls')
    args = parser.parse_args()
    if not args.jdk:
        parser.error('Existing JDK required: --jdk')
    deps_root = args.dependencies_root.resolve()
    suffix = '.exe' if os.name == 'nt' else ''
    javac, java = [args.jdk / 'bin' / (name + suffix) for name in ('javac', 'java')]
    android = deps_root / 'tools/android-35/android.jar'
    if not all(p.is_file() for p in (javac, java, android)):
        raise RuntimeError('Existing JDK/Android SDK not found; nothing will be downloaded')
    build = ROOT / 'android/build' / ('player-repair-verify-' + datetime.datetime.now().strftime('%Y%m%d-%H%M%S-%f'))
    build.mkdir(parents=True)
    logs = {}

    def run(name, command, expected_failure=None):
        result = subprocess.run(list(map(str, command)), cwd=ROOT, stdout=subprocess.PIPE,
                                stderr=subprocess.STDOUT, encoding='utf-8', errors='replace',
                                timeout=300 if name == 'dex-production' else 180)
        (build / (name + '.log')).write_text(result.stdout, encoding='utf-8')
        logs[name] = {'exit_code': result.returncode, 'log': str(build / (name + '.log')), 'expected_failure':expected_failure}
        if expected_failure:
            if result.returncode == 0 or expected_failure not in result.stdout:
                print(result.stdout)
                raise RuntimeError('Baseline did not demonstrate the expected regression: ' + name)
            print('PASS negative baseline: ' + expected_failure)
        elif result.returncode:
            print(result.stdout)
            raise RuntimeError(name + ' failed; see ' + str(build))
        else:
            print(result.stdout[-2000:] if name.startswith('test-') else 'PASS ' + name)

    def compile_java(name, sources, out, cp=None):
        out.mkdir(parents=True, exist_ok=True)
        argfile = build / (name + '-sources.txt')
        argfile.write_text('\n'.join('"' + str(p).replace('\\', '/') + '"' for p in sources), encoding='utf-8')
        cmd = [javac, '-encoding', 'UTF-8', '-source', '8', '-target', '8', '-Xlint:-options']
        if cp:
            cmd += ['-cp', cp]
        run(name, [*cmd, '-d', out, '@' + str(argfile)])

    dictionary_dir = ROOT/'android/src/main/assets/search'
    restore = dictionary_dir/'dictionary-local-restore.json'
    provenance = dictionary_dir/('dictionary-local-restore.json' if restore.is_file() else 'dictionary-provenance.json')
    dictionary_manifest = json.loads(provenance.read_text(encoding='utf-8'))
    expected = dictionary_manifest.get('sha256', dictionary_manifest.get('output_sha256'))
    if hashlib.sha256((dictionary_dir/'pinyin-characters.tsv').read_bytes()).hexdigest() != expected:
        raise RuntimeError('Local pinyin dictionary digest mismatch; nothing will be downloaded')
    print('PASS local pinyin dictionary SHA-256 (not an upstream provenance assertion)')

    deps = []
    unpack = build / 'dependencies'
    unpack.mkdir()
    for manifest in ('dependencies.json', 'media-dependencies.json', 'torrent-dependencies.json', 'decoder-dependencies.json'):
        for item in json.loads((ROOT / 'android' / manifest).read_text(encoding='utf-8')):
            if item.get('java_classes') is False:
                continue
            source = deps_root / 'tools/java-dependencies' / item['url'].rsplit('/', 1)[1]
            if not source.is_file():
                raise RuntimeError('Missing existing dependency (no download attempted): ' + str(source))
            if hashlib.sha256(source.read_bytes()).hexdigest() != item['sha256']:
                raise RuntimeError('Dependency SHA-256 mismatch: ' + source.name)
            if source.suffix == '.aar':
                dest = unpack / (source.stem + '.jar')
                with zipfile.ZipFile(source) as archive:
                    dest.write_bytes(archive.read('classes.jar'))
                deps.append(dest)
            elif source.suffix == '.jar':
                deps.append(source)
    deps = list(dict.fromkeys(deps))
    cp = os.pathsep.join(map(str, [android, *deps]))
    generated = sorted((deps_root / 'android/build/generated').rglob('*.java'))
    if not generated:
        raise RuntimeError('Existing generated resource Java files required; no APK/resources are changed')
    sources = sorted((ROOT / 'android/src/main/java').rglob('*.java')) + sorted((ROOT / 'shared/java').rglob('*.java')) + generated
    production_sources=[p for p in sources if p.is_relative_to(ROOT/'android/src/main/java') or p.is_relative_to(ROOT/'shared/java')]
    source_sha256={p.relative_to(ROOT).as_posix():hashlib.sha256(p.read_bytes()).hexdigest() for p in production_sources}
    runtime_assets={}
    for relative,entry in [('shared/catpaw/host.cjs','assets/catpaw/host.cjs'),('shared/live/user-tivi.txt','assets/live/user-tivi.txt')]:
        path=ROOT/relative
        if path.is_file():runtime_assets[entry]={'source':relative,'sha256':hashlib.sha256(path.read_bytes()).hexdigest()}
    classes = build / 'classes'
    compile_java('compile-production', sources, classes, cp)
    prod_jar = build / 'production-classes.jar'
    with zipfile.ZipFile(prod_jar, 'w', zipfile.ZIP_DEFLATED) as archive:
        for f in classes.rglob('*.class'):
            archive.write(f, f.relative_to(classes).as_posix())
    run('api23-callback-check', [sys.executable, ROOT/'android/tests/run_api23_callback_checks.py', prod_jar])
    if args.d8_jar:
        dex = build / 'dex'; dex.mkdir()
        run('dex-production', [java, '-cp', args.d8_jar, 'com.android.tools.r8.D8', '--release',
                               '--min-api', '23', '--lib', android, '--output', dex, prod_jar, *deps])
    json_classes = build / 'json-classes'
    compile_java('compile-json', sorted((ROOT/'android/tests/lib/aosp-json').rglob('*.java')), json_classes)
    tests = build / 'test-classes'
    run('test-ArtworkProducerOwnershipChecks',[sys.executable,ROOT/'scripts/artwork_producer_ownership_checks.py',
        '--javap',args.jdk/'bin'/('javap'+suffix),'--classes',classes])
    test_names = ['AccountTaskChecks', 'AccountTransportChecks', 'LiveResourceChecks', 'BridgeNetworkChecks', 'ArtworkTasksChecks', 'MetadataOwnershipChecks', 'ScopedCompletionRaceChecks', 'DohBudgetChecks', 'DohScopeChecks', 'RequestCloseSchedulerChecks', 'PlaybackResolveSchedulerChecks', 'CategoryListingCacheChecks', 'HomeRefreshChecks', 'GeneralBugChecks', 'HighQualityUpgradeChecks', 'PlaybackRepairChecks', 'PlaybackReliabilityChecks', 'RelayContinuityChecks', 'LocalProxyRangeChecks', 'ChunkedRangeHeaderChecks',
                  'SeekGestureChecks', 'PlaybackFailureChecks', 'GlobalSearchChecks', 'SearchVariantsChecks',
                  'ConfigLibraryChecks', 'ReviewFixChecks', 'ThunderCleanupPolicyChecks', 'SchedulingChecks', 'GoldLoginRepairChecks',
                  'HistoryDynamicSourceChecks', 'GoldReloginChecks', 'GoldAccountRepositoryChecks', 'GoldAccountBoundaryChecks',
                  'GoldTransportChecks', 'GoldLoginConnectionsChecks', 'GoldMediaCookieGateChecks', 'GoldScopedMediaChecks', 'GoldAuthenticatedPrefetchChecks', 'GoldReplyCloseChecks', 'ApplicationHttpCookiesChecks', 'CatPlaybackHeaderChecks',
                  'SimilarRegressionChecks', 'SearchRelevanceChecks', 'TvSearchHostChecks', 'TvFeedbackChecks',
                  'MediaPreparationChecks', 'MediaProbeBoundaryChecks', 'CatCompatibilityChecks', 'CatBridgeChecks', 'CatSubscriptionUpdateChecks', 'CatSubscriptionRepositoryChecks', 'PlaybackSessionChecks', 'UserTelevisionCatalogChecks', 'PlayerEnginePreferenceChecks', 'LiveManifestRetryChecks', 'DanmuEngineChecks', 'HlsStreamingContinuityChecks', 'HlsVodPrefetchChecks', 'HlsPrefetchPolicyChecks', 'ResourceLifecycleChecks', 'ActivityWorkSchedulerChecks', 'StartupPrewarmChecks']
    test_cp = os.pathsep.join(map(str, [classes, json_classes, android, *deps]))
    run('test-GoldCategoryPagingFlowChecks', [sys.executable,
        ROOT/'android/tests/run_gold_category_paging_checks.py',
        '--jdk', args.jdk, '--out', build/'gold-category-paging-flow'])
    run('test-WallpaperLifecycleFlowChecks', [sys.executable,
        ROOT/'android/tests/run_wallpaper_lifecycle_checks.py',
        '--jdk', args.jdk, '--out', build/'wallpaper-lifecycle-flow'])
    compile_java('compile-tests', [ROOT/'android/tests'/(name+'.java') for name in test_names], tests, test_cp)
    fixtures = ROOT/'android/tests/fixtures/playback-repair'
    shims = build / 'http-shims'
    compile_java('compile-http-shims', sorted((fixtures/'http-shims').rglob('*.java')), shims, test_cp)
    runtime_cp = os.pathsep.join(map(str, [shims, tests, classes, json_classes, *deps, android]))
    for name in test_names:
        extra_args = [ROOT] if name in ('GlobalSearchChecks', 'SearchRelevanceChecks', 'TvFeedbackChecks', 'MediaPreparationChecks', 'CatCompatibilityChecks', 'CatBridgeChecks', 'CatSubscriptionUpdateChecks', 'UserTelevisionCatalogChecks', 'PlayerEnginePreferenceChecks', 'LiveManifestRetryChecks', 'HlsPrefetchPolicyChecks') else [build/'config-library-store'] if name == 'ConfigLibraryChecks' else []
        if name == 'GoldLoginRepairChecks':
            extra_args = [str(build)]
        run('test-' + name, [java, '-Dfile.encoding=UTF-8', '-cp', runtime_cp, 'com.pilipala.marcomovie.' + name, *extra_args])
    old_chunk_range = build/'chunk-range-before'
    compile_java('compile-chunk-range-before',
        [ROOT/'android/tests/fixtures/chunk-range-before/ChunkedRangeBefore.java'], old_chunk_range, test_cp)
    run('baseline-chunk-range-header',
        [java,'-Dfile.encoding=UTF-8','-cp',str(old_chunk_range)+os.pathsep+runtime_cp,
         'com.pilipala.marcomovie.ChunkedRangeHeaderChecks','--before'],
        expected_failure='resumed Media3 OkHttp request must carry exactly one Range header')
    old_gold_close = build/'gold-reply-close-before'
    compile_java('compile-gold-reply-close-before',
        [ROOT/'android/tests/fixtures/gold-reply-close-before/GoldHttpTransport.java'], old_gold_close, test_cp)
    for mode, message in [('', 'Gold response close must not race an active body read'),
                          ('scope-first', 'Gold cancelled response close must await reader unwind')]:
        run('baseline-gold-reply-close-'+(mode or 'direct'),
            [java,'-Dfile.encoding=UTF-8','-cp',str(old_gold_close)+os.pathsep+runtime_cp,
             'com.pilipala.marcomovie.GoldReplyCloseChecks',*([mode] if mode else [])],expected_failure=message)
    if args.account_baseline_root:
        previous=build/'gold-account-baseline'
        compile_java('compile-gold-account-baseline',
                     [args.account_baseline_root/'android/src/main/java/com/pilipala/marcomovie/GoldEngine.java'],
                     previous,test_cp)
        for mode,message in [('profile','old-profile response cannot expire same-token replacement profile'),
                             ('same-token','same-text re-login cannot be expired by earlier request'),
                             ('scope','Gold HTTP must attach its socket to the host cancellation scope')]:
            run('baseline-gold-account-'+mode,[java,'-Dfile.encoding=UTF-8','-cp',str(previous)+os.pathsep+runtime_cp,
                'com.pilipala.marcomovie.GoldAccountBoundaryChecks',mode],expected_failure=message)
    if args.hls_prefetch_baseline_root:
        old_prefetch=build/'hls-prefetch-baseline'
        old_root=args.hls_prefetch_baseline_root/'android/src/main/java/com/pilipala/marcomovie'
        compile_java('compile-hls-prefetch-baseline', [old_root/'HlsStreamProxy.java',old_root/'HlsVodPrefetch.java'],old_prefetch,test_cp)
        old_cp=str(old_prefetch)+os.pathsep+runtime_cp
        for suffix,mode,message in [
            ('single-use','--baseline-single-use','large/unknown single-use segments must not be requested twice'),
            ('master','--baseline-master','unsupported playlist cannot schedule prefetch'),
            ('workers','--baseline-workers','rapid cross-source replacement cannot multiply speculative worker threads')]:
            run('baseline-hls-prefetch-'+suffix,[java,'-cp',old_cp,'com.pilipala.marcomovie.HlsVodPrefetchChecks',mode],expected_failure=message)
    if args.hls_streaming_handoff_baseline_root:
        old_handoff = build/'hls-streaming-handoff-before'
        old_root = args.hls_streaming_handoff_baseline_root/'android/src/main/java/com/pilipala/marcomovie'
        compile_java('compile-hls-streaming-handoff-before',
                     [old_root/'HlsStreamProxy.java', old_root/'HlsVodPrefetch.java'], old_handoff, test_cp)
        old_cp = str(old_handoff)+os.pathsep+runtime_cp
        for suffix, name, mode, message in [
            ('slow-tail', 'GoldAuthenticatedPrefetchChecks', '--formal105-slow-tail',
             'foreground must receive prefetched Gold bytes before a stalled segment tail'),
            ('adjacent-rate-limit', 'HlsVodPrefetchChecks', '--formal105-claimed-denial',
             'adjacent 429 must not cancel the active foreground claim'),
        ]:
            run('baseline-hls-streaming-handoff-'+suffix,
                [java, '-Dfile.encoding=UTF-8', '-cp', old_cp, 'com.pilipala.marcomovie.'+name, mode],
                expected_failure=message)
    run('test-gold-login-page', ['node', ROOT/'android/tests/gold_login_page_checks.cjs', build/'login-page.html'])
    run('test-source-provenance',[sys.executable,ROOT/'android/tests/source_provenance_checks.py'])
    node = os.environ.get('MARCOMOVIE_NODE', 'node')
    run('test-CatPawPrivateKeyStoreChecks', [node, ROOT/'scripts/test_catpaw_private_key_store.cjs'])
    run('test-OwnedCatPawServiceChecks', [node, '--expose-internals', ROOT/'scripts/test_owned_catpaw_service.cjs'])
    run('test-release-provenance',[sys.executable,ROOT/'android/tests/release_provenance_checks.py'])
    run('baseline-catpaw-bili-cdn',[sys.executable,ROOT/'scripts/run_catpaw_bili_durl_checks.py','--before-cdn'],
        expected_failure='Bili API-provided CDN and port must not be rejected')
    run('test-CatPawBiliDurlHostChecks',[sys.executable,ROOT/'scripts/run_catpaw_bili_durl_checks.py'])
    run('baseline-catpaw-bili-durl',[sys.executable,ROOT/'scripts/run_catpaw_bili_durl_checks.py','--before'],
        expected_failure='Bili successful single-durl must survive DASH-only service')
    run('test-MaintainedUpdateChecks', [sys.executable, ROOT/'android/tests/run_update_checks.py', '--jdk', args.jdk])
    run('baseline-maintained-updater', [sys.executable, ROOT/'android/tests/run_update_checks.py', '--jdk', args.jdk,
        '--baseline-policy', ROOT/'android/tests/baselines/maintained-updater/UpdatePolicy.java.before'],
        expected_failure='one maintained artifact; no mirror/original fallback')
    run('test-TvUpdateChecks',[sys.executable,ROOT/'android/tests/tv_update_checks.py'])
    if args.device_entry_baseline_root:
        for mode,message in [('restart','sampler must discard a row spanning process restart'),
                ('ambiguous','sampler must reject ambiguous main-process identity'),
                ('meminfo','failed meminfo must not export stale stdout as valid memory')]:
            run('baseline-sampler-'+mode,[sys.executable,ROOT/'android/tests/tv_update_checks.py',
                '--baseline-sampler',args.device_entry_baseline_root/'scripts/collect_tv_resource_snapshot.py','--case',mode],expected_failure=message)

    ui_fixture=ROOT/'android/tests/fixtures/gold-ui-guard'
    def gold_ui_flow(source,target,label):
        target.mkdir(parents=True)
        text=source.read_text('utf-8');start=text.index('    static void show(MainActivity a) {')
        end=text.index('        LinearLayout column',start)
        generated=target/'GoldUiGuard.java'
        generated.write_text((ui_fixture/'GoldUiGuard.template').read_text('utf-8').replace(
            '/* ACTUAL_SHOW_PREFIX */',text[start:end]),'utf-8')
        compile_java('compile-'+label,[generated,ui_fixture/'GoldUiGuardChecks.java'],target/'classes')
        return target/'classes'
    guarded=gold_ui_flow(ROOT/'android/src/main/java/com/pilipala/marcomovie/GoldLoginServer.java',build/'gold-ui-guard','gold-ui-guard')
    run('test-GoldUiGuardChecks',[java,'-cp',guarded,'com.pilipala.marcomovie.GoldUiGuardChecks'])
    if args.gold_lifecycle_baseline_root:
        previous_root=args.gold_lifecycle_baseline_root/'android/src/main/java/com/pilipala/marcomovie'
        previous=build/'gold-cookie-baseline'
        compile_java('compile-gold-cookie-baseline',[previous_root/'GoldEngine.java'],previous,test_cp)
        run('baseline-gold-global-cookie',[java,'-cp',str(previous)+os.pathsep+runtime_cp,
            'com.pilipala.marcomovie.GoldTransportChecks','--baseline-global-cookie'],
            expected_failure='Gold must not replace the process CookieHandler')
        previous_media=build/'gold-media-baseline'
        compile_java('compile-gold-media-baseline',[previous_root/'HlsStreamProxy.java'],previous_media,test_cp)
        run('baseline-gold-media-context',[java,'-cp',str(previous_media)+os.pathsep+runtime_cp,
            'com.pilipala.marcomovie.GoldMediaCookieGateChecks'],
            expected_failure='API cookie migration must preserve authenticated HLS media loading')
        old_ui=gold_ui_flow(previous_root/'GoldLoginServer.java',build/'gold-ui-baseline','gold-ui-baseline')
        run('baseline-gold-ui-entry',[java,'-cp',old_ui,'com.pilipala.marcomovie.GoldUiGuardChecks'],
            expected_failure='stale Gold UI must not reactivate account binding')
    category_fixture=ROOT/'android/tests/fixtures/category-listing'
    def category_section(text, marker):
        start=text.index(marker);at=text.index('{',start);depth=1;end=at+1
        while depth:
            depth+=(text[end]=='{')-(text[end]=='}');end+=1
        return text[start:end]
    account_dialog_fixture=ROOT/'android/tests/fixtures/account-dialog-flow'
    def account_dialog_flow(previous_root,target,label):
        target.mkdir(parents=True)
        selected=previous_root or ROOT
        alist=(selected/'android/src/main/java/com/pilipala/marcomovie/AlistAccounts.java').read_text('utf-8')
        emby=(selected/'shared/java/com/pilipala/emby/EmbyAccounts.java').read_text('utf-8')
        engine=(selected/'android/src/main/java/com/pilipala/marcomovie/EmbyEngine.java').read_text('utf-8')
        def result_methods(text,markers):
            return '\n'.join(category_section(text,m) for m in markers if m in text)
        start=alist.index('        android.widget.Button saveBtn = dialog.getButton(-1);')
        end=alist.index('    private static final class MountResult {') if '    private static final class MountResult {' in alist else alist.index('    private static EditText[] makeFieldPair(')
        main=(account_dialog_fixture/'AccountDialogFlow.template').read_text('utf-8')
        main=main.replace('/* ACTUAL_ALIST_TAIL */',alist[start:end]).replace('/* ACTUAL_ALIST_RESULT */',result_methods(alist,
            ('    private static final class MountResult {','    private static MountResult testMount(')))
        main=main.replace('/* ACTUAL_EMBY_CONNECT */',category_section(engine,'    static void connect(MainActivity a) {'))
        generated=target/'AccountDialogFlow.java';generated.write_text(main,'utf-8')
        start=emby.index('        dlg.show();')
        end=emby.index('    private static final class LoginResult {') if '    private static final class LoginResult {' in emby else emby.index('    private static EditText field(')
        shared=(account_dialog_fixture/'EmbyAccounts.template').read_text('utf-8')
        shared=shared.replace('/* ACTUAL_EMBY_TAIL */',emby[start:end]).replace('/* ACTUAL_EMBY_RESULT */',result_methods(emby,
            ('    private static final class LoginResult {','    private static java.util.concurrent.Callable<LoginResult> loginWork(',
             '    private static LoginResult loginResult(')))
        generated_emby=target/'EmbyAccounts.java';generated_emby.write_text(shared,'utf-8')
        compile_java('compile-'+label,[generated,generated_emby,*account_dialog_fixture.rglob('*.java'),
            *[ROOT/'shared/java/com/pilipala/emby'/(n+'.java')for n in ('AccountTask','AccountDialogTask','RequestCancellation')]],
            target/'classes',str(json_classes))
        return target/'classes'
    account_flow=account_dialog_flow(None,build/'account-dialog-flow','account-dialog-flow')
    run('test-AccountDialogFlowChecks',[java,'-cp',str(account_flow)+os.pathsep+str(json_classes),
        'com.pilipala.marcomovie.AccountDialogFlowChecks'])
    main_text=(ROOT/'android/src/main/java/com/pilipala/marcomovie/MainActivity.java').read_text('utf-8')
    if 'AccountDialogTask.closeFor(this)' not in category_section(main_text,'    protected void onDestroy() {') or 'HostRequestWork.installSharedTransport();' not in category_section(main_text,'    public void onCreate(Bundle b) {'):
        raise RuntimeError('MainActivity must attach shared transport and close account dialog owners on destroy')
    if args.account_dialog_baseline_root:
        old_flow=account_dialog_flow(args.account_dialog_baseline_root,build/'account-dialog-before','account-dialog-before')
        for mode,message in [('alist-dismiss','dismissed AList must not persist late mount'),
                ('alist-config','stale AList context must not persist or open source'),
                ('emby-config','stale Emby context must not persist or merge account')]:
            run('baseline-account-dialog-'+mode,[java,'-cp',str(old_flow)+os.pathsep+str(json_classes),
                'com.pilipala.marcomovie.AccountDialogFlowChecks',mode],expected_failure=message)
        for name,relative,message in [('alist','android/src/main/java/com/pilipala/marcomovie/AlistEngine.java','AList network must attach to host scope'),
                ('emby','shared/java/com/pilipala/emby/EmbyLibrary.java','Emby network must attach to host scope')]:
            old_transport=build/('account-transport-before-'+name)
            compile_java('compile-account-transport-before-'+name,[args.account_dialog_baseline_root/relative],old_transport,test_cp)
            run('baseline-account-transport-'+name,[java,'-cp',str(old_transport)+os.pathsep+runtime_cp,
                'com.pilipala.marcomovie.AccountTransportChecks',name],expected_failure=message)
    category_current=(ROOT/'android/src/main/java/com/pilipala/marcomovie/HomeScreen.java').read_text('utf-8')
    def category_flow(state_source,target,label):
        target.mkdir(parents=True)
        template=(category_fixture/'HomeCategoryFlow.template').read_text('utf-8')
        template=template.replace('/* ACTUAL_STATE */',category_section(state_source,'    static final class State {'))
        template=template.replace('/* ACTUAL_RESTORE */',category_section(category_current,'    boolean restoreCachedCategory('))
        template=template.replace('/* ACTUAL_WINDOW */','\n'.join(category_section(category_current,signature) for signature in
            ('    int windowSize()', '    int windowEnd()', '    void showWindow(')))
        fallback=category_current.index('} else if (!restoreCachedCategory(category, user)) loadCategory(true);')
        template=template.replace('/* ACTUAL_CACHE_MISS_FALLBACK */',category_current[fallback+7:category_current.index('\n',fallback)])
        generated=target/'HomeCategoryFlow.java';generated.write_text(template,'utf-8')
        compile_java('compile-'+label,[generated,category_fixture/'HomeCategoryFlowChecks.java'],target/'classes',test_cp)
        return target/'classes'
    category=category_flow(category_current,build/'home-category-flow','home-category-flow')
    run('test-HomeCategoryFlowChecks',[java,'-cp',str(category)+os.pathsep+runtime_cp,
        'com.pilipala.marcomovie.HomeCategoryFlowChecks'])
    if args.category_cache_baseline_root:
        previous=(args.category_cache_baseline_root/'android/src/main/java/com/pilipala/marcomovie/HomeScreen.java').read_text('utf-8')
        category_before=category_flow(previous,build/'category-cache-before','category-cache-before')
        run('baseline-category-cache-bound',[java,'-cp',str(category_before)+os.pathsep+runtime_cp,
            'com.pilipala.marcomovie.HomeCategoryFlowChecks','--baseline'],
            expected_failure='actual Home State category cache must be bounded')
    resolve_fixture=ROOT/'android/tests/fixtures/playback-resolve'
    resolve_current=(ROOT/'android/src/main/java/com/pilipala/marcomovie/PlaybackController.java').read_text('utf-8')
    if resolve_current.count('submitPlayerResolve(a, ticket, serial,') != 2:
        raise RuntimeError('Both player and CMS parser entry points must use bounded admission')
    def resolve_ui_flow(source,target,label):
        target.mkdir(parents=True)
        text=(resolve_fixture/'ResolveUiFlow.template').read_text('utf-8')
        text=text.replace('/* ACTUAL_SUBMIT */',category_section(resolve_current,'    static void submitPlayerResolve('))
        show_markers=[marker for marker in ('    static void showPlaybackLoading(MainActivity a, long budgetMs)',
                '    static void showPlaybackLoading(MainActivity a)') if marker in source]
        text=text.replace('/* ACTUAL_SHOW */','\n'.join(category_section(source,marker) for marker in show_markers))
        text=text.replace('/* ACTUAL_CLEAR */',category_section(source,'    static void clearPlaybackLoading('))
        generated=target/'ResolveUiFlow.java';generated.write_text(text,'utf-8')
        compile_java('compile-'+label,[generated,resolve_fixture/'ResolveUiFlowChecks.java',
            ROOT/'android/src/main/java/com/pilipala/marcomovie/RequestScope.java',
            ROOT/'android/src/main/java/com/pilipala/marcomovie/RequestCloseScheduler.java',
            ROOT/'android/src/main/java/com/pilipala/marcomovie/PlaybackResolveScheduler.java'],target/'classes')
        return target/'classes'
    resolve_ui=resolve_ui_flow(resolve_current,build/'resolve-ui-flow','resolve-ui-flow')
    run('test-ResolveUiFlowChecks',[java,'-cp',resolve_ui,'com.pilipala.marcomovie.ResolveUiFlowChecks'])
    if args.resolve_budget_baseline_root:
        previous=args.resolve_budget_baseline_root/'android/src/main/java/com/pilipala/marcomovie'
        old_controller=(previous/'PlaybackController.java').read_text('utf-8')
        timer_before=resolve_ui_flow(old_controller,build/'resolve-timer-before','resolve-timer-before')
        run('baseline-resolve-timer',[java,'-cp',timer_before,'com.pilipala.marcomovie.ResolveUiFlowChecks','--baseline-timer'],
            expected_failure='cleared playback loading must release its delayed view/Activity callback immediately')
        scope_before=build/'resolve-scope-before'
        compile_java('compile-resolve-scope-before',[previous/'RequestScope.java'],scope_before,test_cp)
        run('baseline-resolve-queue',[java,'-cp',str(scope_before)+os.pathsep+runtime_cp,
            'com.pilipala.marcomovie.PlaybackResolveSchedulerChecks','--baseline-queue'],
            expected_failure='cancelled resolver task must immediately reclaim its queue slot')
        pool_before=build/'resolve-pool-before';pool_before.mkdir()
        start=old_controller.index('    private static final ExecutorService PLAYER_RESOLVE')
        end=old_controller.index('    private static final ThreadPoolExecutor PLAYER_INIT',start)
        generated=pool_before/'ResolvePoolBaselineChecks.java'
        generated.write_text((resolve_fixture/'ResolvePoolBaselineChecks.template').read_text('utf-8').replace(
            '/* ACTUAL_PREVIOUS_POOL */',old_controller[start:end]),'utf-8')
        compile_java('compile-resolve-pool-before',[generated],pool_before/'classes')
        run('baseline-resolve-thread-bound',[java,'-cp',pool_before/'classes','com.pilipala.marcomovie.ResolvePoolBaselineChecks'],
            expected_failure='playback resolution must not create unbounded plugin threads')
    if args.doh_budget_baseline_root:
        previous=args.doh_budget_baseline_root/'android/src/main/java/com/pilipala/marcomovie'
        old_doh=build/'doh-before'
        compile_java('compile-doh-before',[previous/'Cms.java'],old_doh,test_cp)
        for label,test,mode,message in [
            ('queue','DohBudgetChecks','--baseline-cancel','cancelled DNS batch must release queued requests and waiter promptly'),
            ('scope','DohScopeChecks','--baseline-scope','DoH endpoint must have its own cancellable connection scope'),
            ('config','DohScopeChecks','--baseline-config','obsolete endpoint configuration cannot refill cleared DNS cache')]:
            run('baseline-doh-'+label,[java,'-Dfile.encoding=UTF-8','-cp',str(old_doh)+os.pathsep+runtime_cp,
                'com.pilipala.marcomovie.'+test,mode],expected_failure=message)
        old_close=build/'request-close-before'
        compile_java('compile-request-close-before',[previous/'RequestScope.java'],old_close,test_cp)
        run('baseline-request-close-idle',[java,'-cp',str(old_close)+os.pathsep+runtime_cp,
            'com.pilipala.marcomovie.RequestCloseSchedulerChecks','--baseline-idle'],
            expected_failure='request-close domain must retire idle core workers')
    metadata_fixture=ROOT/'android/tests/fixtures/metadata-flow'
    metadata_current=(ROOT/'android/src/main/java/com/pilipala/marcomovie/ImmersivePoster.java').read_text('utf-8')
    metadata_activity=(ROOT/'android/src/main/java/com/pilipala/marcomovie/MainActivity.java').read_text('utf-8')
    metadata_support=[ROOT/'android/src/main/java/com/pilipala/marcomovie'/name for name in
        ('RequestScope.java','RequestCloseScheduler.java','MetadataUiScope.java','MetadataFlights.java','MetadataWorkScheduler.java')]
    def metadata_flow(source,target,label):
        target.mkdir(parents=True)
        text=(metadata_fixture/'MetadataFlow.template').read_text('utf-8')
        at=source.index('INFLIGHT_RATINGS =');start=source.rfind('    private static final ',0,at)
        fields=source[start:source.index('    private static final String SESSION_DOUBAN_BID',at)]
        fields=fields.replace('new java.util.concurrent.ConcurrentHashMap<>()','new LegacyFlightMap<>()')
        text=text.replace('/* ACTUAL_FLIGHT_FIELDS */',fields)
        at=source.index('    static void resolveMediaRatings(')
        ratings=source[at:source.index('    static SubjectDetails parseDoubanSubjectJson(',at)]
        at=source.index('    static void resolveSubjectDetails(')
        subjects=source[at:source.index('    private static void collectVerifiedBilibiliVerticalCovers(',at)]
        if 'MetadataFlights<Ratings>' in fields:
            for body in (ratings,subjects):
                producer=body[body.index('        flight.start('):]
                if re.search(r'\ba\s*\.',producer) or 'onResolved' in producer:
                    raise RuntimeError('Metadata producer must not capture the Activity/view callback')
        text=text.replace('/* ACTUAL_RATINGS */',ratings).replace('/* ACTUAL_SUBJECT */',subjects)
        count='return INFLIGHT_RATINGS.listeners();' if 'MetadataFlights<Ratings>' in fields else 'int count=0;for(java.util.List<?> v:INFLIGHT_RATINGS.values())count+=v.size();return count;'
        text=text.replace('/* ACTUAL_LISTENER_COUNT */',count)
        text=text.replace('/* ACTUAL_CANCEL_ARTWORK */',category_section(metadata_activity,'    void cancelArtwork()'))
        text=text.replace('/* ACTUAL_CANCEL_PAGES */',category_section(metadata_activity,'    void cancelPageRequests()'))
        generated=target/'MetadataFlow.java';generated.write_text(text,'utf-8')
        compile_java('compile-'+label,[generated,metadata_fixture/'MetadataFlowChecks.java',*metadata_support],target/'classes',test_cp)
        return target/'classes'
    def metadata_http_flow(source,target,label):
        target.mkdir(parents=True)
        at=source.index('    private static String httpGetText(')
        text=(metadata_fixture/'MetadataHttpFlow.template').read_text('utf-8').replace('/* ACTUAL_HTTP_HELPERS */',
            source[at:source.index('    final class Art extends ImageView',at)])
        generated=target/'MetadataHttpFlow.java';generated.write_text(text,'utf-8')
        compile_java('compile-'+label,[generated,metadata_fixture/'MetadataHttpChecks.java',*metadata_support[:2]],target/'classes')
        return target/'classes'
    meta=metadata_flow(metadata_current,build/'metadata-flow','metadata-flow')
    run('test-MetadataFlowChecks',[java,'-Dfile.encoding=UTF-8','-cp',str(meta)+os.pathsep+runtime_cp,
        'com.pilipala.marcomovie.MetadataFlowChecks'])
    meta_http=metadata_http_flow(metadata_current,build/'metadata-http','metadata-http')
    run('test-MetadataHttpChecks',[java,'-Dfile.encoding=UTF-8','-cp',meta_http,'com.pilipala.marcomovie.MetadataHttpChecks'])
    if args.metadata_baseline_root:
        previous=(args.metadata_baseline_root/'android/src/main/java/com/pilipala/marcomovie/ImmersivePoster.java').read_text('utf-8')
        before=metadata_flow(previous,build/'metadata-before','metadata-before')
        for label,mode,message in [('owner','--baseline-owner','page cancellation must detach actual metadata waiters and in-flight key'),
            ('rejection','--baseline-reject','rejected metadata must release its in-flight key and UI callback'),
            ('join','--baseline-join','joining metadata listener must not be stranded when producer completes')]:
            run('baseline-metadata-'+label,[java,'-Dfile.encoding=UTF-8','-cp',str(before)+os.pathsep+runtime_cp,
                'com.pilipala.marcomovie.MetadataFlowChecks',mode],expected_failure=message)
        before_http=metadata_http_flow(previous,build/'metadata-http-before','metadata-http-before')
        for label,mode in [('text','--text'),('image','--image')]:
            run('baseline-metadata-http-'+label,[java,'-Dfile.encoding=UTF-8','-cp',before_http,
                'com.pilipala.marcomovie.MetadataHttpChecks',mode],
                expected_failure='metadata HTTP must attach its connection to the request scope')
    hd_artwork_fixture=ROOT/'android/tests/fixtures/hd-artwork-flow'
    run('test-HdFixtureQuiescenceChecks', [sys.executable,
        ROOT/'android/tests/run_hd_fixture_settle_checks.py',
        '--jdk', args.jdk, '--out', build/'hd-fixture-quiescence'])
    def hd_artwork_flow(source,target,label):
        target.mkdir(parents=True)
        current=metadata_current
        # Only the two blur consumer bodies vary in the historical controls.
        markers=['    void soften(Bitmap bitmap)', '    private void applyWideBitmap(Bitmap wide)']
        bodies=[category_section(source,marker) for marker in markers]
        bodies += [category_section(current,marker) for marker in (
            '    static final class SoftArtwork {', '    private static SoftArtwork prepareSoftArtwork(',
            '    static final class HeroArtwork {', '    private static HeroArtwork resolveHeroArtwork(',
            '    static void loadOfficialLandscapeInto(', '    private static Bitmap findOfficialWide(',
            '    void resolveHdBackdrop(', '    private static Bitmap findVerifiedPortrait(',
            '    private void displayWideArtwork(', '    private static Bitmap findHdPortrait(')]
        start=current.index('    void load(\n            String address,\n            String title,\n            String year,\n            String actor,\n            String director,\n            boolean resolveWide,')
        bodies.append(category_section(current[start:],'    void load('))
        start=current.index('            final boolean allowThirdPartyLookup,')
        start=current.rfind('    static void resolveHdPortraitPoster(',0,start)
        bodies.append(category_section(current[start:],'    static void resolveHdPortraitPoster('))
        text=(hd_artwork_fixture/'HdArtworkFlow.template').read_text('utf-8').replace('/* ACTUAL_METHODS */','\n'.join(bodies))
        for marker,signature in [('/* ACTUAL_CANCEL_ARTWORK */','    void cancelArtwork()'),('/* ACTUAL_CANCEL_PAGES */','    void cancelPageRequests()')]:
            text=text.replace(marker,category_section(metadata_activity,signature))
        generated=target/'HdArtworkFlow.java';generated.write_text(text,'utf-8')
        support=[ROOT/'android/src/main/java/com/pilipala/marcomovie'/n for n in
            ('ArtworkTasks.java','ArtworkWorkScheduler.java','RequestScope.java','RequestCloseScheduler.java','MetadataUiScope.java','MetadataFlights.java')]
        compile_java('compile-'+label,[generated,hd_artwork_fixture/'HdArtworkFlowChecks.java',*support],target/'classes')
        return target/'classes'
    art=hd_artwork_flow(metadata_current,build/'hd-artwork-flow','hd-artwork-flow')
    run('test-HdArtworkFlowChecks',[java,'-Dfile.encoding=UTF-8','-Djava.io.tmpdir='+str(build),'-cp',art,
        'com.pilipala.marcomovie.HdArtworkFlowChecks'])
    if args.artwork_jobs_baseline_root:
        previous=(args.artwork_jobs_baseline_root/'android/src/main/java/com/pilipala/marcomovie/ImmersivePoster.java').read_text('utf-8')
        before=hd_artwork_flow(previous,build/'hd-artwork-before','hd-artwork-before')
        for label,mode,message in [('wide','--wide','latest cached-wide bitmap must keep its own blur and ambient result'),
                ('page','--page','page cancellation must revoke an active cached-wide blur delivery'),
                ('generation','--generation','cached-wide blur must not repaint a new page generation')]:
            run('baseline-hd-artwork-'+label,[java,'-Dfile.encoding=UTF-8','-Djava.io.tmpdir='+str(build),'-cp',before,
                'com.pilipala.marcomovie.HdArtworkFlowChecks',mode],expected_failure=message)
    if args.bridge_network_baseline_root:
        previous=args.bridge_network_baseline_root/'android/src/main/java/com/github/catvod/crawler'
        before=build/'bridge-network-before'
        compile_java('compile-bridge-network-before',[previous/'Spider.java',previous/'SpiderApi.java'],before,test_cp)
        for label,mode,message in [
                ('dns-cancel','--dns-cancel','host DNS parent cancellation must wake the waiting race promptly'),
                ('dns-sibling','--dns-sibling','winning host DNS endpoint must cancel the slow sibling Call'),
                ('dns-config','--dns-config','obsolete host DNS configuration must reject its late winning result'),
                ('batch-cancel','--batch-cancel','host batch parent cancellation must return ordered per-item failures promptly'),
                ('batch-queue','--batch-queue','one valid 128-item batch must not create an unbounded 112-item backlog'),
                ('client-body','--client-body','shared host client cancellation must remain attached through body consumption')]:
            run('baseline-bridge-network-'+label,[java,'-Dfile.encoding=UTF-8','-cp',str(before)+os.pathsep+runtime_cp,
                'com.pilipala.marcomovie.BridgeNetworkChecks',mode],expected_failure=message)
    if 'LiveController.releaseCatalogs(this);' not in (ROOT/'android/src/main/java/com/pilipala/marcomovie/MainActivity.java').read_text('utf-8'):
        raise RuntimeError('MainActivity destroy must close its live catalogue owner')
    live_fixture=ROOT/'android/tests/fixtures/live-scope-flow'
    live_current=(ROOT/'android/src/main/java/com/pilipala/marcomovie/LiveController.java').read_text('utf-8')
    def live_scope_flow(source,target,label):
        target.mkdir(parents=True)
        text=(live_fixture/'LiveControllerFlow.template').read_text('utf-8')
        text=text.replace('/* ACTUAL_IO_CONTEXT */',category_section(
            (ROOT/'android/src/main/java/com/pilipala/marcomovie/LiveCatalogIoContext.java').read_text('utf-8'),
            'final class LiveCatalogIoContext extends ContextWrapper {'))
        start=source.index('    private static final ')
        fields=source[start:source.index('    private LiveController()',start)]
        methods='\n'.join(category_section(source,marker) for marker in (
            '    static void clearCatalogCache()', '    private static String catalogCacheKey(',
            '    static LiveCatalog.Catalog peekCachedCatalog(', '    static LiveEpgService.Guide peekCachedGuide('))
        methods+='\n'+category_section(live_current,'    private static final class CatalogSnapshot {')
        release=category_section(live_current,'    static void releaseCatalogs(') if 'LiveCatalogCache<CachedCatalog>' in fields else ''
        methods+='\n'+release
        text=text.replace('/* ACTUAL_FIELDS */',fields).replace('/* ACTUAL_CACHE_AND_SNAPSHOT */',methods)
        for placeholder,marker in [('/* ACTUAL_LOADER */','    private static LiveCatalog.Catalog loadSingleCatalog('),
                ('/* ACTUAL_EMBY */','    private static LiveCatalog.Catalog loadEmbyLiveCatalog('),
                ('/* ACTUAL_EPG_ENRICH */','    private static LiveEpgService.Guide enrichCatalogWithEpg('),
                ('/* ACTUAL_EPG_DIALOG */','    static void showEpgAndCatchupDialog(')]:
            text=text.replace(placeholder,category_section(source,marker))
        start=source.index('    static LiveCatalog.Catalog loadCatalog(\n            MainActivity a, LiveCatalog.Source source, boolean forceRefresh)')
        text=text.replace('/* ACTUAL_LOAD_CATALOG */',category_section(source[start:],'    static LiveCatalog.Catalog loadCatalog('))
        text=text.replace('/* ACTUAL_EPG_RESULT */',category_section(live_current,'    private static final class EpgResult {'))
        text=text.replace('/* ACTUAL_OWNER_RELEASE */','LiveControllerFlow.releaseCatalogs(a);' if release else '')
        generated=target/'LiveControllerFlow.java';generated.write_text(text,'utf-8')
        support=[ROOT/'android/src/main/java/com/pilipala/marcomovie'/name for name in (
            'LiveCatalogCache.java','LiveCatalogBatch.java','ScopedCompletionRace.java','RequestScope.java','RequestCloseScheduler.java',
            'MetadataUiScope.java','MetadataFlights.java','TvSearchContext.java')]
        compile_java('compile-'+label,[generated,*sorted(live_fixture.rglob('*.java')),*support],target/'classes',str(json_classes))
        return str(target/'classes')+os.pathsep+str(json_classes)
    live=live_scope_flow(live_current,build/'live-scope-flow','live-scope-flow')
    run('test-LiveControllerFlowChecks',[java,'-Dfile.encoding=UTF-8','-cp',live,'com.pilipala.marcomovie.LiveControllerFlowChecks'])
    if args.live_scope_baseline_root:
        previous=(args.live_scope_baseline_root/'android/src/main/java/com/pilipala/marcomovie/LiveController.java').read_text('utf-8')
        before=live_scope_flow(previous,build/'live-scope-before','live-scope-before')
        for mode,message in [('six','actual live merge must attempt every directory, not only the first six'),
                ('cancel','leaving live page must revoke child batch promptly'),
                ('config','stale live configuration must not publish into its replacement cache'),
                ('namespace','live catalogue cache must not cross Activity/private namespace'),
                ('headers','live cache identity must include exact source request headers'),
                ('epg','late EPG must not write into a replaced live session'),
                ('epg-scope','manual EPG lookup must own a cancellable request scope')]:
            run('baseline-live-scope-'+mode,[java,'-Dfile.encoding=UTF-8','-cp',before,
                'com.pilipala.marcomovie.LiveControllerFlowChecks','--'+mode],expected_failure=message)
    publication_fixture=ROOT/'android/tests/fixtures/playback-session'
    def publication_flow(source,target,label):
        target.mkdir(parents=True)
        text=source.read_text('utf-8');start=text.index('                                    final MoviePlayer ready = candidate;')
        end=text.index('                                                ready.bindSubtitles(',start)
        start=text.index('sessionOwner.publish(' if 'sessionOwner.publish(' in text[start:end] else 'a.ui.post(',start)
        generated=target/'PlaybackPublication.java'
        release_start=text.index('    static void releasePlayer(MainActivity a) {')
        release_end=text.index('    static boolean dispatchPlaybackKey(',release_start)
        switch_start=text.index('    static void prepareInPlaceSwitch(')
        switch_end=text.index('    static void showEpisodeDetails(',switch_start)
        generated.write_text((publication_fixture/'PlaybackPublication.template').read_text('utf-8').replace(
            '/* ACTUAL_PUBLICATION */',text[start:end]).replace('/* ACTUAL_RELEASE */',text[release_start:release_end])
            .replace('/* ACTUAL_SWITCH */',text[switch_start:switch_end]),'utf-8')
        compile_java('compile-'+label,[generated,publication_fixture/'PlaybackPublicationChecks.java',
            ROOT/'android/src/main/java/com/pilipala/marcomovie/PlaybackSession.java',
            ROOT/'android/src/main/java/com/pilipala/marcomovie/ThunderCleanupPolicy.java'],target/'classes')
        return target/'classes'
    published=publication_flow(ROOT/'android/src/main/java/com/pilipala/marcomovie/PlaybackController.java',
                               build/'playback-publication','playback-publication')
    run('test-PlaybackPublicationChecks',[java,'-cp',published,'com.pilipala.marcomovie.PlaybackPublicationChecks'])
    if args.playback_session_baseline_root:
        previous=publication_flow(args.playback_session_baseline_root/'android/src/main/java/com/pilipala/marcomovie/PlaybackController.java',
                                  build/'playback-publication-baseline','playback-publication-baseline')
        for mode,message in [('dropped','discarded publication callback must not leak the initialized player'),
                             ('rejected','rejected UI publication must release initialized player')]:
            run('baseline-playback-publication-'+mode,[java,'-cp',previous,
                'com.pilipala.marcomovie.PlaybackPublicationChecks',mode],expected_failure=message)
    startup_fixture=ROOT/'android/tests/fixtures/startup-prewarm'
    startup=build/'startup-prewarm';startup.mkdir()
    activity_text=(ROOT/'android/src/main/java/com/pilipala/marcomovie/MainActivity.java').read_text('utf-8')
    start=activity_text.index('    void scheduleStartupPrewarm(')
    end=activity_text.index('    static int recordStartupBootGuard(',start)
    startup_source=startup/'StartupPrewarmFlow.java'
    startup_source.write_text((startup_fixture/'StartupPrewarmFlow.template').read_text('utf-8').replace(
        '/* ACTUAL_SCHEDULE */',activity_text[start:end]),'utf-8')
    scheduler_sources=[ROOT/'android/src/main/java/com/pilipala/marcomovie'/name for name in
                       ('StartupPrewarm.java','ActivityWorkScheduler.java','RequestScope.java','RequestCloseScheduler.java','TvSearchContext.java')]
    compile_java('compile-startup-prewarm-flow',[startup_source,startup_fixture/'StartupPrewarmFlowChecks.java',
                                               *scheduler_sources],startup/'classes')
    run('test-StartupPrewarmFlowChecks',[java,'-cp',startup/'classes','com.pilipala.marcomovie.StartupPrewarmFlowChecks'])
    if args.scheduler_baseline_root:
        previous=(args.scheduler_baseline_root/'android/src/main/java/com/pilipala/marcomovie/MainActivity.java').read_text('utf-8')
        declarations=[]
        for field in ('worker','phoneticWork'):
            match=re.search(r'    final ExecutorService '+field+r' = [^;]+;',previous)
            if not match:raise RuntimeError('Previous scheduler declaration missing: '+field)
            declarations.append(match.group(0))
        old=startup/'SchedulerBaselineChecks.java'
        old.write_text((startup_fixture/'SchedulerBaselineChecks.template').read_text('utf-8').replace(
            '/* BASELINE_DECLARATIONS */','\n'.join(declarations)),'utf-8')
        compile_java('compile-scheduler-baseline',[old,*scheduler_sources],startup/'baseline')
        for mode,message in [('idle','idle page pool must retire core threads'),
                             ('shutdown','shutdown must cancel queued future and release its scope')]:
            run('baseline-scheduler-'+mode,[java,'-cp',startup/'baseline',
                'com.pilipala.marcomovie.SchedulerBaselineChecks',mode],expected_failure=message)
    native = build / 'native-boundary'
    danmu_flow = build/'danmu-playback-sync'
    danmu_flow.mkdir()
    controls_text=(ROOT/'android/src/main/java/com/pilipala/marcomovie/PlaybackControls.java').read_text('utf-8')
    sync_start=controls_text.index('    void syncDanmuPlaybackState() {')
    sync_end=controls_text.index('    static boolean shouldCloseDetachedSegmentCache(', sync_start)
    sync_fixture=ROOT/'android/tests/fixtures/danmu-playback-sync'
    sync_source=danmu_flow/'PlaybackControls.java'
    sync_source.write_text((sync_fixture/'PlaybackControls.template').read_text('utf-8').replace(
        '/* ACTUAL_SYNC_METHOD */',controls_text[sync_start:sync_end]),'utf-8')
    compile_java('compile-danmu-playback-sync', [sync_source,sync_fixture/'DanmuPlaybackSyncChecks.java'], danmu_flow/'classes')
    run('test-DanmuPlaybackSyncChecks', [java, '-Dfile.encoding=UTF-8', '-cp', danmu_flow/'classes',
                                       'com.pilipala.marcomovie.DanmuPlaybackSyncChecks'])
    buffer_flow = build/'playback-buffer-ui'
    buffer_flow.mkdir()
    player_text=(ROOT/'android/src/main/java/com/pilipala/marcomovie/MoviePlayer.java').read_text('utf-8')
    b_start=player_text.index('    public boolean isBuffering() {')
    b_end=player_text.index('    public boolean isPlaying()', b_start)
    u_start=controls_text.index('    void syncBufferingIndicator() {')
    u_end=controls_text.index('    void tick()', u_start)
    buffer_source=buffer_flow/'BufferUiChecks.java'
    buffer_source.write_text((ROOT/'android/tests/fixtures/playback-buffer-ui/BufferUiChecks.template').read_text('utf-8')
        .replace('/* ACTUAL_BUFFER_METHOD */',player_text[b_start:b_end])
        .replace('/* ACTUAL_UI_METHOD */',controls_text[u_start:u_end]),'utf-8')
    compile_java('compile-buffer-ui', [buffer_source], buffer_flow/'classes')
    run('test-BufferUiChecks', [java,'-cp',buffer_flow/'classes','com.pilipala.marcomovie.BufferUiChecks'])
    artwork_fixture=ROOT/'android/tests/fixtures/artwork-flow'
    def artwork_flow(source, target, label):
        target.mkdir(parents=True)
        text=source.read_text('utf-8')
        def section(start,end):
            at=text.index(start);return text[at:text.index(end,at)]
        template=(artwork_fixture/'ArtworkFlow.template').read_text('utf-8')
        template=template.replace('/* ACTUAL_CANCEL */',section('    static void cancel(', '    static void trimMemory('))
        template=template.replace('/* ACTUAL_POSTER */',section('    static void poster(', '    private static void startPosterLoad('))
        template=template.replace('/* ACTUAL_NORMALIZE */',section('    static String normalizeArtworkAddress(', '    private static final String BROWSER_IMAGE_UA'))
        template=template.replace('/* ACTUAL_LOAD */',section('    private static void startPosterLoad(', '    private static File diskCacheFile('))
        template=template.replace('/* ACTUAL_DISK */',section('    private static File diskCacheFile(', '    static String normalizeArtworkAddress('))
        template=template.replace('/* BASELINE_FIELDS */','private static final Map<String,List<ImageView>> IN_FLIGHT=new HashMap<>();' if 'IN_FLIGHT' in text else '')
        generated=target/'ArtworkFlow.java';generated.write_text(template,'utf-8')
        compile_java('compile-'+label,[generated,*sorted(artwork_fixture.rglob('*.java')),
            ROOT/'android/src/main/java/com/pilipala/marcomovie/ArtworkRequestRegistry.java',
            ROOT/'android/src/main/java/com/pilipala/marcomovie/PosterDiskCache.java',
            ROOT/'android/src/main/java/com/pilipala/marcomovie/BoundedFileCache.java',
            ROOT/'android/src/main/java/com/pilipala/marcomovie/RequestScope.java',
            ROOT/'android/src/main/java/com/pilipala/marcomovie/RequestCloseScheduler.java'],target/'classes')
        return target/'classes'
    artwork_classes=artwork_flow(ROOT/'android/src/main/java/com/pilipala/marcomovie/ImageLoader.java',build/'artwork-flow','artwork-flow')
    run('test-ArtworkFlowChecks',[java,'-cp',artwork_classes,'com.pilipala.marcomovie.ArtworkFlowChecks'])
    bitmap_inventory=build/'bitmap-allocation-tally'
    compile_java('compile-bitmap-allocation-tally', [ROOT/'android/tests/device/BitmapAllocationTally.java',
                 ROOT/'android/tests/BitmapAllocationTallyChecks.java'],bitmap_inventory)
    run('test-BitmapAllocationTallyChecks',[java,'-cp',bitmap_inventory,'com.pilipala.marcomovie.BitmapAllocationTallyChecks'])
    if args.artwork_rebind_baseline_root:
        previous=artwork_flow(args.artwork_rebind_baseline_root/'android/src/main/java/com/pilipala/marcomovie/ImageLoader.java',build/'artwork-rebind-before','artwork-rebind-before')
        for label,mode,message in [('drawable','--blank-drawable','blank poster source must release the previous displayed bitmap'),
                                   ('subscriber','--blank-flight','blank poster source must revoke the previous view subscription')]:
            run('baseline-artwork-rebind-'+label,[java,'-cp',previous,'com.pilipala.marcomovie.ArtworkFlowChecks',mode],expected_failure=message)
    if args.resource_baseline_root:
        previous=artwork_flow(args.resource_baseline_root/'android/src/main/java/com/pilipala/marcomovie/ImageLoader.java',build/'artwork-baseline','artwork-baseline')
        for name,mode,message in [
            ('owner','--baseline-owner','independent activities must own independent poster flights'),
            ('cancel','--baseline-cancel','cancelled queued artwork must release its coalescing slot'),
            ('disk','--baseline-disk','poster disk cache must prune expired owned entries')]:
            run('baseline-artwork-'+name,[java,'-cp',previous,'com.pilipala.marcomovie.ArtworkFlowChecks',mode],expected_failure=message)
    cat_flow = build/'cat-current-update-flow'
    compile_java('compile-cat-current-update-flow',
                 sorted((ROOT/'android/tests/fixtures/cat-current-update').rglob('*.java')) +
                 [ROOT/'android/src/main/java/com/pilipala/marcomovie/CatPawUpdater.java',
                  ROOT/'android/src/main/java/com/pilipala/marcomovie/CatSubscriptionRepository.java'], cat_flow)
    run('test-CatPawUpdaterFlowChecks', [java, '-Dfile.encoding=UTF-8', '-cp', cat_flow,
                                       'com.pilipala.marcomovie.CatPawUpdaterFlowChecks'])
    if args.cat_update_baseline_root:
        before_source=args.cat_update_baseline_root/'android/src/main/java/com/pilipala/marcomovie'
        before_flow=build/'cat-update-scope-baseline'
        compile_java('compile-cat-update-scope-baseline', sorted((ROOT/'android/tests/fixtures/cat-current-update').rglob('*.java'))+
                     [before_source/'CatPawUpdater.java'],before_flow)
        run('baseline-cat-update-scope',[java,'-Dfile.encoding=UTF-8','-cp',before_flow,
            'com.pilipala.marcomovie.CatPawUpdaterFlowChecks','--baseline-scope'],
            expected_failure='update chooser must offer complete package scope, not the first Douban site name')
        before_catalog=build/'cat-update-catalog-baseline'
        compile_java('compile-cat-update-catalog-baseline',[before_source/'CatSubscriptionUpdate.java'],before_catalog,test_cp)
        run('baseline-cat-update-homepage',[java,'-Dfile.encoding=UTF-8','-cp',str(before_catalog)+os.pathsep+runtime_cp,
            'com.pilipala.marcomovie.CatSubscriptionUpdateChecks','--baseline-homepage-collapse'],
            expected_failure='homepage-only response must not replace whole source catalog')

    native_sources = [p for p in fixtures.rglob('*.java') if 'http-shims' not in p.parts]
    compile_java('compile-native-boundary', native_sources + [ROOT/'android/src/main/java/com/pilipala/marcomovie/TvBoxPlayer.java'], native, test_cp)
    run('test-TvBoxLifecycleChecks', [java, '-cp', str(native) + os.pathsep + runtime_cp, 'com.pilipala.marcomovie.TvBoxLifecycleChecks'])
    focus_fixtures = ROOT/'android/tests/fixtures/search-focus'
    focus_classes = build/'search-focus'
    compile_java('compile-search-focus', sorted(focus_fixtures.rglob('*.java')) +
                 [ROOT/'android/src/main/java/com/pilipala/marcomovie/TvSearchFocus.java'], focus_classes)
    run('test-SearchFocusChecks', [java, '-Dfile.encoding=UTF-8', '-cp', focus_classes,
                                 'com.pilipala.marcomovie.SearchFocusChecks', ROOT])
    if args.search_baseline_root:
        before = build/'search-baseline-classes'
        source = args.search_baseline_root/'android/src/main/java/com/pilipala/marcomovie'
        compile_java('compile-search-baseline', [source/'SearchVariants.java', source/'TvSearchPages.java'], before, test_cp)
        before_cp = str(before) + os.pathsep + runtime_cp
        for mode, expected in {
            'direct': 'original query must reject unrelated source recommendations',
            'page': 'next page must reject unrelated direct-query results too',
        }.items():
            run('baseline-search-' + mode,
                [java, '-Dfile.encoding=UTF-8', '-cp', before_cp,
                 'com.pilipala.marcomovie.SearchRelevanceChecks', ROOT, '--baseline-' + mode],
                expected_failure=expected)
    if args.baseline_zip:
        baseline_src = build/'baseline-src'; baseline_src.mkdir()
        baseline = build/'baseline-classes'
        with zipfile.ZipFile(args.baseline_zip) as archive:
            for name in ('MediaDiskCache.java', 'HlsStreamProxy.java'):
                (baseline_src/name).write_bytes(archive.read('MarcoMovie-0.6.1/android/src/main/java/com/pilipala/marcomovie/' + name))
        compile_java('compile-baseline', sorted(baseline_src.glob('*.java')), baseline, test_cp)
        baseline_cp = str(baseline) + os.pathsep + runtime_cp
        run('baseline-cache', [java, '-cp', baseline_cp, 'com.pilipala.marcomovie.PlaybackRepairChecks', 'cache'], expected_failure='reject short in-memory media body')
        run('baseline-hls', [java, '-cp', baseline_cp, 'com.pilipala.marcomovie.PlaybackRepairChecks'], expected_failure='extensionless audio playlist')
    if args.general_baseline_zip:
        before_src = build/'general-baseline-src'; before_src.mkdir()
        before = build/'general-baseline-classes'
        with zipfile.ZipFile(args.general_baseline_zip) as archive:
            for name in ('SearchCoordinator.java', 'ConfigStore.java'):
                (before_src/name).write_bytes(archive.read('MarcoMovie-0.6.1/android/src/main/java/com/pilipala/marcomovie/' + name))
        compile_java('compile-general-baseline', sorted(before_src.glob('*.java')), before, test_cp)
        before_cp = str(before) + os.pathsep + runtime_cp
        negative_cases = {
            'search-listener': 'listener failure must not stall subsequent sources',
            'search-empty': 'empty search session cannot be started twice',
            'config-delete': 'config delete failure must be reported',
            'config-reentrant': 'config writer must not wait for itself',
        }
        for mode, expected in negative_cases.items():
            run('baseline-general-' + mode, [java, '-cp', before_cp, 'com.pilipala.marcomovie.GeneralBugChecks', mode], expected_failure=expected)
    if args.cat_baseline_root:
        before = build/'cat-baseline-classes'
        source = args.cat_baseline_root/'android/src/main/java/com/pilipala/marcomovie'
        compile_java('compile-cat-baseline', [source/'SpiderHttpEngine.java'], before, test_cp)
        run('baseline-cat-http-query',
            [java, '-Dfile.encoding=UTF-8', '-cp', str(before) + os.pathsep + runtime_cp,
             'com.pilipala.marcomovie.CatCompatibilityChecks', '--baseline-http'],
            expected_failure='type5 action path must not be appended inside its query')
    current_sha={p.relative_to(ROOT).as_posix():hashlib.sha256(p.read_bytes()).hexdigest() for p in production_sources}
    if current_sha!=source_sha256:raise RuntimeError('Production sources changed during verification; no release report produced')
    for entry,asset in runtime_assets.items():
        if hashlib.sha256((ROOT/asset['source']).read_bytes()).hexdigest()!=asset['sha256']:
            raise RuntimeError('Runtime asset changed during verification: '+entry)
    report = {'complete':True,'source_sha256':source_sha256,'runtime_assets':runtime_assets,
              'production_jar_sha256':hashlib.sha256(prod_jar.read_bytes()).hexdigest(),
              'dex_sha256':{p.name:hashlib.sha256(p.read_bytes()).hexdigest() for p in sorted((build/'dex').glob('*.dex'))} if args.d8_jar else {},
              'production_source_files': len(sources), 'production_class_files': len(list(classes.rglob('*.class'))),
              'downloads': False, 'tv_or_adb_access': False, 'apk_modified': False,
              'dex_generated': bool(args.d8_jar), 'results': logs}
    (build/'verification.json').write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding='utf-8')
    print('ALL PASS. Verification report: ' + str(build/'verification.json'))


if __name__ == '__main__':
    main()
