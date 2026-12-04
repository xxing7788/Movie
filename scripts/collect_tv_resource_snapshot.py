"""Opt-in read-only TV main-process sampling. Never installs, launches, mutes or plays anything."""
from pathlib import Path
import argparse
import datetime
import json
import re
import subprocess
import time

PACKAGE = 'com.pilipala.marcomovie'
SUMMARY_LABELS = {'java_heap': 'Java Heap', 'native_heap': 'Native Heap',
                  'code': 'Code', 'stack': 'Stack', 'graphics': 'Graphics',
                  'private_other': 'Private Other', 'system': 'System'}
MEMORY_METRICS = tuple(name+'_pss_kib' for name in SUMMARY_LABELS) + (
    'total_pss_kib', 'total_rss_kib', 'total_swap_kib', 'total_swap_pss_kib',
    *(name+'_rss_kib' for name in ('java_heap', 'native_heap', 'code', 'stack', 'graphics')),
    'summary_sum_kib', 'summary_minus_total_kib')


def unique_integer(pattern, raw):
    values = re.findall(pattern, raw, re.M)
    return int(values[0]) if len(values) == 1 else None


def memory_values(raw):
    raw = raw.replace('\r\n', '\n').replace('\r', '\n')
    # App Summary's "Pss" column is Android's attribution, NOT the detailed
    # table's per-category PSS: e.g. Native Heap is nativePrivateDirty. Keep
    # legacy *_pss_kib keys for consumers, explicitly document their semantics.
    # Never assign TOTAL minus a few known fields to a guessed heap/cache.
    result = {name: None for name in MEMORY_METRICS}
    for name, label in SUMMARY_LABELS.items():
        pattern = r'^[ \t]*'+re.escape(label)+r':[ \t]*(-?\d+)(?:[ \t]+-?\d+)?[ \t]*$'
        result[name+'_pss_kib'] = unique_integer(pattern, raw)
        if name not in ('private_other', 'system'):
            pattern = r'^[ \t]*'+re.escape(label)+r':[ \t]*-?\d+[ \t]+(-?\d+)[ \t]*$'
            result[name+'_rss_kib'] = unique_integer(pattern, raw)
    for name, label in (('total_pss_kib', 'TOTAL PSS'), ('total_rss_kib', 'TOTAL RSS'),
                        ('total_swap_kib', 'TOTAL SWAP (KB)'), ('total_swap_pss_kib', 'TOTAL SWAP PSS')):
        result[name] = unique_integer(r'\b'+re.escape(label)+r':[ \t]*(\d+)(?=[ \t]|$)', raw)
    if 'TOTAL PSS:' not in raw and result['total_pss_kib'] is None:
        # Old Android: detailed TOTAL row (no colon), or summary TOTAL:.
        pattern = r'^[ \t]*TOTAL:[ \t]*(\d+)(?=[ \t]|$)'
        result['total_pss_kib'] = unique_integer(pattern, raw)
        if not re.search(r'^[ \t]*TOTAL:', raw, re.M):
            result['total_pss_kib'] = unique_integer(r'^[ \t]*TOTAL[ \t]+(\d+)(?=[ \t]|$)', raw)
    values = [result[name+'_pss_kib'] for name in SUMMARY_LABELS]
    if all(value is not None for value in values):
        result['summary_sum_kib'] = sum(values)
        if result['total_pss_kib'] is not None:
            result['summary_minus_total_kib'] = sum(values)-result['total_pss_kib']
    # Numeric tokens only, with allowlisted labels; never persist raw dumpsys
    # (which can include paths, URLs or application data). Column layouts vary
    # by Android version, so do not relabel these tokens as universal columns.
    rows = {}
    labels = ('Native Heap', 'Dalvik Heap', 'Dalvik Other', 'Stack', 'Ashmem',
              'Gfx dev', 'Other dev', '.so mmap', '.jar mmap', '.apk mmap',
              '.ttf mmap', '.dex mmap', '.oat mmap', '.art mmap', 'Other mmap',
              'EGL mtrack', 'GL mtrack', 'Other mtrack', 'Unknown', 'TOTAL')
    for label in labels:
        matches = re.findall(r'^[ \t]*'+re.escape(label)+r'[ \t]+((?:-?\d+|N/A)(?:[ \t]+(?:-?\d+|N/A))+)[ \t]*$', raw, re.M)
        if len(matches) == 1:
            rows[label] = [None if token == 'N/A' else int(token) for token in matches[0].split()]
    result['memory_table_numeric_rows'] = rows
    return result


def validate_sampling(samples, interval):
    if not 1 <= samples <= 120 or not 1 <= interval <= 30:
        raise ValueError('Sampling must be bounded: 1..120 samples, 1..30 second interval')


def collect(adb, samples, interval, device, clock=time.monotonic, sleep=time.sleep):
    """Read-only collection with per-row PID revalidation. A restart cannot lend
    old memory/new counters to one misleading sample. Unknown is never zero."""
    validate_sampling(samples, interval)

    def pid():
        value = adb('shell', 'pidof', PACKAGE)
        ids = value.stdout.decode('utf-8', errors='replace').split()
        if value.returncode or len(ids) != 1 or not ids[0].isascii() or not ids[0].isdigit() or int(ids[0]) < 1:
            raise RuntimeError('Main process is absent/ambiguous; it will not be launched automatically')
        return ids[0]

    def count(directory):
        value = adb('shell', 'ls', '-1', directory)
        if value.returncode:
            return None
        names = value.stdout.decode('utf-8', errors='replace').split()
        if any(not name.isascii() or not name.isdigit() for name in names):
            return None
        return len(names)

    state = adb('get-state')
    if state.returncode or state.stdout.strip() != b'device':
        raise RuntimeError('Specified TV is not connected; no scan or automatic connect attempted')
    owner = pid()
    records = []
    changed = False
    stop_reason = None
    start = clock()
    for index in range(samples):
        try:
            if pid() != owner:
                changed = True
                stop_reason = 'main_process_changed'
                break
        except RuntimeError:
            changed = True
            stop_reason = 'main_process_disappeared_or_ambiguous'
            break
        memory = adb('shell', 'dumpsys', 'meminfo', owner)
        row = {'elapsed_ms':round((clock()-start)*1000),
               **memory_values(memory.stdout.decode('utf-8', errors='replace') if memory.returncode == 0 else ''),
               'threads':count('/proc/'+owner+'/task'),
               'file_descriptors':count('/proc/'+owner+'/fd')}
        try:
            same = pid() == owner
        except RuntimeError:
            same = False
        if not same:
            changed = True
            stop_reason = 'main_process_changed_during_row'
            break  # Discard the mixed-identity row, not just mark a footnote.
        records.append(row)
        if index+1 < samples:
            sleep(interval)
    complete = not changed and len(records) == samples
    metric_names = MEMORY_METRICS + ('threads', 'file_descriptors')
    observed = {name:sum(row[name] is not None for row in records) for name in metric_names}
    return {'device':device, 'sampled_utc':datetime.datetime.now(datetime.timezone.utc).isoformat(),
            'scope':'main process only, including its in-process allocations; excludes other processes and system-wide totals',
            'memory_schema_version':2,
            'memory_semantics':{'legacy_component_pss_keys':'Android App Summary Pss-column attribution; not detailed-table per-category PSS',
                                'system_pss_kib':'main-process proportional shared memory remainder, not whole-system memory',
                                'rss':'resident memory, not additive with PSS',
                                'swap':'total_swap and total_swap_pss are distinct and never substituted',
                                'table_rows':'allowlisted numeric tokens in device column order; not decoded as universal columns',
                                'summary_minus_total':'consistency diagnostic only; null if any component is unknown; never attributed to a guessed cause'},
            'pid':owner, 'samples_requested':samples, 'complete':complete,
            'completion_scope':'requested rows with stable main PID before/after each row, not all metrics or performance acceptance',
            'process_identity_scope':'PID only, not /proc start time; extremely fast PID reuse is not detected',
            'metric_observation_counts':observed,
            'process_changed':changed, 'stop_reason':stop_reason, 'samples':records,
            'unknown_metrics_are_null':True, 'private_urls_or_credentials_exported':False,
            'installed_launched_played_or_audio_changed':False}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--adb', type=Path, required=True)
    parser.add_argument('--device', required=True, help='Only this exact ip:port is queried; no discovery/connect')
    parser.add_argument('--confirm-tv-available', action='store_true')
    parser.add_argument('--samples', type=int, default=10)
    parser.add_argument('--interval', type=float, default=2)
    parser.add_argument('--out', type=Path, required=True)
    args = parser.parse_args()
    if not args.confirm_tv_available:
        parser.error('Confirm a suitable sampling window before any TV command')
    if not re.fullmatch(r'[A-Za-z0-9.\[\]:_-]+', args.device) or ':' not in args.device:
        parser.error('An explicit device address with port is required')
    try:
        validate_sampling(args.samples, args.interval)
    except ValueError as invalid:
        parser.error(str(invalid))
    if args.out.exists():
        parser.error('Existing evidence is never overwritten; choose a new output file')

    def adb(*command):
        return subprocess.run([str(args.adb), '-s', args.device, *command],
                              capture_output=True, timeout=15)

    report = collect(adb, args.samples, args.interval, args.device)
    args.out.parent.mkdir(parents=True, exist_ok=True)
    with args.out.open('x', encoding='utf-8') as stream:
        stream.write(json.dumps(report, ensure_ascii=False, indent=2)+'\n')
    print('Resource samples saved; no playback or settings commands issued.')
    return 0 if report['complete'] else 1


if __name__ == '__main__': raise SystemExit(main())
