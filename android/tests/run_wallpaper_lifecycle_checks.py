"""Compile the entire actual Atmosphere class; no network, Android runtime, ADB or account access."""
from pathlib import Path
import argparse
import hashlib
import json
import os
import subprocess
from run_gold_category_paging_checks import method

ROOT = Path(__file__).resolve().parents[2]
FIXTURE = ROOT/'android/tests/fixtures/wallpaper-lifecycle'
SIGNATURE = 'static final class Atmosphere extends View'


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--jdk', type=Path, default=os.environ.get('MARCOMOVIE_JDK',os.environ.get('JAVA_HOME')))
    parser.add_argument('--source', type=Path, default=ROOT/'android/src/main/java/com/pilipala/marcomovie/ImageLoader.java')
    parser.add_argument('--out', type=Path, required=True)
    parser.add_argument('--expect-old-failure', action='store_true')
    args = parser.parse_args()
    if args.jdk is None: parser.error('Existing JDK required')
    out=args.out.resolve()
    if not out.is_relative_to((ROOT/'android/build').resolve()): raise ValueError('Use an exclusive android/build output')
    out.mkdir(parents=True,exist_ok=False)
    suffix='.exe' if os.name=='nt' else ''
    javac,java=[args.jdk/'bin'/(name+suffix) for name in ['javac','java']]
    if not javac.is_file() or not java.is_file(): raise FileNotFoundError('Existing JDK required; no download')
    current=method(args.source.read_text('utf-8'),SIGNATURE)
    versions={'current':current}
    if not args.expect_old_failure: versions['baseline']=(FIXTURE/'Atmosphere-before.java.txt').read_text('utf-8').strip()
    template=(FIXTURE/'WallpaperLifecycleFixture.java.in').read_text('utf-8')
    result={}
    for label,actual in versions.items():
        folder=out/label;folder.mkdir();file=folder/'WallpaperLifecycleFixture.java'
        file.write_text(template.replace('@@ACTUAL_ATMOSPHERE_CLASS@@',actual),'utf-8')
        compiled=subprocess.run([str(javac),'-encoding','UTF-8','-d',str(folder),str(file)],capture_output=True,timeout=45)
        (folder/'compile.log').write_bytes(compiled.stdout+compiled.stderr)
        if compiled.returncode:raise RuntimeError('Actual Atmosphere fixture compilation failed: '+str(folder))
        negative=label=='baseline' or args.expect_old_failure
        for mode in ['reattach','recycled'] if negative else [None]:
            data=folder/('owned-data-'+(mode or 'all'));data.mkdir()
            run=subprocess.run([str(java),'-cp',str(folder),'WallpaperLifecycleFixture',str(data),*([mode]if mode else [])],capture_output=True,timeout=20)
            raw=run.stdout+run.stderr;(folder/((mode or 'all')+'.log')).write_bytes(raw)
            expected='retained view must restore wallpaper after detach and reattach'if mode=='reattach'else 'attachment must replace an invalid recycled wallpaper reference'
            valid=run.returncode!=0 and expected.encode()in raw if negative else run.returncode==0 and b'ALL PASS WallpaperLifecycleFlowChecks:'in raw
            result[label+':'+str(mode)]={'exit_code':run.returncode,'expected_failure':expected if negative else None,'validated':valid,'actual_class_sha256':hashlib.sha256(actual.encode()).hexdigest()}
            if not valid:raise AssertionError('Unexpected wallpaper fixture result: '+str(folder))
    (out/'results.json').write_text(json.dumps({'complete':True,'results':result,'production_source_sha256':hashlib.sha256(args.source.read_bytes()).hexdigest(),'graphics_decoder_boundary':'synthetic','Android_or_TV_tested':False,'downloads_or_network':False},indent=2)+'\n','utf-8')
    print('PASS WallpaperLifecycleFlowChecks: actual class and exact old-class negative controls; not TV proof')


if __name__=='__main__':
    main()
