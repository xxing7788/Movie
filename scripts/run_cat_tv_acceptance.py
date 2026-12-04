"""Explicit same-signed update/acceptance for the user's one named TV. No scans or settings writes."""
from pathlib import Path
import hashlib,json,re,subprocess,time,sys,os
from tv_update import device_address
ROOT=Path(__file__).resolve().parents[1]
ADB=Path(os.environ.get('MARCOMOVIE_ADB', 'missing-adb'))
DEVICE=os.environ.get('MARCOMOVIE_TV_DEVICE', '')
OUT=ROOT/'android/build/cat-bridge-20261128/device-acceptance'
if '--out' in sys.argv: OUT=Path(sys.argv[sys.argv.index('--out')+1]).resolve()
if not OUT.is_relative_to(ROOT/'android/build'):raise RuntimeError('acceptance output must stay in build directory')
OUT.mkdir(parents=True,exist_ok=True)
def run(name,args,timeout=180):
    if os.environ.get('MARCOMOVIE_TV_CONFIRMED') != '1':raise RuntimeError('Explicit current TV authorization required')
    device_address(DEVICE)
    if not ADB.is_file():raise RuntimeError('Existing explicitly selected ADB required')
    p=subprocess.run([str(ADB),'-s',DEVICE,*map(str,args)],capture_output=True,timeout=timeout)
    text=(p.stdout+p.stderr).decode('utf-8',errors='replace')
    (OUT/(name+'.log')).write_text(text,'utf-8')
    if p.returncode:raise RuntimeError(name+' failed; see local log')
    return text
def probe(name,package,klass,mode='check',extra=None):
    parameters=[value for key,value0 in (extra or {}).items() for value in ('-e',str(key),str(value0))]
    text=run(name,['shell','am','instrument','-w','-r','-e','mode',mode,*parameters,package+'/com.pilipala.marcomovie.'+klass],240)
    values=re.findall(r'INSTRUMENTATION_RESULT: result=(\{[^\r\n]+\})',text)
    if not values:raise RuntimeError(name+' missing instrumentation result')
    result=json.loads(values[-1]);(OUT/(name+'.json')).write_text(json.dumps(result,ensure_ascii=False,indent=2),'utf-8')
    print(name,json.dumps({'passed':result.get('passed'),'checks':result.get('checks'),'protected_settings_unchanged':result.get('protected_account_and_playback_settings_unchanged'),'failure':result.get('failure')},ensure_ascii=False),flush=True)
    if not result.get('passed') or not result.get('protected_account_and_playback_settings_unchanged'):raise RuntimeError(name+' acceptance failed')
    return result
if __name__=='__main__':
    packages=['com.pilipala.marcomovie.catstatetest','com.pilipala.marcomovie.catbridgetest','com.pilipala.marcomovie.catbilitest']
    summary={'device':DEVICE,'installed':False,'passed':False}
    try:
        run('volume-zero',['shell','cmd','media_session','volume','--stream','3','--set','0'])
        resume='--resume' in sys.argv
        original_uid=(OUT/'uid-before.log').read_text('utf-8') if resume else run('uid-before',['shell','pm','list','packages','-U','com.pilipala.marcomovie'])
        uid_before=re.search(r'^package:com\.pilipala\.marcomovie uid:(\d+)\s*$',original_uid,re.M).group(1)
        run('install-state-probe',['install','-r',ROOT/'android/build/cat-bridge-20261128/state-probe/search-update-probe.apk'])
        before=json.loads((OUT/'state-before.json').read_text('utf-8')) if resume else probe('state-before',packages[0],'TvInstallStateProbe')
        apk=ROOT.parent/'猫源宿主桥接与直播修复-20261128/MarcoMovie-0.6.1-cat-live-update.apk'
        if '--apk' in sys.argv:apk=Path(sys.argv[sys.argv.index('--apk')+1]).resolve()
        digest=hashlib.sha256(apk.read_bytes()).hexdigest()
        expected=sys.argv[sys.argv.index('--sha256')+1] if '--sha256' in sys.argv else '9162e8110fe378fdf24dca11ef36fdb6efc284b7c2877f73f485c6e9b8d6612e'
        if digest!=expected:raise RuntimeError('APK hash changed')
        if not resume:
            result=run('install-main',['install','-r',apk]);assert 'Success' in result,'install not confirmed'
        summary.update(installed=True,apk_sha256=digest)
        print('main APK same-signed update installed',flush=True)
        path=run('installed-path',['shell','pm','path','com.pilipala.marcomovie']).strip().split('package:',1)[1]
        assert run('installed-hash',['shell','sha256sum',path]).split()[0]==digest
        uid_after=re.search(r'^package:com\.pilipala\.marcomovie uid:(\d+)\s*$',run('uid-after',['shell','pm','list','packages','-U','com.pilipala.marcomovie']),re.M).group(1)
        assert uid_after==uid_before,'main application UID changed'
        after=probe('state-after-install',packages[0],'TvInstallStateProbe')
        assert before['protected_preference_digests']==after['protected_preference_digests'],'protected prefs changed on update'
        assert before['history_raw_digest']==after['history_raw_digest'],'history changed on update'
        summary.update(uid_preserved=True,account_and_playback_preferences_preserved=True,history_unchanged_on_install=True)
        for folder,package,klass,mode,name in [('final-tv-probe',packages[1],'TvCatBridgeProbe','check','bridge'),('final-bili-probe',packages[2],'TvBiliMediaProbe','play','bili-play')]:
            test_apk=ROOT/'android/build/cat-bridge-20261128'/folder/'search-update-probe.apk'
            if name=='bili-play' and '--bili-probe' in sys.argv:
                test_apk=Path(sys.argv[sys.argv.index('--bili-probe')+1]);klass='TvExoBiliProbe'
            run('install-'+name,['install','-r',test_apk])
            summary[name]=probe(name,package,klass,mode)
        final=probe('state-after-play',packages[0],'TvInstallStateProbe')
        assert before['protected_preference_digests']==final['protected_preference_digests'],'protected prefs changed during acceptance'
        assert set(before['history_identity_digests']).issubset(set(final['history_identity_digests'])),'existing history entry removed'
        summary.update(passed=True,existing_history_retained=True)
    except Exception as error:
        summary['failure']=str(error);print('STOP',str(error),flush=True)
    finally:
        for package in packages:
            try:run('cleanup-'+package.split('.')[-1],['uninstall',package],30)
            except Exception:pass
        try:run('normal-home',['shell','am','start','-n','com.pilipala.marcomovie/.MainActivity'],30)
        except Exception:pass
        (OUT/'update-bridge-bili-summary.json').write_text(json.dumps(summary,ensure_ascii=False,indent=2),'utf-8')
    raise SystemExit(0 if summary['passed'] else 1)
