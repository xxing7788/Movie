"""Fail-closed packaging checks using local fake artifacts; no signing, ADB or network."""
from pathlib import Path
import hashlib
import importlib.util
import json
import subprocess
import sys
import tempfile

ROOT = Path(__file__).resolve().parents[2]


def module(name, path):
    spec = importlib.util.spec_from_file_location(name, path)
    value = importlib.util.module_from_spec(spec); spec.loader.exec_module(value); return value


builder = module('verified_tv_builder', ROOT/'scripts/build_verified_tv_update.py')
sampler = module('tv_resource_sampler', ROOT/'scripts/collect_tv_resource_snapshot.py')
checks = 0


def check(value, message):
    global checks
    if not value: raise AssertionError(message)
    checks += 1


with tempfile.TemporaryDirectory(prefix='release-provenance-') as temporary:
    root = Path(temporary); verified = root/'verified'; verified.mkdir()
    source = root/'android/src/main/java/example/A.java'; source.parent.mkdir(parents=True); source.write_text('class A {}', 'utf-8')
    jar = verified/'production-classes.jar'; jar.write_bytes(b'fixture jar')
    dex = verified/'dex/classes.dex'; dex.parent.mkdir(); dex.write_bytes(b'fixture dex')
    asset = root/'shared/catpaw/host.cjs'; asset.parent.mkdir(parents=True); asset.write_text('fixture', 'utf-8')
    positive = ['test-TvUpdateChecks','test-MaintainedUpdateChecks','test-CatPawPrivateKeyStoreChecks','test-OwnedCatPawServiceChecks','test-BitmapAllocationTallyChecks','test-AccountTaskChecks','test-AccountTransportChecks','test-AccountDialogFlowChecks','test-LiveResourceChecks','test-LiveControllerFlowChecks','test-BridgeNetworkChecks','test-ArtworkProducerOwnershipChecks','test-ArtworkTasksChecks','test-HdArtworkFlowChecks','test-MetadataOwnershipChecks','test-MetadataFlowChecks','test-MetadataHttpChecks','test-ScopedCompletionRaceChecks','test-DohBudgetChecks','test-DohScopeChecks','test-RequestCloseSchedulerChecks','test-PlaybackResolveSchedulerChecks','test-ResolveUiFlowChecks','test-CategoryListingCacheChecks','test-HomeCategoryFlowChecks','test-HomeRefreshChecks','compile-production','api23-callback-check','dex-production','test-PlaybackRepairChecks',
                'test-LocalProxyRangeChecks','test-GoldReloginChecks','test-GoldCategoryPagingFlowChecks','test-WallpaperLifecycleFlowChecks','test-HdFixtureQuiescenceChecks','test-DanmuEngineChecks',
                'test-CatPawUpdaterFlowChecks','test-ResourceLifecycleChecks','test-ArtworkFlowChecks',
                'test-ActivityWorkSchedulerChecks','test-StartupPrewarmChecks','test-StartupPrewarmFlowChecks',
                'test-GoldAccountRepositoryChecks','test-GoldAccountBoundaryChecks',
                'test-CatSubscriptionRepositoryChecks','test-PlaybackSessionChecks','test-PlaybackPublicationChecks',
                'test-GoldTransportChecks','test-GoldLoginConnectionsChecks','test-GoldMediaCookieGateChecks','test-GoldUiGuardChecks','test-GoldScopedMediaChecks','test-GoldAuthenticatedPrefetchChecks','test-source-provenance','test-GoldReplyCloseChecks','test-ChunkedRangeHeaderChecks','test-CatPawBiliDurlHostChecks','test-ApplicationHttpCookiesChecks']
    report = {'complete':True,'dex_generated':True,
              'source_sha256':{source.relative_to(root).as_posix():builder.sha(source)},
              'production_jar_sha256':builder.sha(jar),'dex_sha256':{'classes.dex':builder.sha(dex)},
              'runtime_assets':{'assets/catpaw/host.cjs':{'source':asset.relative_to(root).as_posix(),'sha256':builder.sha(asset)}},
              'results':{name:{'exit_code':0,'expected_failure':None} for name in positive}}
    close_controls = {
        'baseline-maintained-updater': 'one maintained artifact; no mirror/original fallback',
        'baseline-chunk-range-header': 'resumed Media3 OkHttp request must carry exactly one Range header',
        'baseline-catpaw-bili-cdn': 'Bili API-provided CDN and port must not be rejected',
        'baseline-catpaw-bili-durl': 'Bili successful single-durl must survive DASH-only service',
        'baseline-gold-reply-close-direct': 'Gold response close must not race an active body read',
        'baseline-gold-reply-close-scope-first': 'Gold cancelled response close must await reader unwind',
    }
    for name, marker in close_controls.items():
        log = verified/(name+'.log'); log.write_text(marker, 'utf-8')
        report['results'][name] = {'exit_code':1,'expected_failure':marker,'log':str(log)}
    path = verified/'verification.json'

    def publish(): path.write_text(json.dumps(report), 'utf-8')

    def refuses(label):
        try: builder.validate_verified(root, verified)
        except RuntimeError: check(True,label)
        else: raise AssertionError(label)

    publish(); builder.validate_verified(root,verified); check(True,'verified inputs accepted')
    source.write_text('class Changed {}','utf-8'); refuses('source mutation rejected'); source.write_text('class A {}','utf-8')
    extra=source.with_name('Extra.java'); extra.write_text('class Extra {}','utf-8'); refuses('unverified source addition rejected'); extra.unlink()
    jar.write_bytes(b'changed'); refuses('JAR mutation rejected'); jar.write_bytes(b'fixture jar')
    dex.write_bytes(b'changed'); refuses('DEX mutation rejected'); dex.write_bytes(b'fixture dex')
    other=dex.with_name('classes2.dex'); other.write_bytes(b'extra'); refuses('unverified DEX addition rejected'); other.unlink()
    report['complete']=False; publish(); refuses('incomplete run rejected'); report['complete']=True
    report['results']['test-ResourceLifecycleChecks']['exit_code']=1; publish(); refuses('failed positive suite rejected')
    report['results']['test-ResourceLifecycleChecks']['exit_code']=0
    evidence=verified/'negative.log'; evidence.write_text('expected fixture regression','utf-8')
    report['results']['baseline-fixture']={'exit_code':1,'expected_failure':'expected fixture regression','log':str(evidence)}
    publish(); builder.validate_verified(root,verified); check(True,'documented negative control accepted')
    evidence.write_text('unrelated failure','utf-8'); refuses('wrong negative failure rejected'); evidence.write_text('expected fixture regression','utf-8')
    report['results']['test-ResourceLifecycleChecks']={'exit_code':1,'expected_failure':'expected fixture regression','log':str(evidence)}
    publish(); refuses('required positive cannot be relabelled as expected failure')
    report['results']['test-ResourceLifecycleChecks']={'exit_code':0,'expected_failure':None}; publish()
    asset.write_text('changed','utf-8'); refuses('unverified runtime asset rejected'); asset.write_text('fixture','utf-8')
    gate=report['results'].pop('test-GoldMediaCookieGateChecks'); publish(); refuses('media cookie acceptance gate cannot be omitted')
    report['results']['test-GoldMediaCookieGateChecks']={'exit_code':1,'expected_failure':None}; publish(); refuses('failing media cookie gate blocks packaging')
    report['results']['test-GoldMediaCookieGateChecks']={'exit_code':1,'expected_failure':'expected fixture regression','log':str(evidence)}
    publish(); refuses('media compatibility gate cannot be relabelled as passing negative control')
    report['results']['test-GoldMediaCookieGateChecks']=gate; publish()
    category=report['results'].pop('test-HomeCategoryFlowChecks'); publish(); refuses('category cache real-flow gate cannot be omitted')
    report['results']['test-HomeCategoryFlowChecks']={'exit_code':1,'expected_failure':None}; publish(); refuses('failed category cache flow blocks release')
    report['results']['test-HomeCategoryFlowChecks']={'exit_code':1,'expected_failure':'expected fixture regression','log':str(evidence)}
    publish(); refuses('category compatibility gate cannot be relabelled negative')
    report['results']['test-HomeCategoryFlowChecks']=category; publish()
    paging=report['results'].pop('test-GoldCategoryPagingFlowChecks'); publish(); refuses('Gold category paging gate cannot be omitted')
    report['results']['test-GoldCategoryPagingFlowChecks']={'exit_code':1,'expected_failure':None}; publish(); refuses('failed Gold category paging blocks release')
    report['results']['test-GoldCategoryPagingFlowChecks']={'exit_code':1,'expected_failure':'expected fixture regression','log':str(evidence)}
    publish(); refuses('Gold category paging positive gate cannot be relabelled negative')
    report['results']['test-GoldCategoryPagingFlowChecks']=paging; publish()
    wallpaper=report['results'].pop('test-WallpaperLifecycleFlowChecks'); publish(); refuses('wallpaper lifecycle gate cannot be omitted')
    report['results']['test-WallpaperLifecycleFlowChecks']={'exit_code':1,'expected_failure':None}; publish(); refuses('failed wallpaper lifecycle blocks release')
    report['results']['test-WallpaperLifecycleFlowChecks']={'exit_code':1,'expected_failure':'expected fixture regression','log':str(evidence)}
    publish(); refuses('wallpaper lifecycle positive gate cannot be relabelled negative')
    report['results']['test-WallpaperLifecycleFlowChecks']=wallpaper; publish()
    quiescence=report['results'].pop('test-HdFixtureQuiescenceChecks'); publish(); refuses('HD fixture quiescence gate cannot be omitted')
    report['results']['test-HdFixtureQuiescenceChecks']={'exit_code':1,'expected_failure':None}; publish(); refuses('failed HD fixture quiescence blocks release')
    report['results']['test-HdFixtureQuiescenceChecks']={'exit_code':1,'expected_failure':'expected fixture regression','log':str(evidence)}
    publish(); refuses('HD fixture quiescence positive gate cannot be relabelled negative')
    report['results']['test-HdFixtureQuiescenceChecks']=quiescence; publish()
    resolver=report['results'].pop('test-ResolveUiFlowChecks'); publish(); refuses('bounded resolver UI gate cannot be omitted')
    report['results']['test-ResolveUiFlowChecks']={'exit_code':1,'expected_failure':None}; publish(); refuses('failed resolver UI gate blocks release')
    report['results']['test-ResolveUiFlowChecks']={'exit_code':1,'expected_failure':'expected fixture regression','log':str(evidence)}
    publish(); refuses('resolver UI gate cannot be relabelled negative')
    report['results']['test-ResolveUiFlowChecks']=resolver; publish()
    dns=report['results'].pop('test-DohScopeChecks'); publish(); refuses('scoped DNS acceptance gate cannot be omitted')
    report['results']['test-DohScopeChecks']={'exit_code':1,'expected_failure':None}; publish(); refuses('failed DNS scope gate blocks release')
    report['results']['test-DohScopeChecks']={'exit_code':1,'expected_failure':'expected fixture regression','log':str(evidence)}
    publish(); refuses('DNS scope gate cannot be relabelled negative')
    report['results']['test-DohScopeChecks']=dns; publish()
    metadata=report['results'].pop('test-MetadataFlowChecks'); publish(); refuses('actual metadata flow gate cannot be omitted')
    report['results']['test-MetadataFlowChecks']={'exit_code':1,'expected_failure':None}; publish(); refuses('failed metadata flow gate blocks release')
    report['results']['test-MetadataFlowChecks']={'exit_code':1,'expected_failure':'expected fixture regression','log':str(evidence)}
    publish(); refuses('metadata flow gate cannot be relabelled negative')
    report['results']['test-MetadataFlowChecks']=metadata; publish()
    hd=report['results'].pop('test-HdArtworkFlowChecks'); publish(); refuses('actual HD artwork gate cannot be omitted')
    report['results']['test-HdArtworkFlowChecks']={'exit_code':1,'expected_failure':None}; publish(); refuses('failed HD artwork gate blocks release')
    report['results']['test-HdArtworkFlowChecks']={'exit_code':1,'expected_failure':'expected fixture regression','log':str(evidence)}
    publish(); refuses('HD artwork gate cannot be relabelled negative')
    report['results']['test-HdArtworkFlowChecks']=hd; publish()
    bridge=report['results'].pop('test-BridgeNetworkChecks'); publish(); refuses('actual host bridge network gate cannot be omitted')
    report['results']['test-BridgeNetworkChecks']={'exit_code':1,'expected_failure':None}; publish(); refuses('failed bridge network gate blocks release')
    report['results']['test-BridgeNetworkChecks']={'exit_code':1,'expected_failure':'expected fixture regression','log':str(evidence)}
    publish(); refuses('host bridge gate cannot be relabelled negative')
    report['results']['test-BridgeNetworkChecks']=bridge; publish()
    live=report['results'].pop('test-LiveControllerFlowChecks'); publish(); refuses('actual live controller gate cannot be omitted')
    report['results']['test-LiveControllerFlowChecks']={'exit_code':1,'expected_failure':None}; publish(); refuses('failed live controller gate blocks release')
    report['results']['test-LiveControllerFlowChecks']={'exit_code':1,'expected_failure':'expected fixture regression','log':str(evidence)}
    publish(); refuses('live controller gate cannot be relabelled negative')
    report['results']['test-LiveControllerFlowChecks']=live; publish()
    account=report['results'].pop('test-AccountDialogFlowChecks'); publish(); refuses('account dialog actual-flow gate cannot be omitted')
    report['results']['test-AccountDialogFlowChecks']={'exit_code':1,'expected_failure':None}; publish(); refuses('failed account dialog flow blocks release')
    report['results']['test-AccountDialogFlowChecks']={'exit_code':1,'expected_failure':'expected fixture regression','log':str(evidence)}
    publish(); refuses('account dialog gate cannot be relabelled negative')
    report['results']['test-AccountDialogFlowChecks']=account; publish()
    device=report['results'].pop('test-TvUpdateChecks'); publish(); refuses('device entry actual-code fake-device gate cannot be omitted')
    report['results']['test-TvUpdateChecks']={'exit_code':1,'expected_failure':None}; publish(); refuses('failed device entry gate blocks release')
    report['results']['test-TvUpdateChecks']={'exit_code':1,'expected_failure':'expected fixture regression','log':str(evidence)}
    publish(); refuses('device entry gate cannot be relabelled negative')
    report['results']['test-TvUpdateChecks']=device; publish()
    update=report['results'].pop('test-MaintainedUpdateChecks'); publish(); refuses('maintained updater gate cannot be omitted')
    report['results']['test-MaintainedUpdateChecks']={'exit_code':1,'expected_failure':None}; publish(); refuses('failed maintained updater blocks release')
    report['results']['test-MaintainedUpdateChecks']={'exit_code':1,'expected_failure':'expected fixture regression','log':str(evidence)}
    publish(); refuses('maintained updater cannot be relabelled negative')
    report['results']['test-MaintainedUpdateChecks']=update; publish()
    for name in ('test-CatPawPrivateKeyStoreChecks', 'test-OwnedCatPawServiceChecks'):
        gate=report['results'].pop(name); publish(); refuses('owned service key gate cannot be omitted: '+name)
        report['results'][name]={'exit_code':1,'expected_failure':None}; publish(); refuses('failed owned service key gate blocks release: '+name)
        report['results'][name]={'exit_code':1,'expected_failure':'expected fixture regression','log':str(evidence)}
        publish(); refuses('owned service key gate cannot be relabelled negative: '+name)
        report['results'][name]=gate; publish()
    tally=report['results'].pop('test-BitmapAllocationTallyChecks'); publish(); refuses('bitmap identity diagnostic gate cannot be omitted')
    report['results']['test-BitmapAllocationTallyChecks']={'exit_code':1,'expected_failure':None}; publish(); refuses('failed bitmap identity gate blocks release')
    report['results']['test-BitmapAllocationTallyChecks']={'exit_code':1,'expected_failure':'expected fixture regression','log':str(evidence)}
    publish(); refuses('bitmap identity gate cannot be relabelled negative')
    report['results']['test-BitmapAllocationTallyChecks']=tally; publish()
    close_gate=report['results'].pop('test-GoldReplyCloseChecks'); publish(); refuses('response-close positive gate cannot be omitted')
    report['results']['test-GoldReplyCloseChecks']={'exit_code':1,'expected_failure':None}; publish(); refuses('response-close failure blocks packaging')
    report['results']['test-GoldReplyCloseChecks']={'exit_code':1,'expected_failure':'expected fixture regression','log':str(evidence)}
    publish(); refuses('response-close positive gate cannot be relabelled negative')
    report['results']['test-GoldReplyCloseChecks']=close_gate; publish()
    for name, marker in close_controls.items():
        gate=report['results'].pop(name); publish(); refuses('required old-close regression cannot be omitted: '+name)
        report['results'][name]=dict(gate,exit_code=0); publish(); refuses('old code must actually fail: '+name)
        report['results'][name]=dict(gate,expected_failure='unrelated marker'); publish(); refuses('unrelated old-code failure not accepted: '+name)
        report['results'][name]=gate; publish()
    durl=report['results'].pop('test-CatPawBiliDurlHostChecks'); publish(); refuses('Bili durl real-host gate cannot be omitted')
    report['results']['test-CatPawBiliDurlHostChecks']={'exit_code':1,'expected_failure':None}; publish(); refuses('Bili durl failure blocks release')
    report['results']['test-CatPawBiliDurlHostChecks']={'exit_code':1,'expected_failure':'expected fixture regression','log':str(evidence)}; publish(); refuses('Bili positive cannot be relabelled negative')
    report['results']['test-CatPawBiliDurlHostChecks']=durl; publish()
    parsed=sampler.memory_values(' Java Heap: 123\n Native Heap: 456\n Graphics: 789\n TOTAL PSS: 4321\n')
    check(parsed['total_pss_kib']==4321 and parsed['java_heap_pss_kib']==123 and parsed['native_heap_pss_kib']==456,'resource counters parsed')
    check(sampler.memory_values('unavailable')['total_pss_kib'] is None,'unknown counter is not fabricated zero')
    output=root/'must-not-exist.json'
    command=[sys.executable,str(ROOT/'scripts/collect_tv_resource_snapshot.py'),'--adb',str(root/'missing-adb'),
             '--device','192.168.1.100:5555','--out',str(output)]
    result=subprocess.run(command,capture_output=True,timeout=10)
    check(result.returncode==2 and not output.exists(),'no TV command without explicit sampling-window confirmation')

print('ALL PASS release_provenance_checks:',checks,'; local fake artifacts only')
