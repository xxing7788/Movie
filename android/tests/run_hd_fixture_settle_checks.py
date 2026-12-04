"""Deterministically check the actual HD test wait protocol; never a device/performance test."""
from pathlib import Path
import argparse
import hashlib
import json
import os
import subprocess
from run_gold_category_paging_checks import method

ROOT=Path(__file__).resolve().parents[2]
FIXTURE=ROOT/'android/tests/fixtures/hd-artwork-flow'


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--jdk',type=Path,default=os.environ.get('MARCOMOVIE_JDK',os.environ.get('JAVA_HOME')))
    parser.add_argument('--out',type=Path,required=True)
    args=parser.parse_args()
    if args.jdk is None:parser.error('Existing JDK required')
    out=args.out.resolve()
    if not out.is_relative_to((ROOT/'android/build').resolve()):raise ValueError('Exclusive android/build output required')
    out.mkdir(parents=True,exist_ok=False)
    source=(FIXTURE/'HdArtworkFlowChecks.java').read_text('utf-8')
    current=method(source,'static void settle(MainActivity a)')
    diagnostics=method(source,'static AssertionError settleFailure(')
    ui=method((FIXTURE/'HdArtworkFlow.template').read_text('utf-8'),'final class Ui implements MetadataUiScope.Ui')
    template=(FIXTURE/'HdFixtureQuiescence.template').read_text('utf-8')
    suffix='.exe'if os.name=='nt'else'';javac=args.jdk/'bin'/('javac'+suffix);java=args.jdk/'bin'/('java'+suffix)
    if not javac.is_file()or not java.is_file():raise FileNotFoundError('Existing JDK required; nothing downloaded')
    results={}
    for name,body in [('current',current),('baseline',(FIXTURE/'settle-before.java.txt').read_text('utf-8').strip())]:
        folder=out/name;folder.mkdir();file=folder/'HdFixtureQuiescenceChecks.java'
        file.write_text(template.replace('@@ACTUAL_SETTLE@@',body).replace('@@ACTUAL_FAILURE_DIAGNOSTICS@@',diagnostics).replace('@@ACTUAL_UI@@',ui),'utf-8')
        compile_result=subprocess.run([str(javac),'-encoding','UTF-8','-d',str(folder),str(file)],capture_output=True,timeout=45)
        (folder/'compile.log').write_bytes(compile_result.stdout+compile_result.stderr)
        if compile_result.returncode:raise RuntimeError('Fixture protocol compilation failed: '+str(folder))
        count=5 if name=='current'else 1
        for i in range(count):
            run=subprocess.run([str(java),'-cp',str(folder),'com.pilipala.marcomovie.HdFixtureQuiescenceChecks',*(['old']if name=='baseline'else[])],capture_output=True,timeout=15)
            raw=run.stdout+run.stderr;(folder/('run-'+str(i)+'.log')).write_bytes(raw)
            negative=name=='baseline'
            valid=(run.returncode!=0 and b'settlement must not return before reserved producer completes'in raw)if negative else(run.returncode==0 and b'ALL PASS HdFixtureQuiescenceChecks: 9'in raw)
            results[name+':'+str(i)]={'exit_code':run.returncode,'expected_old_protocol_failure':negative,'validated':valid,'actual_settle_sha256':hashlib.sha256(body.encode()).hexdigest()}
            if not valid:raise AssertionError('Unexpected fixture wait result: '+str(folder))
    (out/'results.json').write_text(json.dumps({'complete':True,'scope':'actual fixture settling/UI-drain plus controlled real JDK dequeue gap; not an App bug or TV proof','results':results,'network_or_ADB':False},indent=2)+'\n','utf-8')
    print('PASS HdFixtureQuiescenceChecks: 5x9 current assertions; exact old settling fails the reserved-task contract')


if __name__=='__main__':main()
