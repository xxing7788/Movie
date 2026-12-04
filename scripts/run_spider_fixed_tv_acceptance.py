"""Same-title/same-line muted acceptance; preserve account, settings, UID and history identities."""
import hashlib,json,re,sys,subprocess
from run_cat_tv_acceptance import ROOT,ADB,DEVICE,OUT,run,probe
from run_gold_danmu_tv_acceptance import runtime
STATE='com.pilipala.marcomovie.catstatetest'
TEST='com.pilipala.marcomovie.spiderstalltest'
BASE=ROOT/'android/build/spiderman-stall-fix-20261128'
APK=ROOT.parent/'蜘蛛侠播放连续性修复-20261128/MarcoMovie-0.6.1-spider-continuity-fix.apk'
OLD='d761e1b61e29ab74f9ee339daf1ffceabf77f90c7ebb36dd5ae7f0b0c779a485'
def main():
    summary={'muted_tests_only':True,'device':DEVICE,'passed':False}
    try:
        assert (BASE/'tv-probe/search-update-probe.apk').is_file(),'Temporary test APK must compile before device install'
        state=subprocess.run([str(ADB),'-s',DEVICE,'get-state'],capture_output=True,timeout=12)
        if state.returncode:run('connect',['connect',DEVICE],25)
        assert run('state',['get-state'],12).strip()=='device'
        run('wake',['shell','input','keyevent','KEYCODE_WAKEUP'])
        run('mute',['shell','cmd','media_session','volume','--stream','3','--set','0'])
        def installed_hash():
            path=run('installed-path',['shell','pm','path','com.pilipala.marcomovie']).strip().split('package:',1)[1]
            return run('installed-sha',['shell','sha256sum',path]).split()[0]
        new=hashlib.sha256(APK.read_bytes()).hexdigest()
        old=installed_hash();assert old in (OLD,new),'Unexpected installed APK; no replacement attempted'
        uid=lambda:re.search(r'^package:com\.pilipala\.marcomovie uid:(\d+)\s*$',run('uid',['shell','pm','list','packages','-U','com.pilipala.marcomovie']),re.M).group(1)
        before_uid=uid()
        run('install-state',['install','-r',ROOT/'android/build/gold-danmu-continuity-fix-20261128/joint-state-probe-corrected/search-update-probe.apk'])
        before=probe('state-before',STATE,'TvInstallStateProbe',extra={'dismiss_known_test_crash':'true'})
        if old!=new:assert 'Success' in run('install-main',['install','-r',APK])
        assert installed_hash()==new and uid()==before_uid
        summary.update(installed=True,apk_sha256=new,uid_preserved=True)
        installed=probe('state-after-install',STATE,'TvInstallStateProbe',extra={'dismiss_known_test_crash':'true'})
        assert before['protected_preference_digests']==installed['protected_preference_digests'],'Account/player preferences changed on install'
        assert before['history_raw_digest']==installed['history_raw_digest'],'History changed on install'
        summary.update(protected_settings_unchanged_on_install=True,history_unchanged_on_install=True)
        run('install-spider',['install','-r',BASE/'tv-probe/search-update-probe.apk'])
        result=runtime('spider',package=TEST,klass='TvSpiderStallProbe',extra={'target_title':'蜘蛛侠崭新之日','resume_ms':'43889','observe_ms':'300000','seek_reopen':'true'},timeout=560)
        summary['spider']=result
        final=probe('state-final',STATE,'TvInstallStateProbe',extra={'dismiss_known_test_crash':'true'})
        same=before['protected_preference_digests']==final['protected_preference_digests']
        retained=set(before['history_identity_digests']).issubset(set(final['history_identity_digests']))
        summary.update(account_and_playback_settings_preserved=same,original_history_identities_retained=retained)
        summary['passed']=bool(result.get('passed') and result.get('protected_account_and_playback_settings_unchanged') and result.get('continuous_prefetch',{}).get('hits',0)>0 and same and retained)
    except Exception as error:summary['failure']=str(error);print('STOP '+str(error),flush=True)
    finally:
        for package in (TEST,STATE):
            try:run('cleanup-'+package.split('.')[-1],['uninstall',package],30)
            except Exception:pass
        try:run('normal-app',['shell','am','start','-n','com.pilipala.marcomovie/.MainActivity'])
        except Exception:pass
        (OUT/'fixed-spider-summary.json').write_text(json.dumps(summary,ensure_ascii=False,indent=2),'utf-8')
    print(json.dumps({k:summary.get(k) for k in ('passed','installed','account_and_playback_settings_preserved','original_history_identities_retained','failure')},ensure_ascii=False),flush=True)
    return 0 if summary['passed'] else 1
if __name__=='__main__':raise SystemExit(main())
