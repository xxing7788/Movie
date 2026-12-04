"""Run edition/update checks only on a disposable Android emulator."""
import json
import os
from pathlib import Path
import re
import subprocess

OUT = Path(__file__).resolve().parents[1] / 'android/build/update-isolation'
ADB = os.environ.get('ADB', 'adb')

# Includes the three idle()/worker-completion checks, not just 15 feature checks.
EXPECTED_CHECKS = (
    'installed_edition_matches', 'same_edition_same_signer_apk_accepted',
    'opposite_edition_apk_rejected_with_matching_hash', 'missing_apk_rejected',
    'unknown_apk_rejected', 'wrong-signer_apk_rejected', 'opposite_feed_rejected',
    'opposite_cached_offer_discarded', 'completed_2', 'valid_own_feed_offers_own_release',
    'edition_feed_order', 'actual_release_tag_retained', 'completed_3',
    'all_foreign_feeds_never_offer_install', 'completed_4', 'downloaded_own_apk_ready',
    'download_retry_stays_on_own_release', 'downloaded_apk_exact_hash',
)


def validate_report(report, edition):
    fields = set(EXPECTED_CHECKS) | {'passed', 'checks', 'edition',
                                   'test_cache_isolated', 'production_update_cache_written'}
    if (edition not in ('tv', 'mobile') or not isinstance(report, dict)
            or set(report) != fields or report.get('passed') is not True
            or type(report.get('checks')) is not int or report['checks'] != len(EXPECTED_CHECKS)
            or report.get('edition') != edition or report.get('test_cache_isolated') is not True
            or report.get('production_update_cache_written') is not False
            or any(report.get(name) is not True for name in EXPECTED_CHECKS)):
        raise ValueError('Incomplete or mismatched isolated updater report')
    return report


def adb(*args, check=True):
    return subprocess.run([ADB, *args], capture_output=True, text=True, encoding='utf-8', errors='replace', check=check, timeout=180).stdout


def main():
    if adb('shell', 'getprop', 'ro.kernel.qemu').strip() != '1':
        raise RuntimeError('Only disposable emulators may run this installation test')
    (OUT / 'device.txt').write_text(adb('shell', 'getprop'), encoding='utf-8')
    reports = {}
    for edition in ('mobile', 'tv'):
        adb('uninstall', 'com.pilipala.marcomovie.test', check=False)
        adb('uninstall', 'com.pilipala.marcomovie', check=False)
        adb('install', '--no-incremental', str(OUT / (edition + '.apk')))
        adb('install', '--no-incremental', str(OUT / 'probe.apk'))
        raw = adb('shell', 'am', 'instrument', '-w', '-e', 'edition', edition,
                  'com.pilipala.marcomovie.test/com.pilipala.marcomovie.UpdateIsolationProbe')
        (OUT / (edition + '.log')).write_text(raw, encoding='utf-8')
        match = re.search(r'INSTRUMENTATION_STATUS: result=(\{[^\r\n]+\})', raw)
        if not match: raise RuntimeError('Missing instrumentation report: ' + edition)
        report = json.loads(match[1]); reports[edition] = report
        (OUT / 'results.json').write_text(json.dumps(reports, indent=2) + '\n', encoding='utf-8')
        validate_report(report, edition)
    print(json.dumps(reports, indent=2))


if __name__ == '__main__': main()
