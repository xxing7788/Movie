"""Install only on the specified TV: no playback, audio writes, account edits or data clearing."""
import hashlib,json,re,sys,subprocess
from run_cat_tv_acceptance import ROOT,ADB,DEVICE,OUT,run
PACKAGE='com.pilipala.marcomovie'
TEST=PACKAGE+'.installsnapshottest'
APK=ROOT.parent/'猫源整包更新修复-20261129/MarcoMovie-0.6.1-cat-subscription-update-fix.apk'
EXPECTED='21f101d9fc1d686c6b852ad994d4e75dc2f183936369f32b82529d212ef6aeb5'
PREVIOUS='4db3064b83343575c980a3e14a27e3efc0f9dbcddd658ed63aefcbe837eada79'
PROBE=ROOT/'android/build/cross-source-hls-install-20261129/snapshot-probe/search-update-probe.apk'
def digest():
    location=run('installed-location',['shell','pm','path',PACKAGE],20).strip().split('package:',1)[1]
    return run('installed-sha',['shell','sha256sum',location],30).split()[0]
def uid():
    return re.search(r'^package:com\.pilipala\.marcomovie uid:(\d+)\s*$',run('uid',['shell','pm','list','packages','-U',PACKAGE],20),re.M).group(1)
def snapshot(name):
    raw=run(name,['shell','am','instrument','-w','-r',TEST+'/com.pilipala.marcomovie.TvInstallSnapshotProbe'],60)
    matches=re.findall(r'INSTRUMENTATION_RESULT: result=(\{[^\r\n]+\})',raw)
    if not matches:raise RuntimeError('Read-only snapshot returned no result')
    data=json.loads(matches[-1]);(OUT/(name+'.json')).write_text(json.dumps(data,indent=2),'utf-8')
    assert data.get('passed'),'Read-only preference snapshot failed'
    return data
summary={'device':DEVICE,'passed':False,'installed':False,'playback_tested':False,'audio_changed':False,'data_cleared':False,'subscription_update_triggered':False}
try:
    assert PROBE.is_file() and hashlib.sha256(APK.read_bytes()).hexdigest()==EXPECTED,'Local artifact validation failed'
    state=subprocess.run([str(ADB),'-s',DEVICE,'get-state'],capture_output=True,timeout=12)
    if state.returncode:run('connect',['connect',DEVICE],25)
    assert run('device-state',['get-state'],12).strip()=='device'
    previous=digest();assert previous in (PREVIOUS,EXPECTED),'Installed main package differs from known releases; no replacement attempted'
    before_uid=uid();summary['previous_apk_sha256']=previous
    assert 'Success' in run('install-snapshot',['install','-r',PROBE],90)
    before=snapshot('before')
    if previous!=EXPECTED:
        assert 'Success' in run('install-main',['install','-r',APK],300),'Same-signed overwrite install not confirmed'
    summary.update(installed=True,apk_sha256=EXPECTED,install_skipped_already_current=previous==EXPECTED)
    assert digest()==EXPECTED and uid()==before_uid,'Installed package hash or UID verification failed'
    after=snapshot('after')
    unchanged=before['preference_file_digests']==after['preference_file_digests']
    summary.update(installed_hash_verified=True,uid_preserved=True,all_preference_files_unchanged=unchanged,preference_file_count=after['preference_file_count'])
    assert unchanged,'Private preference files changed during install; no attempt made to rewrite them'
    summary['passed']=True
except Exception as error:
    summary['failure']=str(error);print('STOP: '+str(error),flush=True)
finally:
    try:run('remove-owned-snapshot',['uninstall',TEST],30)
    except Exception:pass
    if summary.get('installed'):
        try:
            launch=run('launch-updated-app',['shell','am','start','-W','-n',PACKAGE+'/.MainActivity'],45)
            summary['launch_command_succeeded']='Status: ok' in launch
        except Exception as error:summary['launch_failure']=str(error)
    try:run('disconnect',['disconnect',DEVICE],20)
    except Exception:pass
    (OUT/'installation-result.json').write_text(json.dumps(summary,ensure_ascii=False,indent=2),'utf-8')
print(json.dumps(summary,ensure_ascii=False,indent=2),flush=True)
raise SystemExit(0 if summary['passed'] else 1)
