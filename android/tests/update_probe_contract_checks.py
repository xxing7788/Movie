"""Synthetic report admission and read-only emulator guard; no ADB/network/signing."""
from pathlib import Path
import copy
import sys
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT/'scripts'))
import run_update_isolation_probe as runner

checks = 0


def check(value):
    global checks
    if not value:
        raise AssertionError('Updater probe contract')
    checks += 1


def rejected(value, edition='tv'):
    try:
        runner.validate_report(value, edition)
    except ValueError:
        check(True)
    else:
        raise AssertionError('Incomplete report accepted')


check(len(runner.EXPECTED_CHECKS) == 18)
check(len(set(runner.EXPECTED_CHECKS)) == 18)
check(sum(name.startswith('completed_') for name in runner.EXPECTED_CHECKS) == 3)
base = dict.fromkeys(runner.EXPECTED_CHECKS, True)
base.update(passed=True, checks=18, edition='tv', test_cache_isolated=True,
            production_update_cache_written=False)
check(runner.validate_report(base, 'tv') == base)
mobile = dict(base, edition='mobile')
check(runner.validate_report(mobile, 'mobile') == mobile)
for name in base:
    value = copy.deepcopy(base)
    value.pop(name)
    rejected(value)
for name in runner.EXPECTED_CHECKS:
    rejected(dict(base, **{name: False}))
for key, value in [('checks', 15), ('checks', 19), ('checks', True), ('passed', 1),
                   ('test_cache_isolated', False), ('production_update_cache_written', True),
                   ('edition', 'mobile'), ('edition', 'unknown')]:
    rejected(dict(base, **{key: value}))
rejected(dict(base, unknown_raw_diagnostic='synthetic only'))
rejected(base, 'unknown')
calls = []
with patch.object(runner, 'adb', lambda *args, **kwargs: (calls.append(args), '0')[1]):
    try:
        runner.main()
    except RuntimeError:
        check(calls == [('shell', 'getprop', 'ro.kernel.qemu')])
    else:
        raise AssertionError('Non-emulator admitted')
source = (ROOT/'android/tests/device/UpdateIsolationProbe.java').read_text('utf-8')
for required in ('ContextWrapper', 'return isolated;', 'movie_owned_updater_',
                 'getCanonicalFile().equals(new File(isolated, "updates").getCanonicalFile())',
                 'movie-owned-fixtures-', '.put("production_update_cache_written", false)'):
    check(required in source)
check('.clear()' not in source)
print('ALL PASS update_probe_contract_checks:', checks, '; synthetic only, no ADB/network/signing')
