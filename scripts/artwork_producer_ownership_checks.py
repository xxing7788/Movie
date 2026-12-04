"""Inspect actual javac lambda capture signatures; offline, no Android/device IO."""
from pathlib import Path
import argparse
import re
import subprocess


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--javap', required=True, type=Path)
    parser.add_argument('--classes', required=True, type=Path)
    args = parser.parse_args()
    checks = 0
    for class_name, expected in [
            ('ImmersivePoster', ['soften', 'applyWideBitmap', 'resolveHdBackdrop',
                                'resolveHdPortraitPoster', 'loadOfficialLandscapeInto',
                                'purgeLegacyMismatchedCacheAsync']),
            ('ArtworkTasks', ['submit']),
            ('LiveController', ['loadCatalog', 'loadSingleCatalog', 'showEpgAndCatchupDialog'])]:
        result = subprocess.run([str(args.javap), '-p', '-classpath', str(args.classes),
                                 'com.pilipala.marcomovie.' + class_name],
                                capture_output=True, text=True, encoding='utf-8', errors='replace', timeout=30)
        if result.returncode:
            raise RuntimeError('Cannot inspect compiled artwork owner: ' + class_name)
        for method in expected:
            candidates = [line.strip() for line in result.stdout.splitlines()
                          if 'lambda$' + method + '$' in line]
            # Consumer delegates are intentionally UI-owned; producers return a
            # result, except the small maintenance task and flight adapter.
            candidates = [line for line in candidates if ' void ' not in line
                          or method == 'purgeLegacyMismatchedCacheAsync'
                          or (method == 'submit' and 'java.util.concurrent.Callable' in line)
                          or (method == 'showEpgAndCatchupDialog' and 'MetadataFlights$Flight' in line)]
            if len(candidates) != 1:
                raise RuntimeError('Unexpected compiled producer count: ' + method)
            signature = candidates[0]
            parameters = signature[signature.index('(') + 1:signature.index(')')]
            if ' static ' not in signature or re.search(
                    r'MainActivity|android\.view\.|android\.widget\.|Callback|Done|Listener|ArtworkTasks', parameters):
                raise RuntimeError('Background producer captures UI/owner: ' + method)
            checks += 1
    snapshot = subprocess.run([str(args.javap), '-p', '-classpath', str(args.classes),
                               'com.pilipala.marcomovie.LiveController$CatalogSnapshot'],
                              capture_output=True, text=True, encoding='utf-8', errors='replace', timeout=30)
    if snapshot.returncode:
        raise RuntimeError('Cannot inspect compiled live snapshot')
    fields = [line for line in snapshot.stdout.splitlines() if line.strip().endswith(';') and '(' not in line]
    if not any('java.lang.ref.WeakReference<' in line for line in fields) or any(
            ('MainActivity' in line and 'java.lang.ref.WeakReference<' not in line)
            or 'android.view.' in line or 'android.widget.' in line for line in fields):
        raise RuntimeError('Live snapshot must not retain a strong Activity/view field')
    checks += 1
    # Account producer admission must not capture the surrounding dialog listener.
    alist = subprocess.run([str(args.javap), '-p', '-classpath', str(args.classes),
                            'com.pilipala.marcomovie.AlistAccounts'],
                           capture_output=True, text=True, encoding='utf-8', errors='replace', timeout=30)
    # javap prints the nested result's qualified type, not its simple source name.
    producers = [line for line in alist.stdout.splitlines() if 'lambda$openEditor$' in line and '$MountResult ' in line]
    if alist.returncode or len(producers) != 1 or ' static ' not in producers[0] or 'MainActivity' in producers[0]:
        raise RuntimeError('AList account producer must capture candidate inputs only')
    checks += 1
    tickets = sorted((args.classes/'com/pilipala/emby').glob('AccountTask$Attempt*.class'))
    if len(tickets) != 4: raise RuntimeError('Missing account ticket/producer/deadline/delivery classes')
    for class_file in tickets:
        name='com.pilipala.emby.'+class_file.stem
        info=subprocess.run([str(args.javap), '-p', '-classpath', str(args.classes), name],
                            capture_output=True, text=True, encoding='utf-8', errors='replace', timeout=30)
        if info.returncode: raise RuntimeError('Cannot inspect account producer '+name)
        fields=[line for line in info.stdout.splitlines() if line.strip().endswith(';') and '(' not in line]
        if any(re.search(r'android\.(app|view|widget)\.|AccountTask\$(Callback|Guard)|AccountTask<',line)
               for line in fields if 'WeakReference<' not in line):
            raise RuntimeError('Account background ticket retains UI callback/owner '+name)
        checks += 1
    emby_inputs = subprocess.run([str(args.javap), '-p', '-classpath', str(args.classes),
                                 'com.pilipala.emby.EmbyAccounts'],
                                capture_output=True, text=True, encoding='utf-8', errors='replace', timeout=30)
    if emby_inputs.returncode or not any('static ' in line and ' loginWork(java.lang.String, java.lang.String, java.lang.String, java.lang.String)' in line for line in emby_inputs.stdout.splitlines()):
        raise RuntimeError('Emby producer factory must be static and accept credential strings only')
    checks += 1
    callable_count = 0
    for class_file in sorted((args.classes/'com/pilipala/emby').glob('EmbyAccounts$*.class')):
        info=subprocess.run([str(args.javap), '-p', '-classpath', str(args.classes),
                             'com.pilipala.emby.'+class_file.stem],
                            capture_output=True, text=True, encoding='utf-8', errors='replace', timeout=30)
        if info.returncode: raise RuntimeError('Cannot inspect Emby input producer')
        if 'implements java.util.concurrent.Callable<' not in info.stdout: continue
        callable_count += 1
        fields=[line for line in info.stdout.splitlines() if line.strip().endswith(';') and '(' not in line]
        if any('java.lang.String ' not in line for line in fields):
            raise RuntimeError('Emby credential producer must not capture dialog/listener/Activity')
    if callable_count != 1: raise RuntimeError('Missing unique Emby credential producer')
    checks += 1
    print('ALL PASS ArtworkProducerOwnershipChecks:', checks,
          '; actual compiled HD/live/account producer and snapshot signatures, not a whole-heap retention proof')


if __name__ == '__main__':
    main()
