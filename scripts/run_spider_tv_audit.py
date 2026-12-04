"""Exact Spider-Man incident repro. Existing main APK only; no substitutions or setting changes."""
import json,os,re,subprocess
from run_cat_tv_acceptance import ROOT,ADB,DEVICE,OUT,run,probe
from run_gold_danmu_tv_acceptance import runtime

STATE='com.pilipala.marcomovie.catstatetest'
TEST='com.pilipala.marcomovie.spiderstalltest'
TITLE='蜘蛛侠崭新之日'

def main():
    (OUT/'driver-pid.txt').write_text(str(os.getpid()),'ascii')
    summary={'requested_title':TITLE,'main_app_not_reinstalled':True,'passed':False}
    try:
        assert run('device-state',['get-state'],12).strip()=='device'
        run('wake',['shell','input','keyevent','KEYCODE_WAKEUP'],15)
        run('mute',['shell','cmd','media_session','volume','--stream','3','--set','0'])
        path=run('installed-path',['shell','pm','path','com.pilipala.marcomovie']).strip().split('package:',1)[1]
        digest=run('installed-hash',['shell','sha256sum',path]).split()[0]
        assert digest=='d761e1b61e29ab74f9ee339daf1ffceabf77f90c7ebb36dd5ae7f0b0c779a485','Main APK changed; no replacement attempted'
        summary['main_apk_sha256']=digest
        run('install-state',['install','-r',ROOT/'android/build/gold-danmu-continuity-fix-20261128/joint-state-probe-corrected/search-update-probe.apk'])
        before=probe('state-before',STATE,'TvInstallStateProbe',extra={'dismiss_known_test_crash':'true'})
        run('install-spider-probe',['install','-r',ROOT/'android/build/spiderman-stall-audit-20261128/tv-probe/search-update-probe.apk'])
        result=runtime('spider',package=TEST,klass='TvSpiderStallProbe',extra={'target_title':TITLE,'observe_ms':'180000'},timeout=420)
        summary['spider']=result
        run('wake-final',['shell','input','keyevent','KEYCODE_WAKEUP'],15)
        final=probe('state-final',STATE,'TvInstallStateProbe',extra={'dismiss_known_test_crash':'true'})
        same=before['protected_preference_digests']==final['protected_preference_digests']
        retained=set(before['history_identity_digests']).issubset(set(final['history_identity_digests']))
        summary.update(account_and_player_settings_preserved=same,original_history_retained=retained,
                       passed=bool(result.get('passed') and result.get('protected_account_and_playback_settings_unchanged') and same and retained))
    except Exception as error:summary['failure']=str(error);print('STOP '+str(error),flush=True)
    finally:
        for package in (TEST,STATE):
            try:run('cleanup-'+package.split('.')[-1],['uninstall',package],30)
            except Exception:pass
        try:run('normal-app',['shell','am','start','-n','com.pilipala.marcomovie/.MainActivity'],20)
        except Exception:pass
        (OUT/'spider-summary.json').write_text(json.dumps(summary,ensure_ascii=False,indent=2),'utf-8')
    print(json.dumps({k:summary.get(k) for k in ('passed','account_and_player_settings_preserved','original_history_retained','failure')},ensure_ascii=False),flush=True)
    return 0 if summary['passed'] else 1

if __name__=='__main__':raise SystemExit(main())
