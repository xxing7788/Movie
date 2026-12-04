"""Same-signed, muted acceptance of real Gold playback and danmu motion on the one specified TV."""
import hashlib,json,os,re,subprocess,threading,sys
from run_cat_tv_acceptance import ROOT,ADB,DEVICE,OUT,run,probe

APK=ROOT.parent/'金牌播放与弹幕联合修复-20261128/MarcoMovie-0.6.1-gold-danmu-continuity-fix.apk'
EXPECTED='d761e1b61e29ab74f9ee339daf1ffceabf77f90c7ebb36dd5ae7f0b0c779a485'
BASE=ROOT/'android/build/gold-danmu-continuity-fix-20261128'
STATE='com.pilipala.marcomovie.catstatetest'
TEST='com.pilipala.marcomovie.goldcontinuitytest'

def runtime(mode,package=TEST,klass='TvGoldDanmuContinuityProbe',extra=None,timeout=360):
    run('wake-before-'+mode,['shell','input','keyevent','KEYCODE_WAKEUP'],15)
    parameters=[value for key,value0 in (extra or {}).items() for value in ('-e',str(key),str(value0))]
    command=[str(ADB),'-s',DEVICE,'shell','am','instrument','-w','-r','-e','mode',mode,'-e','dismiss_known_test_crash','true',
             *parameters,package+'/com.pilipala.marcomovie.'+klass]
    process=subprocess.Popen(command,stdout=subprocess.PIPE,stderr=subprocess.STDOUT)
    timer=threading.Timer(timeout,process.kill);timer.start();lines=[]
    try:
        with (OUT/(mode+'.log')).open('w',encoding='utf-8') as log:
            for data in iter(process.stdout.readline,b''):
                line=data.decode('utf-8',errors='replace');lines.append(line);log.write(line);log.flush()
                if line.startswith('INSTRUMENTATION_STATUS: check='):print(mode+': '+line.strip(),flush=True)
        process.wait(timeout=8)
    finally:timer.cancel();process.stdout.close()
    values=re.findall(r'INSTRUMENTATION_RESULT: result=(\{[^\r\n]+\})',''.join(lines))
    if not values:
        run('stop-incomplete-'+mode,['shell','am','force-stop','com.pilipala.marcomovie'],20)
        raise RuntimeError(mode+' instrumentation missing result; test stopped')
    result=json.loads(values[-1]);(OUT/(mode+'.json')).write_text(json.dumps(result,ensure_ascii=False,indent=2),'utf-8')
    print(json.dumps({'phase':mode,'passed':result.get('passed'),'failure':result.get('failure'),
                     'real_danmu_motion_verified':result.get('real_danmu_motion_verified'),
                     'rebuffer_events':result.get('rebuffer_events'),'max_nonadvancing_ms':result.get('max_nonadvancing_ms')},ensure_ascii=False),flush=True)
    return result

def main():
    (OUT/'driver-pid.txt').write_text(str(os.getpid()),'ascii')
    summary={'device':DEVICE,'installed':False,'passed':False,'muted_tests_only':True,'source_update_not_repeated':True}
    try:
        state=subprocess.run([str(ADB),'-s',DEVICE,'get-state'],capture_output=True,timeout=12)
        if state.returncode:run('connect',['connect',DEVICE],25)
        assert run('device-state',['get-state'],12).strip()=='device'
        run('wake-before-state',['shell','input','keyevent','KEYCODE_WAKEUP'],15)
        run('volume-zero',['shell','cmd','media_session','volume','--stream','3','--set','0'])
        uid=lambda text:re.search(r'^package:com\.pilipala\.marcomovie uid:(\d+)\s*$',text,re.M).group(1)
        old_uid=uid(run('uid-before',['shell','pm','list','packages','-U','com.pilipala.marcomovie']))
        state_apk=BASE/'joint-state-probe-corrected/search-update-probe.apk'
        known_crash={'dismiss_known_test_crash':'true'}
        run('install-state-probe',['install','-r',state_apk]);before=probe('state-before',STATE,'TvInstallStateProbe',extra=known_crash)
        assert hashlib.sha256(APK.read_bytes()).hexdigest()==EXPECTED,'local APK hash mismatch'
        if '--resume-installed' not in sys.argv:
            assert 'Success' in run('install-main',['install','-r',APK]),'same-signed install not confirmed'
        else:summary['main_install_skipped_already_matches']=True
        summary.update(installed=True,apk_sha256=EXPECTED)
        path=run('installed-path',['shell','pm','path','com.pilipala.marcomovie']).strip().split('package:',1)[1]
        assert run('installed-hash',['shell','sha256sum',path]).split()[0]==EXPECTED,'installed APK hash mismatch'
        assert uid(run('uid-after',['shell','pm','list','packages','-U','com.pilipala.marcomovie']))==old_uid,'main UID changed'
        run('wake-after-install',['shell','input','keyevent','KEYCODE_WAKEUP'],15)
        installed=probe('state-after-install',STATE,'TvInstallStateProbe',extra=known_crash)
        assert before['protected_preference_digests']==installed['protected_preference_digests'],'protected settings changed on install'
        assert before['history_raw_digest']==installed['history_raw_digest'],'history changed on install'
        summary.update(uid_preserved=True,history_unchanged_on_install=True,protected_settings_unchanged_on_install=True)
        print('Joint APK installed and verified; account/player settings and history preserved',flush=True)
        run('install-continuity-probe',['install','-r',BASE/'joint-tv-probe-corrected/search-update-probe.apk'])
        for mode in ('gold','danmu'):
            try:summary[mode]=runtime(mode)
            except Exception as error:summary[mode]={'passed':False,'failure':str(error)}
        run('wake-before-final-state',['shell','input','keyevent','KEYCODE_WAKEUP'],15)
        final=probe('state-final',STATE,'TvInstallStateProbe',extra=known_crash)
        same=before['protected_preference_digests']==final['protected_preference_digests']
        retained=set(before['history_identity_digests']).issubset(set(final['history_identity_digests']))
        summary.update(account_and_playback_preferences_preserved=same,existing_history_retained=retained)
        phases=all(summary.get(mode,{}).get('passed') and summary.get(mode,{}).get('protected_account_and_playback_settings_unchanged')
                   and summary.get(mode,{}).get('danmu_settings_including_server_and_secret_unchanged') for mode in ('gold','danmu'))
        summary['technical_checks_passed']=bool(phases and same and retained)
        summary['passed']=bool(summary['technical_checks_passed'] and summary.get('danmu',{}).get('real_danmu_acceptance_passed'))
    except Exception as error:summary['failure']=str(error);print('STOP '+str(error),flush=True)
    finally:
        for pkg in (TEST,STATE):
            try:run('cleanup-'+pkg.split('.')[-1],['uninstall',pkg],30)
            except Exception:pass
        try:run('normal-home',['shell','am','start','-n','com.pilipala.marcomovie/.MainActivity'],20)
        except Exception:pass
        (OUT/'joint-device-summary.json').write_text(json.dumps(summary,ensure_ascii=False,indent=2),'utf-8')
    print(json.dumps({k:summary.get(k) for k in ('installed','passed','technical_checks_passed','account_and_playback_preferences_preserved','existing_history_retained','failure')},ensure_ascii=False),flush=True)
    return 0 if summary['passed'] else 1

if __name__=='__main__':raise SystemExit(main())
