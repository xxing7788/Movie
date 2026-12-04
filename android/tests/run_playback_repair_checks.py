"""Offline-only regression suite; requires existing SDK/dependencies (never downloads)."""
from pathlib import Path
import os, subprocess
ROOT = Path(__file__).resolve().parents[2]
JDK = Path(os.environ['MARCOMOVIE_JDK']) / 'bin'
SUFFIX = '.exe' if os.name == 'nt' else ''
BUILD = ROOT / 'android/build/playback-repair-check'
BUILD.mkdir(parents=True, exist_ok=True)
BASE = ROOT / 'android/build/hq-upgrade-check'
DEPS = [ROOT/'android/tests/lib/aosp-json-local.jar', *sorted((ROOT/'android/build/aar').glob('*/classes.jar')), *sorted((ROOT/'tools/java-dependencies').glob('*.jar')), ROOT/'tools/android-35/android.jar']
CP = os.pathsep.join(map(str,[BASE/'shim-classes', BASE/'classes', *DEPS]))
if not (BASE/'classes/com/pilipala/marcomovie/MoviePlayer.class').is_file():
    raise RuntimeError('Run run_hq_upgrade_checks.py to compile the current production sources first')
subprocess.run([str(JDK/('javac'+SUFFIX)), '-encoding','UTF-8','-cp',CP,'-d',str(BUILD),str(ROOT/'android/src/main/java/com/pilipala/marcomovie/PlaybackHealth.java'), str(ROOT/'android/tests/PlaybackRepairChecks.java')],check=True)
subprocess.run([str(JDK/('java'+SUFFIX)),'-cp',os.pathsep.join([str(BUILD),CP]),'com.pilipala.marcomovie.PlaybackRepairChecks'],check=True)

# Replace only Android scheduling and the JNI boundary, not the production adapter.
FAKES=ROOT/'android/tests/fixtures/playback-repair'
NATIVE=BUILD/'native-boundary'; NATIVE.mkdir(exist_ok=True)
subprocess.run([str(JDK/('javac'+SUFFIX)), '-encoding','UTF-8','-cp',CP,'-d',str(NATIVE),*map(str,[f for f in FAKES.rglob('*.java') if 'http-shims' not in f.parts]),str(ROOT/'android/src/main/java/com/pilipala/marcomovie/TvBoxPlayer.java')],check=True)
subprocess.run([str(JDK/('java'+SUFFIX)),'-cp',os.pathsep.join([str(NATIVE),CP]),'com.pilipala.marcomovie.TvBoxLifecycleChecks'],check=True)
