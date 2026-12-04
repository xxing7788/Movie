"""Compile actual Gold category/normalizer methods. Offline; no Android, accounts, ADB or HTTP.

The checked-in baseline is the verbatim pre-fix category method, not a rewritten mutant.
Production text/blocked/video/videos and constants are used in both harnesses.
"""
from pathlib import Path
import argparse
import hashlib
import json
import os
import subprocess

ROOT = Path(__file__).resolve().parents[2]
FIXTURE = ROOT / 'android/tests/fixtures/gold-category-paging'
CATEGORY = 'public String category(String categoryId, int page, Map<String, String> selections)'


def method(source, signature):
    start = source.index(signature)
    pos = source.index('{', start)
    depth, quoted, escaped, comment = 1, None, False, None
    i = pos + 1
    while depth:
        c, n = source[i], source[i:i+2]
        if comment == 'line':
            if c == '\n': comment = None
        elif comment == 'block':
            if n == '*/': comment = None; i += 1
        elif quoted:
            if escaped: escaped = False
            elif c == '\\': escaped = True
            elif c == quoted: quoted = None
        elif n == '//': comment = 'line'; i += 1
        elif n == '/*': comment = 'block'; i += 1
        elif c in ('"', "'"): quoted = c
        elif c == '{': depth += 1
        elif c == '}': depth -= 1
        i += 1
    return source[start:i]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--jdk', type=Path, default=os.environ.get('MARCOMOVIE_JDK', os.environ.get('JAVA_HOME')))
    parser.add_argument('--source', type=Path, default=ROOT/'android/src/main/java/com/pilipala/marcomovie/GoldEngine.java')
    parser.add_argument('--out', type=Path, required=True)
    parser.add_argument('--expect-old-failure', action='store_true')
    args = parser.parse_args()
    if args.jdk is None: parser.error('Existing JDK is required')
    out = args.out.resolve()
    if not out.is_relative_to((ROOT/'android/build').resolve()): raise ValueError('Use an exclusive android/build output')
    out.mkdir(parents=True, exist_ok=False)
    source = args.source.read_text('utf-8')
    constants = []
    for name in ('BLOCKED', 'PAGE_SIZE'):
        marker = source.index(' '+name+' =')
        start = source.rfind('private static final', 0, marker)
        constants.append(source[start:source.index(';', marker)+1])
    normalizers = [method(source, signature) for signature in [
        'private static String text(', 'private static boolean blocked(',
        'private static JSONObject video(', 'private static JSONArray videos(']]
    template = (FIXTURE/'GoldCategoryPagingFixture.java.in').read_text('utf-8')
    suffix = '.exe' if os.name == 'nt' else ''
    javac, java = [args.jdk/'bin'/(name+suffix) for name in ('javac','java')]
    if not javac.is_file() or not java.is_file(): raise FileNotFoundError('Existing JDK not found; no download')
    results = {}
    methods = {'current': method(source, CATEGORY)}
    if not args.expect_old_failure: methods['baseline'] = (FIXTURE/'category-before.java.txt').read_text('utf-8').strip()
    for label, category in methods.items():
        folder = out/label; folder.mkdir()
        harness = folder/'GoldCategoryPagingFixture.java'
        harness.write_text(template.replace('@@CONSTANTS@@','\n'.join(constants))
                           .replace('@@METHODS@@','\n'.join(normalizers+[category])), 'utf-8')
        with (folder/'compile.log').open('wb') as log:
            done = subprocess.run([str(javac),'-encoding','UTF-8','-d',str(folder),
                                   *map(str,sorted((ROOT/'android/tests/lib/aosp-json').rglob('*.java'))), str(harness)],
                                  stdout=log,stderr=subprocess.STDOUT,timeout=60)
        if done.returncode: raise RuntimeError('Actual-method fixture compilation failed: '+str(folder))
        modes = ['server-total','filtered-full','all-filtered','malformed-full','normalized-page'] if label=='baseline' or args.expect_old_failure else [None]
        for mode in modes:
            run = subprocess.run([str(java),'-cp',str(folder),'GoldCategoryPagingFixture', *([mode] if mode else [])],
                                 capture_output=True,timeout=20)
            raw = run.stdout + run.stderr
            (folder/((mode or 'all')+'.log')).write_bytes(raw)
            negative = label=='baseline' or args.expect_old_failure
            valid = (run.returncode!=0 and b'page count survives normalization/filtering' in raw) if negative else (run.returncode==0 and b'ALL PASS GoldCategoryPagingFlowChecks: 60' in raw)
            results[label+':'+str(mode)] = {'expected_failure':negative,'exit_code':run.returncode,'validated':valid}
            if not valid: raise AssertionError('Unexpected fixture result; see '+str(folder))
    result = {'complete':True,'actual_source_sha256':hashlib.sha256(args.source.read_bytes()).hexdigest(),
              'scope':'actual category and text/blocked/video/videos methods; synthetic accountApi response only; no TV evidence',
              'results':results,'downloads':False,'ADB_or_provider_network':False}
    (out/'results.json').write_text(json.dumps(result,ensure_ascii=False,indent=2)+'\n','utf-8')
    print('PASS GoldCategoryPagingFlowChecks; actual-method scenarios and old-source negative controls')


if __name__ == '__main__':
    main()
