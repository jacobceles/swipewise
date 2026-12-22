#!/usr/bin/env python3
"""One NEW owned AVD: real GMS -> normal default dwell -> muted/no-post and post.

No arbitrary serial, saved manifest, existing AVD or injected receiver lane.
Private evidence stays outside the checkout; --output is a sanitized CI summary.
"""

import argparse
import base64
import hashlib
import json
import math
import os
import re
import shutil
import subprocess
import sys
import time
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
import play_gpx_route as player  # noqa: E402
from geofence_qualification.build_fixture import build_fixture  # noqa: E402
from geofence_qualification.build_observer import ROOT, build, sha, source_identity  # noqa: E402
from geofence_qualification import owned_avd  # noqa: E402
from geofence_qualification.owned_avd import InfrastructureError, boot_markers, new_owned_avd  # noqa: E402
from geofence_qualification import probe_device as probe  # noqa: E402

PACKAGE = 'com.appsoflife.swipewise.dev'
FENCE = 'm_qualification-restaurant-v1'
LAT, LON = probe.LAT, probe.LON
# Each constant names the app source it mirrors. tool/geofence_qualification/test_contract.py reads those
# files and fails when one drifts, so a rule change in the app cannot silently break this oracle.
DWELL_SECONDS = 10  # lib/api/settings_repository.dart defaultDwellSeconds['Dining']
GAS_DWELL_SECONDS = 10  # lib/api/settings_repository.dart defaultDwellSeconds['Gas']
MIN_RECHECK_BUDGET_SECONDS = 30  # DwellAlarms.kt MIN_RECHECK_BUDGET_SECONDS
RECHECK_BUDGET_SECONDS = 10  # DwellCheckReceiver.kt SPARSE_RECHECK_SECONDS (an ordinary restaurant)
LATE_ALARM_SLACK_SECONDS = 120  # DwellAlarms.kt LATE_ALARM_SLACK_SECONDS
OVERDUE_GRACE_SECONDS = 30  # DwellAlarms.kt OVERDUE_GRACE_NANOS
# DwellAlarms.kt deadlineSeconds: dwell + max(dwell, MIN_RECHECK_BUDGET_SECONDS, recheck budget) + slack
ATTEMPT_LIFE_SECONDS = (DWELL_SECONDS + max(DWELL_SECONDS, MIN_RECHECK_BUDGET_SECONDS, RECHECK_BUDGET_SECONDS)
                        + LATE_ALARM_SLACK_SECONDS)
FIX_BUDGET_SECONDS = 8  # ArrivalPolicy.kt FIX_BUDGET_MS
CURRENT_PRIORITY = 100  # FreshLocationAcquisition.kt CurrentLocationRequest, PRIORITY_HIGH_ACCURACY
CURRENT_BUDGET_MS = 2500  # FreshLocationAcquisition.kt CURRENT_BUDGET_MS
CURRENT_MAX_AGE_MS = 120_000  # ArrivalPolicy.kt MAX_IN_FENCE_FIX_AGE_MS (sparse first check, DwellCheckReceiver.kt)
UPDATES_PRIORITY = 100  # FreshLocationAcquisition.kt startUpdates, PRIORITY_HIGH_ACCURACY
# Oracle rules that are not app constants: a fix must be this fresh, this accurate, this slow, this close.
MAX_SAMPLE_AGE_NS = CURRENT_MAX_AGE_MS * 1_000_000
MAX_SAMPLE_ACCURACY_M = 50
MAX_SPEED_MPS = 2
FENCE_RADIUS_M = 100
WINDOW_NS = (ATTEMPT_LIFE_SECONDS + OVERDUE_GRACE_SECONDS + FIX_BUDGET_SECONDS + 5) * 1_000_000_000


class SmokeFailure(RuntimeError):
    """A failed oracle check. `detail` holds fixed field names only, never values."""

    def __init__(self, code, detail=None):
        super().__init__(code)
        self.detail = detail


def require(value, code):
    if not value:
        raise SmokeFailure(code)


def read_native(owner):
    text = owner.run_adb(['shell', f"run-as {PACKAGE} sh -c 'if [ -f files/qualification.jsonl ]; "
                         "then cat files/qualification.jsonl; fi'"])
    events = probe.trace_events(text, owner.run_id)
    (owner.evidence / 'native-observations.jsonl').write_text(text + '\n')
    require(not any(e['stage'] in ('fixture_error', 'native_error', 'instrumentation_timeout') for e in events),
            'FIXTURE_OR_NATIVE_FAILURE')
    return events


def wait_native(owner, predicate, timeout, stage):
    """Waits for a native event. The code names the stage that timed out (a fixed word)."""
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        try:
            events = read_native(owner)
        except json.JSONDecodeError:
            time.sleep(0.2)
            continue
        if predicate(events):
            return events
        time.sleep(1)
    raise InfrastructureError(f'NATIVE_STAGE_TIMEOUT_{stage}')


def command_fixture(owner, seq, action):
    data = base64.b64encode(json.dumps({'run_id': owner.run_id, 'seq': seq, 'action': action}).encode()).decode()
    # Fixed file names + base64 alphabet; atomic rename avoids partially read JSON.
    script = (f'echo {data} | base64 -d > files/qualification-command.tmp && '
              'mv files/qualification-command.tmp files/qualification-command.json')
    owner.run_adb(['shell', f"run-as {PACKAGE} sh -c '{script}'"])


def install(owner, apk, package, role, tries):
    # Streamed: --no-streaming hit a NullPointerException on API 36 (run 50967921616). The large
    # fixture's stream broke its pipe once (run 50966396986), so a failed install is retried.
    # Every try is appended to `tries` with a fixed reason (run 50969695682 kept only the last).
    for attempt in range(3):
        if attempt:
            time.sleep(20)
        started = time.monotonic()
        try:
            result = owner.run_adb(['install', '--no-incremental', '-t', str(apk)], timeout=180)
        except InfrastructureError as exc:  # a fixed code; name which of the three APKs failed
            tries.append({'role': role, 'attempt': attempt + 1, 'ok': False,
                          'reason': str(exc).rsplit(':', 1)[-1], 'seconds': round(time.monotonic() - started)})
            failure = InfrastructureError(str(exc).replace(':install:', f':install_{role}:', 1))
        except subprocess.TimeoutExpired:
            tries.append({'role': role, 'attempt': attempt + 1, 'ok': False, 'reason': 'timed_out',
                          'seconds': round(time.monotonic() - started)})
            raise
        else:
            tries.append({'role': role, 'attempt': attempt + 1, 'ok': True, 'reason': None,
                          'seconds': round(time.monotonic() - started)})
            break
    else:
        raise failure
    require('Success' in result.splitlines(), 'APK_INSTALL_UNCONFIRMED')
    path = owner.run_adb(['shell', 'pm', 'path', package])
    require(re.fullmatch(r'package:/data/app/[^\s]+/base\.apk', path), 'INSTALLED_PATH_UNAVAILABLE')
    digest = owner.run_adb(['shell', 'sha256sum', path.removeprefix('package:')]).split()[0]
    require(digest == sha(apk), 'INSTALLED_APK_HASH_MISMATCH')
    return digest


def number(text):
    if not re.fullmatch(r'\d+', text):
        raise ValueError('not a count')
    return int(text)


def data_free_mb(text):
    # `df -k /data` in 1 KiB blocks. The Available figure is the number just before Use%, so
    # the row is read whatever columns come before it (run 50976737380 did not parse).
    match = re.search(r'(\d+)\s+\d+%\s+/data\b', text)
    if not match:
        raise ValueError('no /data row')
    return int(match[1]) // 1024


def load_1m(text):
    value = float(text.split()[0])
    if not math.isfinite(value) or value < 0:
        raise ValueError('not a load')
    return round(value, 2)


def safely(read):
    """A failed read is 'unavailable', never a healthy value. Any failure ends up here as a
    fixed word, so it cannot hide the run's own failure, which stays in `reasons`."""
    try:
        return read()
    except Exception:  # noqa: BLE001 - every failed read is reported the same way
        return 'unavailable'


def health_snapshot(owner):
    """Numbers and fixed words about the device and this runner's disk. The pid is kept only
    in the private result (see public_diagnostics); the summary carries whether it changed."""
    def adb(args, parse):
        return safely(lambda: parse(owner.run_adb(args, timeout=30)))
    return {'system_server_pid': adb(['shell', 'pidof', 'system_server'], number),
            'system_server_start_count': adb(['shell', 'getprop', 'sys.system_server.start_count'],
                                             lambda text: number(text) if text else 'absent'),
            'data_free_mb': adb(['shell', 'df', '-k', '/data'], data_free_mb),
            'load_1m': adb(['shell', 'cat', '/proc/loadavg'], load_1m),
            'runner_free_gb': safely(lambda: round(shutil.disk_usage(owner.evidence).free / 1e9, 1))}


def settings_value(text):
    if text not in ('0', '1', 'null'):
        raise ValueError('not a settings value')
    return text


def settings_probe(owner):
    """Whether root, the setup flags and the GMS partner provider answer, read just before the
    partner-settings writes. Booleans and fixed words only; a failed read is 'unavailable'."""
    def adb(args, parse):
        return safely(lambda: parse(owner.run_adb(args, timeout=30)))
    return {'su_root': adb(['shell', 'su', '0', 'id', '-u'], lambda text: text == '0'),
            'user_setup_complete': adb(['shell', 'settings', 'get', 'secure', 'user_setup_complete'], settings_value),
            'device_provisioned': adb(['shell', 'settings', 'get', 'global', 'device_provisioned'], settings_value),
            'partner_query': adb(owned_avd.PARTNER_QUERY, lambda text: True)}


def system_server_changed(ready, final):
    if not isinstance(ready, dict) or not isinstance(final, dict):
        return 'not_started'
    before, after = ready['system_server_pid'], final['system_server_pid']
    if 'unavailable' in (before, after):
        return 'unavailable'
    return before != after


DROPBOX_TAGS = ('system_server_watchdog', 'system_server_crash', 'system_server_native_crash',
                'system_server_anr', 'SYSTEM_TOMBSTONE')
# Runs on the device and prints one "tag count" line per tag, or DROPBOX_UNAVAILABLE. Each count
# is taken inside a substitution: grep -c exits 1 for a true zero, which must still read 0. A failed
# dumpsys, or one that exits 0 without a dropbox dump (a missing service prints only to stderr),
# must read unavailable: a real dump starts with "Drop box contents: N entries". Entry lines look
# like "<date> <tag> (text, N bytes)".
DROPBOX_SCRIPT = (r"""f="${OS_SMOKE_DEVICE_TMP:-/data/local/tmp}/os-smoke-dropbox.txt"
trap 'rm -f "$f"' EXIT
rm -f "$f"
dumpsys dropbox > "$f" 2>/dev/null || { echo DROPBOX_UNAVAILABLE; exit 0; }
grep -q '^Drop box contents: ' "$f" || { echo DROPBOX_UNAVAILABLE; exit 0; }
for t in """ + ' '.join(DROPBOX_TAGS) + r"""; do echo "$t $(grep -c " $t (" "$f")"; done""")


def dropbox_counts(text):
    if text.strip() == 'DROPBOX_UNAVAILABLE':
        return {tag: 'unavailable' for tag in DROPBOX_TAGS}
    counts = {}
    for line in text.splitlines():
        tag, _, count = line.partition(' ')
        if tag in DROPBOX_TAGS and count.isdigit():
            counts[tag] = int(count)
    return {tag: counts.get(tag, 'unavailable') for tag in DROPBOX_TAGS}


PROCESS_NAMES = ('system_server', 'surfaceflinger', 'zygote64', 'com.google.android.gms')
# Device side: counts tombstone thread headers ("... >>> /path/name <<<") per allowlisted name, and
# all headers. Only these fixed names leave the device; the rest is 'other' (headers minus the
# allowlisted counts). Same header rule as DROPBOX_SCRIPT, and an empty dump is still a real zero.
# Kiwix commit 730a4f0f: RegionSamplingThread aborts on GoldfishMapper::readFromHost, which logs
# hasReadColorBufferDma. The region count is the thread-header line of that thread (names are at most
# 15 characters, so "RegionSampling" is whole); the dma count is any line with that fixed string.
# Only numbers leave the device.
# The dump goes to a file, not through a shell variable or a printf argument: mksh runs printf as an external
# program here, and one exec argument is capped at 128 KB, so a larger dump lost its header (runs 50990639374,
# 50992874933 read TOMBSTONE_NO_HEADER; run 50995859664 read an 849 KB dump from the file).
# -t 90 keeps dumpsys's own service timeout above its 10 s default; a dump that still times out is named
# TOMBSTONE_DUMP_TIMEOUT. The file is removed on every exit path.
TOMBSTONE_CODES = ('TOMBSTONE_NO_DUMP', 'TOMBSTONE_NO_HEADER', 'TOMBSTONE_DUMP_TIMEOUT')
TOMBSTONE_SCRIPT = (r"""f="${OS_SMOKE_DEVICE_TMP:-/data/local/tmp}/os-smoke-tombstone.txt"
trap 'rm -f "$f"' EXIT
rm -f "$f"
dumpsys -t 90 dropbox --print SYSTEM_TOMBSTONE > "$f" 2>/dev/null || { echo TOMBSTONE_NO_DUMP; exit 0; }
grep -q -F 'DUMP TIMEOUT' "$f" && { echo TOMBSTONE_DUMP_TIMEOUT; exit 0; }
grep -q '^Drop box contents: ' "$f" || { echo TOMBSTONE_NO_HEADER; exit 0; }
echo "kb $(( $(wc -c < "$f") / 1024 ))"
for p in """ + ' '.join(PROCESS_NAMES) + r"""; do echo "proc $p $(grep -c ">>> \([^ ]*/\)*$p <<<" "$f")"; done
echo "headers $(grep -c '>>> ' "$f")"
echo "region $(grep -c -F 'name: RegionSampling  >>> ' "$f")"
echo "gpu_dma $(grep -c -F 'hasReadColorBufferDma' "$f")"
""")


def tombstone_markers(text):
    """Counts of RegionSampling thread headers and hasReadColorBufferDma lines, or 'unavailable'."""
    values = {}
    for line in text.splitlines():
        parts = line.split()
        if len(parts) == 2 and parts[0] in ('region', 'gpu_dma', 'kb') and parts[1].isdigit():
            values[parts[0]] = int(parts[1])
    return {'region_sampling': values.get('region', 'unavailable'),
            'has_read_color_buffer_dma': values.get('gpu_dma', 'unavailable'),
            'dump_kb': values.get('kb', 'unavailable')}


def process_counts(text):
    names = (*PROCESS_NAMES, 'other')
    if text.strip() in TOMBSTONE_CODES:
        return {name: 'unavailable' for name in names}
    counts, headers = {}, None
    for line in text.splitlines():
        parts = line.split()
        if len(parts) == 3 and parts[0] == 'proc' and parts[1] in PROCESS_NAMES and parts[2].isdigit():
            counts[parts[1]] = int(parts[2])
        elif len(parts) == 2 and parts[0] == 'headers' and parts[1].isdigit():
            headers = int(parts[1])
    result = {name: counts.get(name, 'unavailable') for name in PROCESS_NAMES}
    listed = sum(counts.get(name, 0) for name in PROCESS_NAMES)
    complete = headers is not None and len(counts) == len(PROCESS_NAMES)
    result['other'] = headers - listed if complete and headers >= listed else 'unavailable'
    return result


def restart_causes(owner, first_surfaceflinger_pid):
    """What restarted system_server: dropbox crash/watchdog entries, and whether surfaceflinger's
    pid changed since the first booted poll. A failed read is 'unavailable', never 0 or False."""
    try:
        entries = dropbox_counts(owner.run_adb(['shell', DROPBOX_SCRIPT], timeout=60))
    except Exception:  # noqa: BLE001 - any failed read is reported the same way
        entries = {tag: 'unavailable' for tag in DROPBOX_TAGS}
    state, processes, markers = tombstone_read(owner)
    final = owner.surfaceflinger_pid()
    changed = ('unavailable' if first_surfaceflinger_pid is None or final is None
               else first_surfaceflinger_pid != final)
    return {'dropbox_entries': entries, 'tombstone_read': state, 'tombstone_threads': processes,
            'tombstone_markers': markers, 'surfaceflinger_pid_changed': changed}


def tombstone_read(owner):
    """(read state, process counts, marker counts) for the SYSTEM_TOMBSTONE dump. The state is 'ok',
    a fixed TOMBSTONE_* code from the device, or the exception's type name. Never its text."""
    try:
        text = owner.run_adb(['shell', TOMBSTONE_SCRIPT], timeout=120)
    except Exception as exc:  # noqa: BLE001 - reported by its type name only
        text, state = '', type(exc).__name__
    else:
        has_counts = any(line.startswith('headers ') for line in text.splitlines())
        state = (text.strip() if text.strip() in TOMBSTONE_CODES
                 else 'ok' if has_counts else 'NO_COUNTS')
    return state, process_counts(text), tombstone_markers(text)


RESTARTED_CODE = 'SYSTEM_SERVER_RESTARTED_DURING_RUN'
UNKNOWN_CODE = 'SYSTEM_SERVER_CONTINUITY_UNKNOWN'


def continuity_code(owner):
    """None while system_server kept its settled start count and pid; else a fixed code. A change beats an
    unreadable value, and an unreadable value is never taken as unchanged."""
    settled_count = owner.settle.get('system_server_start_count_settled') if owner.settle else None
    try:
        count = owner.start_count()
        pid = owner.raw_identity_read(['shell', 'pidof', 'system_server'])
    except (InfrastructureError, OSError, subprocess.SubprocessError):
        count, pid = None, None
    counts_known = isinstance(count, int) and isinstance(settled_count, int)
    pid_known = bool(pid) and pid.isdigit() and bool(owner.settled_pid)
    if (counts_known and count != settled_count) or (pid_known and pid != owner.settled_pid):
        return RESTARTED_CODE
    return None if counts_known and pid_known else UNKNOWN_CODE


def mark_pass(owner, result):
    """Sets PASS only when system_server kept its settled start count and pid through the scenarios."""
    code = continuity_code(owner)
    if code:
        raise InfrastructureError(code)
    result.update(status='PASS', reasons=[], scope='debug-fixture-real-GMS-static-console-smoke')


def add_continuity_reason(owner, result):
    """After a failure: keeps the original reason and adds the restart code after it. A run that
    never settled has no settled pid, so there is nothing to compare."""
    if owner.settled_pid is None:
        return
    code = continuity_code(owner)
    if code:
        result['reasons'].append(code)


def apk_megabytes(apks):
    def megabytes(path):
        try:
            return round(os.path.getsize(path) / 1e6, 1)
        except OSError:
            return 'unavailable'
    return {name: megabytes(path) for name, path in apks.items()}


def public_diagnostics(diagnostics):
    def public(snapshot):
        return {k: v for k, v in snapshot.items() if k != 'system_server_pid'} if isinstance(snapshot, dict) else snapshot
    return {**diagnostics, 'ready': public(diagnostics['ready']), 'final': public(diagnostics['final'])}


def static(owner, name, lat, lon, duration):
    duration = max(4, math.ceil(duration / 4) * 4)
    path = owner.evidence / f'{name}.gpx'
    require(not path.exists(), 'ROUTE_ALREADY_EXISTS')
    # Static coordinate stimulus, not walking or a claim about real sensor AR.
    # W3 is the sole parser, motion formatter, scheduler and guarded sender.
    import datetime
    start = datetime.datetime(2020, 1, 1, tzinfo=datetime.timezone.utc)
    points = ''.join(f'<trkpt lat="{lat}" lon="{lon}"><time>'
                     f'{(start + datetime.timedelta(seconds=t)).isoformat()}</time></trkpt>'
                     for t in range(0, duration + 1, 4))
    path.write_text(f'<gpx><trk><trkseg>{points}</trkseg></trk></gpx>')
    replay = player.parse_gpx(path)
    at = time.monotonic_ns()
    player.replay_route(replay, owner.serial, 'fix', sender=owner.send_location)
    record = {'file': path.name, 'sha256': sha(path), 'points_sent': len(replay),
              'duration_s': duration, 'host_start_ns': at, 'host_end_ns': time.monotonic_ns(),
              'nominal_speed_mps': 0.0, 'commanded_accuracy_m': None, 'completed': True}
    require(record['host_end_ns'] - at >= duration * 1_000_000_000, 'INCOMPLETE_REPLAY')
    (owner.evidence / f'{name}-replay.json').write_text(json.dumps(record, indent=2) + '\n')
    return record


def capture_state(owner, label):
    # Only this synthetic AVD. Raw dumps are private and never CI uploads.
    for kind in ('location', 'activity broadcasts', 'alarm'):
        try:
            output = owner.run_adb(['shell', 'dumpsys', *kind.split()], timeout=30)
            (owner.evidence / f'{label}-{kind.replace(" ", "-")}.txt').write_text(output + '\n')
        except Exception as e:
            (owner.evidence / f'{label}-{kind.replace(" ", "-")}.txt').write_text(f'DUMP_FAILED: {e}\n')
    try:
        output = owner.run_adb(['logcat', '-d', '-t', '2000'], timeout=30)
        (owner.evidence / f'{label}-logcat.txt').write_text(output + '\n')
    except Exception as e:
        (owner.evidence / f'{label}-logcat.txt').write_text(f'LOGCAT_FAILED: {e}\n')


def arms(events, since):
    return [e for e in events if e['stage'] == 'attempts' and e['elapsed_ns'] > since and
            FENCE in e['data'] and e['data'][FENCE]['phase'] == 'ARMED']


def real_enter(events, since):
    return [e for e in events if e['stage'] == 'qualification' and e['elapsed_ns'] > since and
            e['data']['stage'] == 'ENTER' and e['data']['fence'] == FENCE and
            since < e['data']['observed_elapsed_ns'] <= e['elapsed_ns']]


def fence_distance_m(lat, lon):
    return math.hypot(math.radians(lat - LAT) * 6371000,
                      math.radians(lon - LON) * 6371000 * math.cos(math.radians(LAT)))


def qualifies(fix, entry_receipt_ns):
    """The app's acceptance rules for a verification fix (FreshLocationAcquisition.kt, ArrivalPolicy.kt).
    The fix must be sampled strictly after this attempt's entry receipt. Older or null samples never qualify."""
    try:
        speed = fix['speed_mps']
        return (fix.get('available') is True and fix['provider'] == 'fused' and fix['is_mock'] is False and
                fix['elapsed_realtime_ns'] > entry_receipt_ns and
                0 <= fix['observed_elapsed_ns'] - fix['elapsed_realtime_ns'] <= MAX_SAMPLE_AGE_NS and
                0 < fix['accuracy_m'] <= MAX_SAMPLE_ACCURACY_M and
                (speed is None or 0 <= speed <= MAX_SPEED_MPS) and
                fence_distance_m(fix['lat'], fix['lon']) <= FENCE_RADIUS_M)
    except (KeyError, TypeError):
        return False


def episode(native, listener, since, baseline_seq, end_seq, muted):
    """Raw, ordered, run-bound collector evidence; no missing-stage no-post pass."""
    require(native and listener, 'EMPTY_OBSERVATIONS')
    items = [e for e in native if e['elapsed_ns'] > since]
    seed = [e for e in items if e['stage'] == 'seed_readback']
    require(len(seed) == 1, 'SEED_READBACK_MISSING_OR_DUPLICATED')
    data = seed[0]['data']
    expected = {'action': 'seed-muted' if muted else 'unmute-register',
                'wallet_count': 2, 'dwell_seconds': DWELL_SECONDS, 'gas_dwell_seconds': GAS_DWELL_SECONDS,
                'card_name': 'Qualification Dining',
                'rate': 3.0, 'currency': 'USD', 'muted': muted,
                'cache_current_complete': True, 'remote_search_calls': 0,
                'remote_catalog_disabled': True}
    # Field names only, sorted, never values: the summary may say which field differs, not what it held.
    mismatch = [k for k in expected if data.get(k) != expected[k]]
    if set(data) - set(expected):
        mismatch.append('UNEXPECTED_FIELDS')
    if mismatch:
        raise SmokeFailure('NORMAL_RANKING_OR_SEED', sorted(mismatch))
    payloads = [e for e in items if e['stage'] == 'ranking_payload']
    require(len(payloads) == 1 and len(payloads[0]['data']['zones']) == 1, 'RANKING_PAYLOAD')
    zone = payloads[0]['data']['zones'][0]
    require(zone['geofence_id'] == FENCE and zone['dwell_seconds'] == DWELL_SECONDS and
            zone['lat'] == LAT and zone['lng'] == LON and zone['radius_m'] == 100 and
            len(zone['options']) == 1 and zone['options'][0]['best_card_name'] == 'Qualification Dining' and
            zone['options'][0]['best_rate'] == 3 and zone['options'][0]['best_currency'] == 'USD' and
            zone['options'][0].get('muted', False) is muted, 'NORMAL_MANAGER_PAYLOAD')
    results = [e for e in items if e['stage'] == 'register_result']
    require(len(results) == 1 and results[0]['data']['count'] == 1,
            'ACTUAL_GMS_TASK_COMPLETION')
    armed = arms(items, since)
    require(len(armed) == 1, 'NO_UNIQUE_REAL_ENTER_ARM')
    arm = armed[0]
    attempt = arm['data'][FENCE]
    require(type(attempt['token']) is int and -(1 << 63) <= attempt['token'] < (1 << 63) and
            attempt['token'] != 0, 'SIGNED_ATTEMPT_TOKEN')
    require(type(attempt.get('entryReceiptNanos')) is int, 'ENTRY_RECEIPT_MISSING')
    require(attempt['scheduledDueElapsedNanos'] - attempt['createdAtElapsedNanos'] == DWELL_SECONDS * 1_000_000_000 and
            attempt['deadlineElapsedNanos'] - attempt['createdAtElapsedNanos'] == ATTEMPT_LIFE_SECONDS * 1_000_000_000 and
            attempt['accountEpoch'] == payloads[0]['data']['account_epoch'] and
            attempt['metadataGeneration'] >= 1 and attempt['bootCount'] >= 0,
            'NORMAL_DWELL_OR_ATTEMPT_IDENTITY')
    requests = [e for e in items if e['stage'] == 'verification_request']
    require(len(requests) == 1, 'DEFAULT_VERIFICATION_MISSING_OR_RECHECK')
    req = requests[0]

    def fetching(data):
        mine = data.get('attempts', {}).get(FENCE, {})
        return mine.get('token') == attempt['token'] and mine.get('phase') == 'FETCHING_INITIAL'

    # Second source: the app's high-accuracy updates after a current-location result that is too old.
    updates = [e for e in items if e['stage'] == 'verification_updates_request']
    require(len(updates) <= 1 and all(u['data'].get('priority') == UPDATES_PRIORITY and fetching(u['data'])
                                      for u in updates), 'VERIFICATION_UPDATES_REQUEST')
    require(req['data'].get('delegate') == 'DefaultLocationProvider' and
            req['data'].get('priority') == CURRENT_PRIORITY and
            req['data'].get('duration_ms') == CURRENT_BUDGET_MS and
            req['data'].get('max_age_ms') == CURRENT_MAX_AGE_MS and fetching(req['data']),
            'DEFAULT_CURRENT_VERIFIER')
    # The first sample that meets every rule: this attempt, fetching, before the decision. Others may come first.
    decided = [e['seq'] for e in items if e['stage'] == 'qualification' and e['data']['stage'] == 'DECISION']
    samples = [e for e in items if e['stage'] == 'verification_sample' and fetching(e['data']) and
               (not decided or e['seq'] < min(decided))]
    qualifying = [e for e in samples if qualifies(e['data'].get('sample') or {}, attempt['entryReceiptNanos'])]
    require(qualifying, 'NO_QUALIFYING_VERIFICATION_SAMPLE')
    verification = qualifying[0]
    fix = verification['data']['sample']
    require(req['elapsed_ns'] >= attempt['scheduledDueElapsedNanos'] - 1_000_000_000,
            'PREMATURE_OR_OUTSIDE_VERIFICATION')
    outcome = 'MUTED' if muted else 'POSTED'
    observations = [e for e in items if e['stage'] == 'qualification']
    require(all(since < e['data']['observed_elapsed_ns'] <= e['elapsed_ns'] for e in observations
                if e['data']['stage'] in ('REGISTERED', 'ENTER')), 'STALE_OR_FUTURE_SOURCE_EVENT')
    observations = [e['data'] for e in observations]
    registrations = [e for e in observations if e['stage'] == 'REGISTERED']
    enters = [e for e in observations if e['stage'] == 'ENTER']
    decisions = [e for e in observations if e['stage'] == 'DECISION']
    outcomes = [e for e in observations if e['stage'] == 'OUTCOME']
    require(len(registrations) == 1 and registrations[0]['fence'] == FENCE and
            registrations[0]['token'] is None and
            registrations[0]['observed_elapsed_ns'] <= results[0]['elapsed_ns'], 'ACTUAL_GMS_TASK_COMPLETION')
    require(len(enters) == 1 and enters[0]['fence'] == FENCE and
            enters[0]['token'] is None and
            enters[0]['observed_elapsed_ns'] <= attempt['createdAtElapsedNanos'], 'REAL_ENTER_COUNT')
    require(len(decisions) == 1 and decisions[0]['fence'] == FENCE and
            decisions[0]['token'] == attempt['token'] and decisions[0]['verdict'] == 'VERIFIED' and
            decisions[0]['outcome'] == 'POSTED' and
            decisions[0]['observed_elapsed_ns'] >= verification['elapsed_ns'], 'VERIFIED_DECISION_MISSING')
    require(len(outcomes) == 1 and outcomes[0]['fence'] == FENCE and
            outcomes[0]['token'] == attempt['token'] and outcomes[0]['outcome'] == outcome and
            decisions[0]['observed_elapsed_ns'] <= outcomes[0]['observed_elapsed_ns'],
            'TERMINAL_OUTCOME_MISMATCH')
    poster = [e for e in items if e['stage'] == 'poster_call']
    returned = [e for e in items if e['stage'] == 'poster_result']
    require(len(poster) == len(returned) == (0 if muted else 1), 'NATIVE_POSTER_COUNT')
    if not muted:
        require(poster[0]['data']['approximate'] is False and
                poster[0]['data']['fence'] == FENCE and
                poster[0]['data']['attempts'][FENCE]['token'] == attempt['token'] and
                returned[0]['data']['submitted'] is True, 'ACTUAL_NATIVE_SUBMISSION')
    require(seed[0]['seq'] < payloads[0]['seq'] < results[0]['seq'] < arm['seq'] < req['seq'] < verification['seq'],
            'CAUSAL_STAGE_ORDER')
    require(sum(e['stage'] == 'listener_connected' for e in listener) == 1 and
            not any(e['stage'] == 'listener_disconnected' for e in listener), 'LISTENER_GAP')
    baseline = listener[baseline_seq]
    end = listener[end_seq]
    require(baseline['stage'] == end['stage'] == 'listener_snapshot' and
            baseline['data'] == {'connected': True, 'active': []} and
            baseline['elapsed_ns'] < seed[0]['elapsed_ns'] and
            end['data']['connected'] is True and
            end['elapsed_ns'] >= attempt['createdAtElapsedNanos'] + WINDOW_NS,
            'BASELINE_OR_COMPLETE_WINDOW')
    require(any(e['stage'] == 'heartbeat' and 0 <= end['elapsed_ns'] - e['elapsed_ns'] <= 12_000_000_000
                for e in items), 'NATIVE_OBSERVER_GAP_AT_END')
    observed = [e for e in listener[baseline_seq + 1:end_seq] if e['stage'] in ('listener_post', 'listener_remove')]
    require(len(observed) == (0 if muted else 1), 'ANDROID_NOTIFICATION_EVENT_COUNT')
    if not muted:
        post = observed[0]
        item = post['data'].get('notification', {})
        require(post['stage'] == 'listener_post' and post['data']['change'] == 'post' and
                {k: item.get(k) for k in ('package', 'channel', 'tag', 'id', 'title', 'text', 'big_text')} ==
                {'package': PACKAGE, 'channel': 'swipewise_dwell', 'tag': 'swipewise.arrival', 'id': 0,
                 'title': "You're near Qualification Restaurant", 'text': 'Use Qualification Dining for 3%',
                 'big_text': 'Use Qualification Dining for 3%'} and
                len(end['data']['active']) == 1 and
                end['data']['active'][0]['key'] == item['key'], 'CORRECT_ANDROID_NOTIFICATION')
    else:
        require(end['data']['active'] == [], 'NEGATIVE_ACTIVE_NOTIFICATION')
        before = [e for e in items if e['stage'] == 'muted_cooldown_before']
        after = [e for e in items if e['stage'] == 'muted_cooldown_after']
        require(len(before) == len(after) == 1 and before[0]['data'] == after[0]['data'] == {'timestamp': None},
                'MUTED_COOLDOWN_CHANGED')
    require(any(e['stage'] == 'attempts' and e['data'] == {} and
                e['elapsed_ns'] > verification['elapsed_ns'] for e in items), 'ATTEMPT_NOT_CLEARED')
    return {'status': 'PASS', 'terminal': outcome, 'native_poster_calls': len(poster),
            'android_post_callbacks': len(observed), 'observation_after_arm_ms':
            (end['elapsed_ns'] - attempt['createdAtElapsedNanos']) // 1_000_000,
            'verification_fix_age_ms': (fix['observed_elapsed_ns'] - fix['elapsed_realtime_ns']) // 1_000_000,
            'verification_source': verification['data'].get('source')}


def snapshot(owner):
    before = probe.read_events(owner)
    count = sum(e['stage'] == 'listener_snapshot' for e in before)
    probe.start_activity(owner, 'snapshot')
    events = probe.wait_events(owner, lambda es: sum(e['stage'] == 'listener_snapshot' for e in es) > count, 15)
    snapshots = [e for e in events if e['stage'] == 'listener_snapshot']
    require(snapshots, 'SNAPSHOT_UNAVAILABLE')
    return events, snapshots[-1]['seq']


def run(owner, fixture_apk, instrumentation_apk, observer_apk, result):
    owner.start()
    diagnostics = result['install_diagnostics']
    diagnostics['ready'] = health_snapshot(owner)
    diagnostics['apk_mb'] = apk_megabytes({'observer': observer_apk, 'fixture': fixture_apk,
                                           'instrumentation': instrumentation_apk})
    result['environment'] = {'image': owner.image, 'abi': owner.abi,
                             'image_properties_sha256': sha(owned_avd.image_directory(owner.sdk, owner.image) / 'source.properties'),
                             'fingerprint': owner.run_adb(['shell', 'getprop', 'ro.build.fingerprint']),
                             'adb_sha256': sha(owner.adb)}
    result['environment']['gms_version'] = probe.gms_version(owner)
    result['installed_readback'] = {
        'observer': install(owner, observer_apk, probe.PACKAGE, 'observer', diagnostics['tries']),
        'fixture': install(owner, fixture_apk, PACKAGE, 'fixture', diagnostics['tries']),
        'instrumentation': install(owner, instrumentation_apk, PACKAGE + '.test', 'instrumentation',
                                   diagnostics['tries'])}
    for package in (probe.PACKAGE, PACKAGE):
        for permission in ('ACCESS_COARSE_LOCATION', 'ACCESS_FINE_LOCATION', 'ACCESS_BACKGROUND_LOCATION'):
            owner.run_adb(['shell', 'pm', 'grant', package, 'android.permission.' + permission])
    owner.run_adb(['shell', 'pm', 'grant', PACKAGE, 'android.permission.POST_NOTIFICATIONS'])
    owner.run_adb(['shell', 'appops', 'set', PACKAGE, 'SCHEDULE_EXACT_ALARM', 'allow'])
    owner.run_adb(['shell', 'cmd', 'location', 'set-location-enabled', 'true'])
    require(owner.run_adb(['shell', 'cmd', 'location', 'is-location-enabled']) == 'true', 'LOCATION_DISABLED')
    diagnostics['settings_probe'] = settings_probe(owner)
    owner.run_adb(['shell', 'settings', 'put', 'secure', 'location_mode', '3'])
    owner.run_adb(['shell', 'su', '0', 'content', 'insert', '--uri', 'content://com.google.settings/partner',
                   '--bind', 'name:s:network_location_opt_in', '--bind', 'value:s:1'])
    owner.run_adb(['shell', 'su', '0', 'content', 'insert', '--uri', 'content://com.google.settings/partner',
                   '--bind', 'name:s:use_location_for_services', '--bind', 'value:s:1'])
    probe.start_activity(owner, 'init')
    owner.run_adb(['shell', 'cmd', 'notification', 'allow_listener', f'{probe.PACKAGE}/.ArrivalListener'])
    events = probe.wait_events(owner, lambda es: probe.has(es, 'listener_connected'), 20)
    require(probe.has(events, 'listener_connected'), 'LISTENER_NOT_CONNECTED')
    probe.start_activity(owner, 'observe')
    result['routes'] = [static(owner, 'outside-preflight', LAT - 0.003, LON, 4)]
    events = probe.wait_events(owner, lambda es: probe.has(es, 'location_observers_stopped'), 25)
    for stage in ('gps_sample', 'flp_sample'):
        require(probe.observed_fix(events, stage, LAT - 0.003, LON), f'MISSING_{stage.upper()}')
    settings_events = [e for e in events if e['stage'] == 'location_settings_status']
    require(settings_events and settings_events[0]['data'].get('status_code') == 0,
            'GMS_LOCATION_SETTINGS_UNSATISFIED')
    owner.run_adb(['shell', 'am', 'instrument', '-e', 'run_id', owner.run_id,
                   f'{PACKAGE}.test/com.appsoflife.swipewise.GeofenceSmokeInstrumentation'])
    native = wait_native(owner, lambda es: probe.has(es, 'fixture_ready'), 45, 'FIXTURE_READY')
    started = next(e['data'] for e in native if e['stage'] == 'instrumentation_started')
    require(started == {'exact_alarm_capable': True, 'firebase_initialized': False}, 'FIXTURE_PREREQUISITES')
    for index, (action, muted) in enumerate((('seed-muted', True), ('unmute-register', False))):
        if index:
            result['routes'].append(static(owner, 'outside-positive', LAT - 0.003, LON, 12))
        listener, baseline_seq = snapshot(owner)
        since = native[-1]['elapsed_ns']
        command_fixture(owner, index, action)
        native = wait_native(owner, lambda es: sum(e['stage'] == 'command_done' for e in es) > index, 60,
                             'COMMAND_DONE')
        result['routes'].append(static(owner, f'{action}-unassisted', LAT, LON, 120))
        native = read_native(owner)
        if not real_enter(native, since):
            capture_state(owner, f'{action}-no-enter-unassisted')
            if not result.get('companion_high_accuracy_demand'):
                probe.start_activity(owner, 'supply')
                result['companion_high_accuracy_demand'] = True
            result['routes'].append(static(owner, f'{action}-companion-demand', LAT, LON, 120))
            native = read_native(owner)
        armed = arms(native, since)
        if not real_enter(native, since):
            capture_state(owner, f'{action}-no-enter-with-demand')
            raise InfrastructureError('REAL_GMS_ADD_SUCCEEDED_BUT_NO_ENTER_WITHIN_BOUNDED_STIMULI')
        require(armed, 'REAL_ENTER_DID_NOT_ARM')
        arm = armed[0]['data'][FENCE]
        now = native[-1]['elapsed_ns']
        remaining = (arm['createdAtElapsedNanos'] + WINDOW_NS - now) / 1e9 + 5
        if remaining > 0:
            result['routes'].append(static(owner, f'{action}-complete-window', LAT, LON, remaining))
        native = read_native(owner)
        listener, end_seq = snapshot(owner)
        result['muted_no_post' if muted else 'precise_post'] = episode(
            native, listener, since, baseline_seq, end_seq, muted)
        print(f'{action}: PASS', flush=True)
    command_fixture(owner, 2, 'stop')
    wait_native(owner, lambda es: probe.has(es, 'instrumentation_finished'), 15, 'INSTRUMENTATION_FINISHED')
    if result.get('companion_high_accuracy_demand'):
        probe.start_activity(owner, 'stop-supply')
        probe.wait_events(owner, lambda es: probe.has(es, 'companion_demand_stopped'), 15)
    mark_pass(owner, result)


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--output', type=Path, required=True, help='NEW sanitized summary file; parent must exist')
    args = parser.parse_args(argv)
    if args.output.exists() or not args.output.parent.is_dir():
        parser.error('output must be a new file in an existing directory')
    owner = new_owned_avd()
    print(f'Private run evidence: {owner.evidence}', flush=True)
    result = {'schema_version': 1, 'status': 'INFRASTRUCTURE-BLOCKED', 'scope': 'debug-fixture-real-GMS-smoke',
              'shipping_artifact': False, 'input_source': 'emulator-console-gps', 'run_id': owner.run_id,
              'emulator_gpu_mode': owned_avd.GPU_MODE,
              'started_at_unix_ms': time.time_ns() // 1_000_000, 'reasons': [],
              'install_diagnostics': {'apk_mb': 'not_started', 'tries': [], 'ready': 'not_started',
                                      'final': 'not_started', 'system_server_pid_changed': 'not_started',
                                      'settings_probe': 'not_started', 'settle': 'not_started',
                                      'restart_causes': 'not_started'}}
    try:
        fixture, instrumentation, result['fixture_build'] = build_fixture(owner.evidence / 'fixture-build')
        observer, result['observer_build'] = build(owner.evidence / 'observer-build')
        result['source'] = {k: v for k, v in source_identity().items() if k != 'files'}
        result['classifier_sha256'] = hashlib.sha256(b''.join((ROOT / p).read_bytes() for p in
            ('assets/vocab/brands.json', 'assets/vocab/categories.json'))).hexdigest()
        result['seed_source_sha256'] = sha(ROOT / 'integration_test/geofence_fixture.dart')
        run(owner, fixture, instrumentation, observer, result)
        require({k: v for k, v in source_identity().items() if k != 'files'} == result['source'],
                'SOURCE_CHANGED_DURING_DEVICE_OBSERVATION')
    except KeyboardInterrupt:
        result['reasons'] = ['CANCELLED']
    except (InfrastructureError, SmokeFailure, RuntimeError, OSError, ValueError, subprocess.SubprocessError) as exc:
        result['status'] = 'FAIL' if isinstance(exc, SmokeFailure) else 'INFRASTRUCTURE-BLOCKED'
        result['reasons'] = [str(exc) if isinstance(exc, RuntimeError) else type(exc).__name__]
        if getattr(exc, 'detail', None) is not None:
            result['seed_mismatch'] = exc.detail
    finally:
        if owner.process and owner.transport_id and result['status'] != 'PASS':
            add_continuity_reason(owner, result)
        if owner.process and owner.process.poll() is None and owner.transport_id:
            for capture_fn in (lambda: capture_state(owner, 'final'),
                               lambda: read_native(owner),
                               lambda: probe.read_events(owner)):
                try:
                    capture_fn()
                except Exception:
                    result['failure_capture'] = 'PARTIAL'
        diagnostics = result['install_diagnostics']
        if owner.process:
            diagnostics['final'] = health_snapshot(owner)
        diagnostics['system_server_pid_changed'] = system_server_changed(diagnostics['ready'], diagnostics['final'])
        diagnostics['settle'] = owner.settle or 'not_started'
        diagnostics['restart_causes'] = (restart_causes(owner, owner.first_surfaceflinger_pid)
                                         if owner.process else 'not_started')
        try:
            owner.close()
            result['cleanup'] = 'OWNED_PROCESS_STOPPED_AVD_RETAINED' if owner.process else 'NO_AVD_STARTED'
        except (InfrastructureError, OSError, subprocess.SubprocessError):
            result.update(status='INFRASTRUCTURE-BLOCKED', cleanup='REFUSED_OR_INCOMPLETE')
        if owner.process:
            result['boot_markers'] = boot_markers(owner.log_path)
        result['finished_at_unix_ms'] = time.time_ns() // 1_000_000
        result['evidence_sha256'] = {p.name: sha(p) for p in owner.evidence.iterdir() if p.is_file()}
        (owner.evidence / 'result.json').write_text(json.dumps(result, sort_keys=True, indent=2) + '\n')
        # Raw logs, commands, paths, signing key and notification/location content
        # never leave private evidence. CI gets only binding digests and outcome codes.
        public = {k: v for k, v in result.items()
                  if k not in ('fixture_build', 'observer_build', 'routes', 'install_diagnostics')}
        public['install_diagnostics'] = public_diagnostics(result['install_diagnostics'])
        public['artifact_bindings'] = result.get('fixture_build', {}).get('artifacts', {})
        public['configuration_bindings'] = {'fixture': result.get('fixture_build', {}).get('config_sha256'),
                                            'observer': result.get('observer_build', {}).get('config_sha256')}
        public['observer_binding'] = {k: result.get('observer_build', {}).get(k) for k in
                                      ('artifact_sha256', 'signing_cert_sha256')}
        public['route_bindings'] = [{k: route[k] for k in ('sha256', 'points_sent', 'duration_s', 'completed')}
                                    for route in result.get('routes', [])]
        with args.output.open('x') as output:
            json.dump(public, output, sort_keys=True, indent=2)
            output.write('\n')
    print(f"{result['status']}: {', '.join(result['reasons'])}", flush=True)
    return {'PASS': 0, 'FAIL': 1, 'INFRASTRUCTURE-BLOCKED': 2}[result['status']]


if __name__ == '__main__':
    sys.exit(main())
