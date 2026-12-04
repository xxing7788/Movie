"""Explicit same-signed TV update plus the user's real current-CatPaw refresh. One named TV only."""
from pathlib import Path
import hashlib,json,re,sys
from run_cat_tv_acceptance import ROOT,DEVICE,OUT,run,probe

def main():
    state='com.pilipala.marcomovie.catstatetest'
    test='com.pilipala.marcomovie.catupdatetest'
    summary={'device':DEVICE,'installed':False,'passed':False,'real_current_cat_refresh_authorized':True}
    try:
        run('device-state',['get-state'],15)
        run('volume-zero',['shell','cmd','media_session','volume','--stream','3','--set','0'])
        uid=lambda value:re.search(r'^package:com\.pilipala\.marcomovie uid:(\d+)\s*$',value,re.M).group(1)
        before_uid=uid(run('uid-before',['shell','pm','list','packages','-U','com.pilipala.marcomovie']))
        run('install-state-probe',['install','-r',ROOT/'android/build/cat-bridge-20261128/state-probe/search-update-probe.apk'])
        before=probe('state-before',state,'TvInstallStateProbe')
        apk=Path(sys.argv[sys.argv.index('--apk')+1]).resolve();expected=sys.argv[sys.argv.index('--sha256')+1]
        actual=hashlib.sha256(apk.read_bytes()).hexdigest();assert actual==expected,'APK hash mismatch'
        assert 'Success' in run('install-main',['install','-r',apk]),'install not confirmed'
        summary.update(installed=True,apk_sha256=actual)
        path=run('installed-path',['shell','pm','path','com.pilipala.marcomovie']).strip().split('package:',1)[1]
        assert run('installed-hash',['shell','sha256sum',path]).split()[0]==actual,'installed APK differs'
        assert before_uid==uid(run('uid-after',['shell','pm','list','packages','-U','com.pilipala.marcomovie'])),'UID changed'
        after=probe('state-after-install',state,'TvInstallStateProbe')
        assert before['protected_preference_digests']==after['protected_preference_digests'],'protected settings changed on install'
        assert before['history_raw_digest']==after['history_raw_digest'],'history changed on install'
        test_apk=Path(sys.argv[sys.argv.index('--update-probe')+1]).resolve()
        run('install-current-cat-update-probe',['install','-r',test_apk])
        summary['current_source_update']=probe('current-cat-update',test,'TvCurrentCatUpdateProbe')
        final=probe('state-after-current-cat-update',state,'TvInstallStateProbe')
        assert before['protected_preference_digests']==final['protected_preference_digests'],'protected settings changed during update'
        assert before['history_raw_digest']==final['history_raw_digest'],'history changed during source update'
        summary.update(passed=True,account_and_playback_preferences_preserved=True,history_unchanged=True,uid_preserved=True)
        print('PASS real current CatPaw update without URL entry; protected settings/history unchanged',flush=True)
    except Exception as error:
        summary['failure']=str(error);print('STOP',str(error),flush=True)
    finally:
        for package in (test,state):
            try:run('cleanup-'+package.split('.')[-1],['uninstall',package],30)
            except Exception:pass
        try:run('normal-home-after-current-cat-update',['shell','am','start','-n','com.pilipala.marcomovie/.MainActivity'],30)
        except Exception:pass
        (OUT/'current-cat-update-summary.json').write_text(json.dumps(summary,ensure_ascii=False,indent=2),'utf-8')
    return 0 if summary['passed'] else 1

if __name__=='__main__':raise SystemExit(main())
