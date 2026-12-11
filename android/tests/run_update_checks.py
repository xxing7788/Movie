"""Offline maintained updater checks using pinned AOSP JSON sources, never downloads."""
from pathlib import Path
import argparse
import os
import subprocess

root = Path(__file__).resolve().parents[2]
parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument('--jdk', type=Path)
parser.add_argument('--baseline-policy', type=Path)
args = parser.parse_args()
if not args.baseline_policy:
    subprocess.run([__import__('sys').executable, '-X', 'utf8', str(root/'android/tests/maintained_brand_checks.py')], check=True)
    subprocess.run([__import__('sys').executable, '-X', 'utf8', str(root/'android/tests/update_probe_contract_checks.py')], check=True)
jdk = args.jdk or Path(os.environ.get('MARCOMOVIE_JDK', os.environ.get('JAVA_HOME', 'missing-jdk')))
suffix = '.exe' if os.name == 'nt' else ''
out = root / 'android/build' / ('update-checks-before' if args.baseline_policy else 'update-checks')
out.mkdir(parents=True, exist_ok=True)
policy = root / 'android/src/main/java/com/pilipala/marcomovie/UpdatePolicy.java'
if args.baseline_policy:
    policy = out / 'before/UpdatePolicy.java'
    policy.parent.mkdir(parents=True, exist_ok=True)
    policy.write_bytes(args.baseline_policy.read_bytes())
sources = [policy, root/'android/src/main/java/com/pilipala/marcomovie/TvLayoutPolicy.java', root/'android/tests/UpdateLayoutChecks.java']
subprocess.run([str(jdk/('bin/javac'+suffix)), '-encoding', 'UTF-8', '-d', str(out), *map(str, sources)], check=True)
subprocess.run([str(jdk/('bin/java'+suffix)), '-cp', str(out), 'com.pilipala.marcomovie.UpdateLayoutChecks'], check=True)
json_sources = sorted((root/'android/tests/lib/aosp-json').rglob('*.java'))
sources = json_sources + [root/'android/src/main/java/com/pilipala/marcomovie'/name for name in ('UpdateRelease.java', 'ReleaseNotesFormatter.java')] + [root/'android/tests/UpdateEditionChecks.java']
subprocess.run([str(jdk/('bin/javac'+suffix)), '-encoding', 'UTF-8', '-source', '8', '-target', '8', '-Xlint:-options', '-cp', str(out), '-d', str(out), *map(str, sources)], check=True)
subprocess.run([str(jdk/('bin/java'+suffix)), '-cp', str(out), 'com.pilipala.marcomovie.UpdateEditionChecks'], check=True)
if not args.baseline_policy:
    subprocess.run([str(jdk/('bin/javac'+suffix)), '-encoding', 'UTF-8', '-source', '8', '-target', '8',
                    '-Xlint:-options', '-cp', str(out), '-d', str(out),
                    str(root/'android/tests/UpdateChannelChecks.java')], check=True)
    subprocess.run([str(jdk/('bin/java'+suffix)), '-cp', str(out),
                    'com.pilipala.marcomovie.UpdateChannelChecks'], check=True)
    subprocess.run([str(jdk/('bin/javac'+suffix)), '-encoding', 'UTF-8', '-source', '8', '-target', '8',
                    '-Xlint:-options', '-cp', str(out), '-d', str(out),
                    str(root/'android/src/main/java/com/pilipala/marcomovie/GithubUpdateTransport.java'),
                    str(root/'android/tests/GithubUpdateTransportChecks.java')], check=True)
    subprocess.run([str(jdk/('bin/java'+suffix)), '-cp', str(out),
                    'com.pilipala.marcomovie.GithubUpdateTransportChecks'], check=True)
