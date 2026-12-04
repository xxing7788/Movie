"""Continue TV acceptance after the update/bridge/VOD stage. Production player, mute, cleanup."""
from run_cat_tv_acceptance import *
import threading,base64
if __name__=='__main__':
    package='com.pilipala.marcomovie.catlivetest';state='com.pilipala.marcomovie.catstatetest'
    summary={'passed':False,'actual_tv_live_decode_test':True}
    try:
        prerequisite='current-cat-update-summary.json' if '--after-current-cat-update' in sys.argv else 'update-bridge-bili-summary.json'
        previous=json.loads((OUT/prerequisite).read_text('utf-8'))
        if not previous.get('passed'):raise RuntimeError('specified update acceptance must pass first: '+prerequisite)
        live_probe=Path(sys.argv[sys.argv.index('--live-probe')+1]) if '--live-probe' in sys.argv else ROOT/'android/build/cat-bridge-20261128/live-probe/search-update-probe.apk'
        run('install-live-probe',['install','-r',live_probe])
        klass='TvExoLiveAcceptanceProbe' if '--require-exo' in sys.argv else 'TvLiveAcceptanceProbe'
        command=[str(ADB),'-s',DEVICE,'shell','am','instrument','-w','-r','-e','mode','check',package+'/com.pilipala.marcomovie.'+klass]
        process=subprocess.Popen(command,stdout=subprocess.PIPE,stderr=subprocess.STDOUT)
        timer=threading.Timer(300,process.kill);timer.start();lines=[];shots=[]
        try:
            with (OUT/'live.log').open('w',encoding='utf-8') as log:
                for data in iter(process.stdout.readline,b''):
                    line=data.decode('utf-8',errors='replace')
                    # Keep image bytes out of terminal/log output. Save owned
                    # surface snapshots as local PNGs before storing the report.
                    marker=next((value for value in ('INSTRUMENTATION_RESULT: result=','INSTRUMENTATION_STATUS: result=') if line.startswith(value)),None)
                    if marker:
                        payload=json.loads(line[len(marker):])
                        for index,case in enumerate(payload.get('channel_cases',[])):
                            encoded=case.pop('surface_image_base64',None)
                            if encoded:
                                path=OUT/('surface-'+str(index+1)+'.png');path.write_bytes(base64.b64decode(encoded));case['surface_image_path']=str(path)
                        line=marker+json.dumps(payload,ensure_ascii=False)+'\n'
                    lines.append(line);log.write(line);log.flush()
                    if 'INSTRUMENTATION_STATUS: check=' in line:print(line.strip(),flush=True)
                    if '_decoded_and_progressed' in line:
                        shot=OUT/('live-'+str(len(shots)+1)+'.png')
                        capture=subprocess.run([str(ADB),'-s',DEVICE,'exec-out','screencap','-p'],capture_output=True,timeout=12)
                        if capture.returncode==0 and capture.stdout.startswith(b'\x89PNG'):
                            shot.write_bytes(capture.stdout);shots.append(str(shot));print('saved actual TV live screenshot',flush=True)
            process.wait(timeout=5)
        finally:timer.cancel();process.stdout.close()
        values=re.findall(r'INSTRUMENTATION_RESULT: result=(\{[^\r\n]+\})',''.join(lines))
        if not values:raise RuntimeError('live probe missing result or timed out')
        result=json.loads(values[-1]);(OUT/'live.json').write_text(json.dumps(result,ensure_ascii=False,indent=2),'utf-8')
        summary.update(live=result,screenshots=shots)
        state_probe=Path(sys.argv[sys.argv.index('--state-probe')+1]) if '--state-probe' in sys.argv else ROOT/'android/build/cat-bridge-20261128/state-probe/search-update-probe.apk'
        run('reinstall-state-probe',['install','-r',state_probe])
        after=probe('state-final',state,'TvInstallStateProbe');before=json.loads((OUT/'state-before.json').read_text('utf-8'))
        same=before['protected_preference_digests']==after['protected_preference_digests']
        retained=set(before['history_identity_digests']).issubset(set(after['history_identity_digests']))
        summary.update(account_and_playback_preferences_preserved=same,existing_history_retained=retained,
                passed=bool(result.get('passed') and result.get('protected_account_and_playback_settings_unchanged') and same and retained))
        print(json.dumps({'live_passed':result.get('passed'),'channels_passed':result.get('live_channels_passed'),'settings_preserved':same,'history_retained':retained},ensure_ascii=False),flush=True)
    except Exception as error:summary['failure']=str(error);print('STOP',str(error),flush=True)
    finally:
        for pkg in (package,state):
            try:run('cleanup-'+pkg.split('.')[-1],['uninstall',pkg],30)
            except Exception:pass
        try:run('normal-home-after-live',['shell','am','start','-n','com.pilipala.marcomovie/.MainActivity'],30)
        except Exception:pass
        (OUT/'live-summary.json').write_text(json.dumps(summary,ensure_ascii=False,indent=2),'utf-8')
    raise SystemExit(0 if summary['passed'] else 1)
