"""Offline oracle controls; these are never reported as Android execution."""

import copy
import hashlib
import json
import shutil
import subprocess
import sys
import tempfile
import types
import unittest
from pathlib import Path
from unittest import mock

from geofence_qualification import os_smoke as smoke
from geofence_qualification import owned_avd


def example(muted):
    dwell = smoke.DWELL_SECONDS
    created = 100_000_000_000
    due = created + dwell * 1_000_000_000
    arm = {'token': -42, 'phase': 'ARMED', 'accountEpoch': 1, 'metadataGeneration': 1,
           'bootCount': 1, 'createdAtElapsedNanos': created, 'scheduledDueElapsedNanos': due,
           'deadlineElapsedNanos': created + smoke.ATTEMPT_LIFE_SECONDS * 1_000_000_000,
           'entryReceiptNanos': created - 1}
    fetching = dict(arm, phase='FETCHING_INITIAL')
    seed = {'action': 'seed-muted' if muted else 'unmute-register', 'wallet_count': 2,
            'dwell_seconds': dwell, 'gas_dwell_seconds': 10, 'card_name': 'Qualification Dining', 'rate': 3.0,
            'currency': 'USD', 'muted': muted, 'cache_current_complete': True,
            'remote_search_calls': 0, 'remote_catalog_disabled': True}
    zone = {'geofence_id': smoke.FENCE, 'dwell_seconds': dwell, 'lat': smoke.LAT,
            'lng': smoke.LON, 'radius_m': 100, 'options': [{'best_card_name': 'Qualification Dining',
            'best_rate': 3, 'best_currency': 'USD', 'muted': muted}]}
    fix = {'available': True, 'provider': 'fused', 'is_mock': False, 'lat': smoke.LAT,
           'lon': smoke.LON, 'accuracy_m': 5, 'speed_mps': 0,
           'elapsed_realtime_ns': due, 'observed_elapsed_ns': due}
    pairs = [
        ('seed_readback', seed, 2_000_000_000),
        ('ranking_payload', {'account_epoch': 1, 'zones': [zone]}, 3_000_000_000),
        ('register_result', {'count': 1}, 4_000_000_000),
        ('qualification', {'stage': 'REGISTERED', 'fence': smoke.FENCE, 'token': None,
                           'verdict': None, 'outcome': None, 'observed_elapsed_ns': 3_500_000_000}, 4_100_000_000),
        ('qualification', {'stage': 'ENTER', 'fence': smoke.FENCE, 'token': None,
                           'verdict': None, 'outcome': None, 'observed_elapsed_ns': created - 1}, created - 1),
        ('attempts', {smoke.FENCE: arm}, created),
        ('verification_request', {'delegate': 'DefaultLocationProvider', 'priority': smoke.CURRENT_PRIORITY,
                                 'duration_ms': smoke.CURRENT_BUDGET_MS, 'max_age_ms': smoke.CURRENT_MAX_AGE_MS,
                                 'attempts': {smoke.FENCE: fetching}}, due),
        ('verification_sample', {'sample': fix, 'attempts': {smoke.FENCE: fetching}, 'source': 'CURRENT'}, due + 1),
    ]
    if not muted:
        pairs += [('poster_call', {'approximate': False, 'fence': smoke.FENCE,
                                  'attempts': {smoke.FENCE: arm}}, due + 2),
                  ('poster_result', {'submitted': True}, due + 3)]
    outcome = 'MUTED' if muted else 'POSTED'
    end = created + smoke.WINDOW_NS + 5_000_000_000
    pairs += [('qualification', {'stage': 'DECISION', 'fence': smoke.FENCE, 'token': -42,
                                  'verdict': 'VERIFIED', 'outcome': 'POSTED',
                                  'observed_elapsed_ns': due + 1}, due + 4),
              ('qualification', {'stage': 'OUTCOME', 'fence': smoke.FENCE, 'token': -42,
                                  'verdict': None, 'outcome': outcome,
                                  'observed_elapsed_ns': due + 2}, due + 5),
              ('attempts', {}, due + 6), ('heartbeat', {}, end - 1)]
    if muted:
        pairs += [('muted_cooldown_before', {'timestamp': None}, 2_500_000_000),
                  ('muted_cooldown_after', {'timestamp': None}, due + 6)]
    native = [{'seq': i, 'stage': stage, 'data': data, 'elapsed_ns': at}
              for i, (stage, data, at) in enumerate(pairs)]
    item = {'package': smoke.PACKAGE, 'channel': 'swipewise_dwell', 'tag': 'swipewise.arrival',
            'id': 0, 'title': "You're near Qualification Restaurant", 'text': 'Use Qualification Dining for 3%',
            'big_text': 'Use Qualification Dining for 3%', 'key': 'synthetic-key'}
    listener = [
        {'seq': 0, 'stage': 'listener_connected', 'data': {'active': []}, 'elapsed_ns': 1},
        {'seq': 1, 'stage': 'listener_snapshot', 'data': {'connected': True, 'active': []}, 'elapsed_ns': 1_000_000_000},
    ]
    if not muted:
        listener.append({'seq': 2, 'stage': 'listener_post', 'data': {'change': 'post', 'notification': item},
                         'elapsed_ns': due + 2})
    listener.append({'seq': len(listener), 'stage': 'listener_snapshot',
                     'data': {'connected': True, 'active': [] if muted else [item]}, 'elapsed_ns': end})
    return native, listener



class InstallTests(unittest.TestCase):
    def test_a_failed_install_names_which_apk(self):
        # Run 50964494533: one of three installs failed with exit 1; the label must say which.
        owner = mock.Mock()
        owner.run_adb.side_effect = owned_avd.InfrastructureError('COMMAND_FAILED_OR_UNAVAILABLE:install:exit_1')
        with mock.patch.object(smoke.time, 'sleep'), self.assertRaises(owned_avd.InfrastructureError) as raised:
            smoke.install(owner, Path('/nowhere/x.apk'), smoke.PACKAGE, 'fixture', [])
        self.assertEqual('COMMAND_FAILED_OR_UNAVAILABLE:install_fixture:exit_1', str(raised.exception))
        # Streamed installs: --no-streaming hit a NullPointerException on API 36 (run 50967921616).
        args, kwargs = owner.run_adb.call_args
        self.assertEqual(['install', '--no-incremental', '-t', '/nowhere/x.apk'], args[0])
        self.assertEqual(180, kwargs['timeout'])
        self.assertEqual(3, owner.run_adb.call_count)

    def test_a_dropped_install_stream_is_retried(self):
        # Run 50966396986: the large fixture APK's streamed install broke its pipe once.
        with tempfile.TemporaryDirectory() as root:
            apk = Path(root) / 'x.apk'
            apk.write_bytes(b'apk')
            owner = mock.Mock()
            owner.run_adb.side_effect = [
                owned_avd.InfrastructureError('COMMAND_FAILED_OR_UNAVAILABLE:install:broken_pipe'), 'Success',
                'package:/data/app/~~a/x-b/base.apk', smoke.sha(apk) + '  /data/app/~~a/x-b/base.apk']
            with mock.patch.object(smoke.time, 'sleep') as sleep:
                self.assertEqual(smoke.sha(apk), smoke.install(owner, apk, smoke.PACKAGE, 'fixture', []))
            self.assertEqual(1, sleep.call_count)

    def test_every_install_try_is_recorded_with_a_fixed_reason(self):
        # Run 50969695682: only the last try's reason survived. Each try is now recorded.
        with tempfile.TemporaryDirectory() as root:
            apk = Path(root) / 'x.apk'
            apk.write_bytes(b'apk')
            owner = mock.Mock()
            owner.run_adb.side_effect = [
                owned_avd.InfrastructureError('COMMAND_FAILED_OR_UNAVAILABLE:install:broken_pipe'),
                owned_avd.InfrastructureError(
                    'COMMAND_FAILED_OR_UNAVAILABLE:install:INSTALL_FAILED_INSUFFICIENT_STORAGE'),
                'Success', 'package:/data/app/~~a/x-b/base.apk',
                smoke.sha(apk) + '  /data/app/~~a/x-b/base.apk']
            tries = []
            with mock.patch.object(smoke.time, 'sleep'):
                smoke.install(owner, apk, smoke.PACKAGE, 'fixture', tries)
        self.assertEqual([1, 2, 3], [t['attempt'] for t in tries])
        self.assertEqual([False, False, True], [t['ok'] for t in tries])
        self.assertEqual(['broken_pipe', 'INSTALL_FAILED_INSUFFICIENT_STORAGE', None],
                         [t['reason'] for t in tries])
        self.assertTrue(all(t['role'] == 'fixture' and type(t['seconds']) is int for t in tries))

    def test_a_timed_out_install_try_is_recorded_and_still_raised(self):
        owner = mock.Mock()
        owner.run_adb.side_effect = subprocess.TimeoutExpired('adb', 180)
        tries = []
        with mock.patch.object(smoke.time, 'sleep'), self.assertRaises(subprocess.TimeoutExpired):
            smoke.install(owner, Path('/nowhere/x.apk'), smoke.PACKAGE, 'observer', tries)
        self.assertEqual(1, owner.run_adb.call_count)
        self.assertEqual(['timed_out'], [t['reason'] for t in tries])


class FakeClock:
    def __init__(self):
        self.now = 1000.0

    def monotonic(self):
        return self.now

    def sleep(self, seconds):
        self.now += seconds


class SettleTests(unittest.TestCase):
    # Run 50978386925: system_server_start_count was 2 at ready and 5 at the end, so system_server
    # restarted during boot and again after ready. The counts show restarts, not why they happen.
    def test_a_pid_change_restarts_the_window(self):
        tracker = owned_avd.Settle(60)
        self.assertFalse(tracker.observe(0, True, '10'))
        self.assertFalse(tracker.observe(30, True, '10'))
        self.assertFalse(tracker.observe(40, True, '11'))  # the window counts from 40
        self.assertFalse(tracker.observe(90, True, '11'))  # only 50 s stable
        self.assertTrue(tracker.observe(100, True, '11'))
        self.assertEqual(1, tracker.pid_changes)

    def test_a_failed_read_restarts_the_window(self):
        tracker = owned_avd.Settle(60)
        self.assertFalse(tracker.observe(0, True, '10'))
        self.assertFalse(tracker.observe(30, False, None))
        self.assertFalse(tracker.observe(40, True, '10'))
        self.assertTrue(tracker.observe(100, True, '10'))
        self.assertEqual(0, tracker.pid_changes)

    def wait(self, pid_at, provider_answers):
        """Runs OwnedAvd.wait_ready on a fake clock; pid_at(seconds since start) gives system_server's pid."""
        clock = FakeClock()
        start = clock.now
        owner = owned_avd.OwnedAvd.__new__(owned_avd.OwnedAvd)
        owner.guard = mock.Mock()
        owner.settle = None
        owner.first_surfaceflinger_pid = None  # set by __init__, which __new__ skips
        replies = {('shell', 'getprop', 'sys.boot_completed'): '1',
                   ('shell', 'pm', 'path', 'android'): 'package:/system/framework/framework-res.apk',
                   ('shell', 'am', 'get-started-user-state', '0'): 'RUNNING_UNLOCKED',
                   ('shell', 'pidof', 'surfaceflinger'): '55',
                   ('shell', 'getprop', 'sys.system_server.start_count'): '2'}

        def read(args):
            if tuple(args) in replies:
                return replies[tuple(args)]
            if args == ['shell', 'pidof', 'system_server']:
                return str(pid_at(clock.now - start))
            if args == owned_avd.PARTNER_QUERY:
                if provider_answers:
                    return 'No result found.'
                raise owned_avd.InfrastructureError('COMMAND_FAILED_OR_UNAVAILABLE:shell_su:IllegalStateException')
            raise AssertionError(args)
        owner.raw_identity_read = mock.Mock(side_effect=read)
        with mock.patch.object(owned_avd.time, 'monotonic', clock.monotonic), \
                mock.patch.object(owned_avd.time, 'sleep', clock.sleep):
            owner.wait_ready()
        return owner

    def test_a_stable_device_is_ready_after_one_full_window(self):
        owner = self.wait(lambda t: 10, provider_answers=True)
        self.assertTrue(60 <= owner.settle['settled_seconds'] <= 62)
        self.assertEqual(0, owner.settle['pid_changes'])
        # The start count is read when settling ends, and surfaceflinger's pid on the first booted poll.
        self.assertEqual(2, owner.settle['system_server_start_count_settled'])
        self.assertEqual('55', owner.first_surfaceflinger_pid)

    def test_a_restart_during_settling_moves_the_ready_point(self):
        owner = self.wait(lambda t: 10 if t < 20 else 11, provider_answers=True)
        self.assertTrue(80 <= owner.settle['settled_seconds'] <= 82)
        self.assertEqual(1, owner.settle['pid_changes'])

    def test_a_device_that_never_settles_fails_with_a_fixed_code(self):
        # system_server restarts every 30 s, so no 60 s window ever holds.
        with self.assertRaises(owned_avd.InfrastructureError) as raised:
            self.wait(lambda t: 10 + t // 30, provider_answers=True)
        self.assertEqual('BOUNDED_BOOT_FAILURE_DEVICE_NOT_SETTLED', str(raised.exception))

    def test_a_partner_provider_that_never_answers_fails_with_its_own_code(self):
        with self.assertRaises(owned_avd.InfrastructureError) as raised:
            self.wait(lambda t: 10, provider_answers=False)
        self.assertEqual('PARTNER_PROVIDER_NEVER_AVAILABLE', str(raised.exception))


class DiagnosticsTests(unittest.TestCase):
    def setUp(self):
        # The device scripts write their dump under OS_SMOKE_DEVICE_TMP (/data/local/tmp on the device).
        self.device_tmp = tempfile.mkdtemp()
        self.addCleanup(shutil.rmtree, self.device_tmp, True)

    DF = ('Filesystem 1K-blocks Used Available Use% Mounted on\n'
          '/dev/block/dm-4 8126464 1024000 7102464 13% /data\n')

    def owner(self, replies, root):
        owner = mock.Mock()
        owner.evidence = Path(root)

        def run_adb(args, timeout=15):
            reply = replies[' '.join(args)]
            if isinstance(reply, Exception):
                raise reply
            return reply
        owner.run_adb.side_effect = run_adb
        return owner

    def test_snapshot_reports_numbers_and_marks_a_failed_read_unavailable(self):
        with tempfile.TemporaryDirectory() as root:
            owner = self.owner({'shell pidof system_server': '1234',
                                'shell getprop sys.system_server.start_count': '',
                                'shell df -k /data': self.DF,
                                'shell cat /proc/loadavg': '0.52 0.40 0.30 1/234 5678'}, root)
            snap = smoke.health_snapshot(owner)
            self.assertEqual({'system_server_pid': 1234, 'system_server_start_count': 'absent',
                              'data_free_mb': 6936, 'load_1m': 0.52}, {k: v for k, v in snap.items()
                                                                       if k != 'runner_free_gb'})
            self.assertIsInstance(snap['runner_free_gb'], float)
            # A failed or unparsable read is 'unavailable', never zero or a healthy value.
            owner = self.owner({'shell pidof system_server': owned_avd.InfrastructureError('x'),
                                'shell getprop sys.system_server.start_count': '3',
                                'shell df -k /data': 'no data partition row',
                                'shell cat /proc/loadavg': 'garbage'}, root)
            snap = smoke.health_snapshot(owner)
        self.assertEqual('unavailable', snap['system_server_pid'])
        self.assertEqual('unavailable', snap['data_free_mb'])
        self.assertEqual('unavailable', snap['load_1m'])
        self.assertEqual(3, snap['system_server_start_count'])

    def test_data_free_mb_accepts_a_row_with_another_column_layout(self):
        # Run 50976737380: the `df` row never parsed, so /data read 'unavailable' on both snapshots.
        # The Available figure is the number just before Use%, whatever columns come before it.
        text = 'Filesystem 1K-blocks Available Use% Mounted on\n/dev/block/dm-4 7102464 13% /data\n'
        self.assertEqual(6936, smoke.data_free_mb(text))

    def test_settings_probe_reports_root_setup_and_partner_provider(self):
        # Run 50976737380 failed at `su 0 content insert` (IllegalStateException). Probe first.
        with tempfile.TemporaryDirectory() as root:
            owner = self.owner({
                'shell su 0 id -u': '0',
                'shell settings get secure user_setup_complete': '0',
                'shell settings get global device_provisioned': 'null',
                'shell su 0 content query --uri content://com.google.settings/partner --projection name':
                    'No result found.'}, root)
            self.assertEqual({'su_root': True, 'user_setup_complete': '0', 'device_provisioned': 'null',
                              'partner_query': True}, smoke.settings_probe(owner))

    def test_settings_probe_marks_failed_or_odd_reads_unavailable(self):
        with tempfile.TemporaryDirectory() as root:
            owner = self.owner({
                'shell su 0 id -u': owned_avd.InfrastructureError('COMMAND_FAILED_OR_UNAVAILABLE:shell_su:exit_1'),
                'shell settings get secure user_setup_complete': 'banana',
                'shell settings get global device_provisioned': '1',
                'shell su 0 content query --uri content://com.google.settings/partner --projection name':
                    owned_avd.InfrastructureError('COMMAND_FAILED_OR_UNAVAILABLE:shell_su:IllegalStateException')},
                root)
            probe = smoke.settings_probe(owner)
        self.assertEqual({'su_root': 'unavailable', 'user_setup_complete': 'unavailable',
                          'device_provisioned': '1', 'partner_query': 'unavailable'}, probe)

    def test_system_server_pid_change_is_a_boolean_or_an_explicit_state(self):
        self.assertIs(False, smoke.system_server_changed({'system_server_pid': 7}, {'system_server_pid': 7}))
        self.assertIs(True, smoke.system_server_changed({'system_server_pid': 7}, {'system_server_pid': 8}))
        self.assertEqual('unavailable', smoke.system_server_changed({'system_server_pid': 7},
                                                                    {'system_server_pid': 'unavailable'}))
        self.assertEqual('unavailable', smoke.system_server_changed({'system_server_pid': 'unavailable'},
                                                                    {'system_server_pid': 7}))
        self.assertEqual('not_started', smoke.system_server_changed('not_started', {'system_server_pid': 7}))
        self.assertEqual('not_started', smoke.system_server_changed({'system_server_pid': 7}, 'not_started'))

    def test_public_diagnostics_hold_no_pids(self):
        diag = {'apk_mb': {'observer': 0.1}, 'tries': [], 'ready': {'system_server_pid': 7, 'data_free_mb': 1},
                'final': 'not_started', 'system_server_pid_changed': 'not_started'}
        public = smoke.public_diagnostics(diag)
        self.assertEqual({'apk_mb': {'observer': 0.1}, 'tries': [], 'ready': {'data_free_mb': 1},
                          'final': 'not_started', 'system_server_pid_changed': 'not_started'}, public)
        self.assertNotIn('system_server_pid', public['ready'])

    def test_dropbox_counts_keep_a_true_zero_and_mark_a_missing_tag_unavailable(self):
        # A zero is a count of 0; a tag that did not print is 'unavailable', never 0.
        text = 'system_server_watchdog 0\nsystem_server_crash 2\nsystem_server_native_crash 0\nSYSTEM_TOMBSTONE 1\n'
        self.assertEqual({'system_server_watchdog': 0, 'system_server_crash': 2,
                          'system_server_native_crash': 0, 'system_server_anr': 'unavailable',
                          'SYSTEM_TOMBSTONE': 1}, smoke.dropbox_counts(text))

    def test_dropbox_unavailable_marker_marks_every_tag(self):
        self.assertEqual({tag: 'unavailable' for tag in smoke.DROPBOX_TAGS},
                         smoke.dropbox_counts('DROPBOX_UNAVAILABLE\n'))

    def test_the_device_script_counts_zero_as_zero_and_a_failed_dumpsys_as_unavailable(self):
        # Runs the real script under sh with a fake dumpsys: grep -c exits 1 on a true zero.
        def run(dumpsys_body):
            with tempfile.TemporaryDirectory() as root:
                fake = Path(root) / 'dumpsys'
                fake.write_text('#!/bin/sh\n' + dumpsys_body)
                fake.chmod(0o755)
                env = {'OS_SMOKE_DEVICE_TMP': self.device_tmp, 'PATH': f'{root}:/usr/bin:/bin'}
                done = subprocess.run(['/bin/sh', '-c', smoke.DROPBOX_SCRIPT], capture_output=True,
                                      text=True, env=env, timeout=30)
            self.assertEqual(0, done.returncode)
            return done.stdout
        header = "printf '%s\\n' 'Drop box contents: 2 entries'\n"
        out = run(header + "printf '%s\\n' '2026-12-22 10:00:00 system_server_crash (text, 40 bytes)' "
                  "'2026-12-22 10:00:01 SYSTEM_TOMBSTONE (compressed text, 9 bytes)'\n")
        self.assertEqual({'system_server_watchdog': 0, 'system_server_crash': 1,
                          'system_server_native_crash': 0, 'system_server_anr': 0,
                          'SYSTEM_TOMBSTONE': 1}, smoke.dropbox_counts(out))
        self.assertEqual({tag: 'unavailable' for tag in smoke.DROPBOX_TAGS},
                         smoke.dropbox_counts(run('exit 1\n')))

    def test_a_dump_without_the_dropbox_header_is_unavailable_not_zero(self):
        # A missing service can exit 0 with only an error on stderr. Its output is not a dropbox
        # dump, so five zeros would be a false "nothing crashed".
        missing = "printf '%s\\n' \"Can't find service: dropbox\" >&2\nexit 0\n"
        self.assertEqual({tag: 'unavailable' for tag in smoke.DROPBOX_TAGS}, smoke.dropbox_counts(
            subprocess.run(['/bin/sh', '-c', smoke.DROPBOX_SCRIPT], capture_output=True, text=True,
                           env={'OS_SMOKE_DEVICE_TMP': self.device_tmp, 'PATH': f'{self.fake_dumpsys(missing)}:/usr/bin:/bin'}, timeout=30).stdout))

    def fake_dumpsys(self, body):
        root = tempfile.mkdtemp()
        self.addCleanup(shutil.rmtree, root, True)
        fake = Path(root) / 'dumpsys'
        fake.write_text('#!/bin/sh\n' + body)
        fake.chmod(0o755)
        return root

    def test_process_names_are_allowlisted_and_everything_else_is_other(self):
        # Tombstone thread headers read "... name: X  >>> /system/bin/X <<<". Only allowlisted names
        # leave the device; any other process is counted as 'other'.
        header = "printf '%s\\n' 'Drop box contents: 3 entries'\n"
        lines = ("printf '%s\\n' 'pid: 1, tid: 1, name: surfaceflinger  >>> /system/bin/surfaceflinger <<<' "
                 "'pid: 2, tid: 2, name: x  >>> /system/bin/mystery <<<' "
                 "'pid: 3, tid: 3, name: x  >>> /apex/com.android.foo/bin/mystery2 <<<'\n")
        out = subprocess.run(['/bin/sh', '-c', smoke.TOMBSTONE_SCRIPT], capture_output=True, text=True,
                             env={'OS_SMOKE_DEVICE_TMP': self.device_tmp, 'PATH': f'{self.fake_dumpsys(header + lines)}:/usr/bin:/bin'},
                             timeout=30).stdout
        self.assertEqual({'system_server': 0, 'surfaceflinger': 1, 'zygote64': 0,
                          'com.google.android.gms': 0, 'other': 2}, smoke.process_counts(out))

    def test_other_is_unavailable_when_the_header_total_is_missing(self):
        # Per-name counts without the total cannot give 'other': it must not read 0.
        text = ''.join(f'proc {name} 0\n' for name in smoke.PROCESS_NAMES)
        self.assertEqual('unavailable', smoke.process_counts(text)['other'])

    def test_a_process_dump_without_the_dropbox_header_is_unavailable(self):
        missing = "printf '%s\\n' \"Can't find service: dropbox\" >&2\nexit 0\n"
        out = subprocess.run(['/bin/sh', '-c', smoke.TOMBSTONE_SCRIPT], capture_output=True, text=True,
                             env={'OS_SMOKE_DEVICE_TMP': self.device_tmp, 'PATH': f'{self.fake_dumpsys(missing)}:/usr/bin:/bin'}, timeout=30).stdout
        self.assertEqual({name: 'unavailable' for name in (*smoke.PROCESS_NAMES, 'other')},
                         smoke.process_counts(out))

    def test_restart_causes_report_surfaceflinger_change_as_a_boolean_or_unavailable(self):
        owner = mock.Mock()
        owner.run_adb.return_value = 'DROPBOX_UNAVAILABLE'
        owner.surfaceflinger_pid.return_value = '55'
        self.assertIs(False, smoke.restart_causes(owner, '55')['surfaceflinger_pid_changed'])
        self.assertIs(True, smoke.restart_causes(owner, '54')['surfaceflinger_pid_changed'])
        self.assertEqual('unavailable', smoke.restart_causes(owner, None)['surfaceflinger_pid_changed'])
        owner.surfaceflinger_pid.return_value = None
        self.assertEqual('unavailable', smoke.restart_causes(owner, '55')['surfaceflinger_pid_changed'])

    def test_a_failed_dropbox_read_is_unavailable_not_zero(self):
        owner = mock.Mock()
        owner.run_adb.side_effect = owned_avd.InfrastructureError('COMMAND_FAILED_OR_UNAVAILABLE:shell:exit_1')
        owner.surfaceflinger_pid.return_value = '55'
        self.assertEqual({tag: 'unavailable' for tag in smoke.DROPBOX_TAGS},
                         smoke.restart_causes(owner, '55')['dropbox_entries'])

    def test_tombstone_markers_count_the_region_thread_and_the_dma_line(self):
        # Kiwix commit 730a4f0f: RegionSamplingThread aborts on GoldfishMapper::readFromHost, which
        # logs hasReadColorBufferDma. Counts only; a dump with none of them reads 0, not unavailable.
        header = "printf '%s\\n' 'Drop box contents: 2 entries'\n"
        hit = ("printf '%s\\n' 'pid: 1, tid: 2, name: RegionSampling  >>> /system/bin/surfaceflinger <<<' "
               "'Assertion hasReadColorBufferDma failed'\n")
        clean = "printf '%s\\n' 'pid: 1, tid: 1, name: x  >>> /system/bin/x <<<'\n"
        for body, expected in ((hit, {'region_sampling': 1, 'has_read_color_buffer_dma': 1}),
                               (clean, {'region_sampling': 0, 'has_read_color_buffer_dma': 0})):
            out = subprocess.run(['/bin/sh', '-c', smoke.TOMBSTONE_SCRIPT], capture_output=True, text=True,
                                 env={'OS_SMOKE_DEVICE_TMP': self.device_tmp, 'PATH': f'{self.fake_dumpsys(header + body)}:/usr/bin:/bin'},
                                 timeout=30).stdout
            self.assertEqual({**expected, 'dump_kb': mock.ANY}, smoke.tombstone_markers(out))
        self.assertEqual({'region_sampling': 'unavailable', 'has_read_color_buffer_dma': 'unavailable',
                          'dump_kb': 'unavailable'}, smoke.tombstone_markers('TOMBSTONE_NO_HEADER'))

    def test_the_tombstone_dump_gets_a_longer_dumpsys_timeout(self):
        # Run 50990639374: the read said TOMBSTONE_NO_HEADER. dumpsys gives a service 10 s by default and
        # then prints "DUMP TIMEOUT"; the dropbox header is buffered, so it is lost. -t 90 raises the limit.
        header = "printf '%s\\n' 'Drop box contents: 1 entries'\n"
        body = (header + "printf '%s\\n' 'pid: 1, tid: 1, name: x  >>> /system/bin/x <<<'\n")
        fake = ("if [ \"$1\" = -t ] && [ \"$2\" = 90 ]; then\n" + body +
                "else\necho \"*** SERVICE 'dropbox' DUMP TIMEOUT (10000ms) EXPIRED ***\"\nfi\n")
        out = subprocess.run(['/bin/sh', '-c', smoke.TOMBSTONE_SCRIPT], capture_output=True, text=True,
                             env={'OS_SMOKE_DEVICE_TMP': self.device_tmp, 'PATH': f'{self.fake_dumpsys(fake)}:/usr/bin:/bin'}, timeout=30).stdout
        self.assertEqual({'system_server': 0, 'surfaceflinger': 0, 'zygote64': 0,
                          'com.google.android.gms': 0, 'other': 1}, smoke.process_counts(out))
        # A dump that still times out is named as such, not as a missing header.
        timed_out = ("echo \"*** SERVICE 'dropbox' DUMP TIMEOUT (90000ms) EXPIRED ***\"\n")
        out = subprocess.run(['/bin/sh', '-c', smoke.TOMBSTONE_SCRIPT], capture_output=True, text=True,
                             env={'OS_SMOKE_DEVICE_TMP': self.device_tmp, 'PATH': f'{self.fake_dumpsys(timed_out)}:/usr/bin:/bin'}, timeout=30).stdout
        self.assertEqual('TOMBSTONE_DUMP_TIMEOUT', out.strip())

    def test_a_native_stage_timeout_names_its_stage(self):
        # Run 50990639374 reached the native stages and timed out in one of three waits; the code must say which.
        owner = mock.Mock()
        with self.assertRaisesRegex(owned_avd.InfrastructureError, '^NATIVE_STAGE_TIMEOUT_FIXTURE_READY$'):
            smoke.wait_native(owner, lambda events: False, 0, 'FIXTURE_READY')
        owner.assert_not_called()

    def run_device_script(self, script, dumpsys_body):
        """Runs a device script under sh with a fake dumpsys; returns (stdout, leftover files)."""
        fake = self.fake_dumpsys(dumpsys_body)
        done = subprocess.run(['/bin/sh', '-c', script], capture_output=True, text=True,
                              env={'OS_SMOKE_DEVICE_TMP': self.device_tmp, 'PATH': f'{fake}:/usr/bin:/bin'},
                              timeout=60)
        self.assertEqual(0, done.returncode, done.stderr)
        return done.stdout, sorted(p.name for p in Path(self.device_tmp).iterdir())

    def test_a_dump_over_200_kb_is_read_without_printf_or_an_argument(self):
        # Android's mksh runs printf as an external program, and one exec argument is limited to 128 KB:
        # `printf '%s' "$out"` failed on a real dump (Argument list too long). The script must read the dump
        # from a file. printf is replaced by a failing function, so any return to that pattern fails here.
        lines = ("i=0; while [ $i -lt 4000 ]; do "
                 "echo 'pid: 1, tid: 2, name: x  >>> /system/bin/x <<< padding padding padding padding padding'; "
                 "i=$((i+1)); done\n")
        body = "echo 'Drop box contents: 1 entries'\n" + lines
        out, leftovers = self.run_device_script('printf() { return 1; }\n' + smoke.TOMBSTONE_SCRIPT, body)
        self.assertGreaterEqual(smoke.tombstone_markers(out)['dump_kb'], 200)
        self.assertEqual(4000, smoke.process_counts(out)['other'])
        self.assertEqual([], leftovers)

    def test_the_dump_file_is_removed_on_every_path(self):
        self.assertEqual('TOMBSTONE_NO_DUMP', self.run_device_script(smoke.TOMBSTONE_SCRIPT, 'exit 1\n')[0].strip())
        self.assertEqual([], self.run_device_script(smoke.TOMBSTONE_SCRIPT, 'exit 1\n')[1])
        out, leftovers = self.run_device_script(smoke.TOMBSTONE_SCRIPT, "echo 'garbage'\n")
        self.assertEqual('TOMBSTONE_NO_HEADER', out.strip())
        self.assertEqual([], leftovers)
        out, leftovers = self.run_device_script(smoke.DROPBOX_SCRIPT, "echo 'garbage'\n")
        self.assertEqual('DROPBOX_UNAVAILABLE', out.strip())
        self.assertEqual([], leftovers)

    def test_dropbox_counts_are_read_from_a_file_too(self):
        body = ("echo 'Drop box contents: 2 entries'\n"
                "echo '2026-12-22 10:00:01 SYSTEM_TOMBSTONE (compressed text, 9 bytes)'\n")
        out, leftovers = self.run_device_script(smoke.DROPBOX_SCRIPT, body)
        self.assertEqual(1, smoke.dropbox_counts(out)['SYSTEM_TOMBSTONE'])
        self.assertEqual([], leftovers)

    def test_tombstone_read_says_how_it_failed_without_leaking_text(self):
        owner = mock.Mock()
        owner.surfaceflinger_pid.return_value = '55'
        owner.run_adb.side_effect = ['DROPBOX_UNAVAILABLE', subprocess.TimeoutExpired('adb', 120)]
        causes = smoke.restart_causes(owner, '55')
        self.assertEqual('TimeoutExpired', causes['tombstone_read'])
        self.assertEqual({name: 'unavailable' for name in (*smoke.PROCESS_NAMES, 'other')},
                         causes['tombstone_threads'])
        owner.run_adb.side_effect = ['DROPBOX_UNAVAILABLE', 'TOMBSTONE_NO_HEADER']
        self.assertEqual('TOMBSTONE_NO_HEADER', smoke.restart_causes(owner, '55')['tombstone_read'])
        owner.run_adb.side_effect = ['DROPBOX_UNAVAILABLE', 'proc system_server 0\nheaders 0\n']
        self.assertEqual('ok', smoke.restart_causes(owner, '55')['tombstone_read'])

    def test_apk_sizes_are_megabytes_or_unavailable(self):
        with tempfile.TemporaryDirectory() as root:
            small = Path(root) / 'a.apk'
            small.write_bytes(b'x' * 1_500_000)
            self.assertEqual({'observer': 1.5, 'fixture': 'unavailable'},
                             smoke.apk_megabytes({'observer': small, 'fixture': Path(root) / 'missing.apk'}))

class ContinuityGuardTests(unittest.TestCase):
    # A restart during the scenarios can kill the instrumentation, and a muted "no notification" can then
    # look like a pass (run 50990639374: start count 3 at settle, 4 at the end). PASS needs the settled
    # start count and pid, read again after the last scenario, to match.
    def owner(self, count=3, pid='10', settled_pid='10', read_error=None):
        owner = mock.Mock()
        owner.settle = {'system_server_start_count_settled': 3}
        owner.settled_pid = settled_pid
        owner.start_count.return_value = count
        if read_error:
            owner.raw_identity_read.side_effect = read_error
        else:
            owner.raw_identity_read.return_value = pid
        return owner

    def test_an_unchanged_run_becomes_pass(self):
        result = {'status': 'INFRASTRUCTURE-BLOCKED', 'reasons': []}
        smoke.mark_pass(self.owner(), result)
        self.assertEqual(('PASS', []), (result['status'], result['reasons']))

    def test_a_changed_start_count_is_not_pass(self):
        result = {'status': 'INFRASTRUCTURE-BLOCKED', 'reasons': []}
        with self.assertRaisesRegex(owned_avd.InfrastructureError, '^SYSTEM_SERVER_RESTARTED_DURING_RUN$'):
            smoke.mark_pass(self.owner(count=4), result)
        self.assertNotEqual('PASS', result['status'])

    def test_a_changed_pid_is_not_pass(self):
        result = {'status': 'INFRASTRUCTURE-BLOCKED', 'reasons': []}
        with self.assertRaisesRegex(owned_avd.InfrastructureError, '^SYSTEM_SERVER_RESTARTED_DURING_RUN$'):
            smoke.mark_pass(self.owner(pid='11'), result)
        self.assertNotEqual('PASS', result['status'])

    def test_an_unreadable_value_is_not_pass(self):
        result = {'status': 'INFRASTRUCTURE-BLOCKED', 'reasons': []}
        with self.assertRaisesRegex(owned_avd.InfrastructureError, '^SYSTEM_SERVER_CONTINUITY_UNKNOWN$'):
            smoke.mark_pass(self.owner(count='unavailable'), result)
        with self.assertRaisesRegex(owned_avd.InfrastructureError, '^SYSTEM_SERVER_CONTINUITY_UNKNOWN$'):
            smoke.mark_pass(self.owner(read_error=owned_avd.InfrastructureError('COMMAND_FAILED')), result)
        self.assertNotEqual('PASS', result['status'])

    def test_a_restart_after_a_failure_is_added_after_the_original_reason(self):
        result = {'status': 'INFRASTRUCTURE-BLOCKED', 'reasons': ['NATIVE_STAGE_TIMEOUT_COMMAND_DONE']}
        smoke.add_continuity_reason(self.owner(count=4), result)
        self.assertEqual(['NATIVE_STAGE_TIMEOUT_COMMAND_DONE', 'SYSTEM_SERVER_RESTARTED_DURING_RUN'],
                         result['reasons'])

    def test_no_guard_applies_before_the_device_settled(self):
        result = {'status': 'INFRASTRUCTURE-BLOCKED', 'reasons': ['BOUNDED_BOOT_FAILURE_BOOT_NOT_COMPLETE']}
        smoke.add_continuity_reason(self.owner(count=4, settled_pid=None), result)
        self.assertEqual(['BOUNDED_BOOT_FAILURE_BOOT_NOT_COMPLETE'], result['reasons'])


class EpisodeTests(unittest.TestCase):
    def check(self, native, listener, muted):
        return smoke.episode(native, listener, 0, 1, len(listener) - 1, muted)

    def test_positive_and_causally_active_muted_control(self):
        for muted in (True, False):
            with self.subTest(muted=muted):
                result = self.check(*example(muted), muted)
                self.assertEqual(result['status'], 'PASS')
                self.assertEqual(result['native_poster_calls'], 0 if muted else 1)

    def test_empty_or_unexercised_negative_never_passes(self):
        for stage in ('seed_readback', 'ranking_payload', 'register_result', 'attempts',
                      'verification_request', 'verification_sample', 'qualification', 'heartbeat',
                      'muted_cooldown_before', 'muted_cooldown_after'):
            native, listener = example(True)
            with self.subTest(stage=stage), self.assertRaises(smoke.SmokeFailure):
                self.check([e for e in native if e['stage'] != stage], listener, True)
        with self.assertRaises(smoke.SmokeFailure):
            self.check([], [], True)

    def test_both_cases_require_complete_window(self):
        for muted in (True, False):
            native, listener = example(muted)
            listener[-1]['elapsed_ns'] = 100_000_000_000 + smoke.WINDOW_NS - 1
            with self.subTest(muted=muted), self.assertRaisesRegex(smoke.SmokeFailure, 'COMPLETE_WINDOW'):
                self.check(native, listener, muted)

    def test_negative_requires_zero_callbacks_and_poster_calls(self):
        for source in ('native', 'android'):
            native, listener = example(True)
            if source == 'native':
                native.insert(6, {'stage': 'poster_call', 'data': {}, 'elapsed_ns': 110_000_000_002})
            else:
                listener.insert(2, {'stage': 'listener_post', 'data': {}, 'elapsed_ns': 110_000_000_002})
            with self.subTest(source=source), self.assertRaises(smoke.SmokeFailure):
                self.check(native, listener, True)

    def test_intermediate_verified_posted_then_muted_is_not_positive(self):
        native, listener = example(False)
        next(e for e in native if e['stage'] == 'qualification' and e['data']['stage'] == 'OUTCOME')['data']['outcome'] = 'MUTED'
        with self.assertRaisesRegex(smoke.SmokeFailure, 'TERMINAL_OUTCOME'):
            self.check(native, listener, False)

    def test_typed_stages_are_unique_and_correlated(self):
        for stage in ('REGISTERED', 'ENTER', 'DECISION', 'OUTCOME'):
            for change in ('missing', 'duplicate', 'fence', 'token', 'value'):
                if stage in ('REGISTERED', 'ENTER') and change == 'value':
                    continue
                native, listener = example(True)
                event = next(e for e in native if e['stage'] == 'qualification' and e['data']['stage'] == stage)
                if change == 'missing':
                    native.remove(event)
                elif change == 'duplicate':
                    native.append(copy.deepcopy(event))
                elif change == 'fence':
                    event['data']['fence'] = 'other'
                elif change == 'token':
                    event['data']['token'] = 99
                elif stage == 'DECISION':
                    event['data']['verdict'] = 'REJECT'
                else:
                    event['data']['outcome'] = 'POSTED'
                with self.subTest(stage=stage, change=change), self.assertRaises(smoke.SmokeFailure):
                    self.check(native, listener, True)

    def test_muted_cooldown_write_is_rejected(self):
        native, listener = example(True)
        next(e for e in native if e['stage'] == 'muted_cooldown_after')['data']['timestamp'] = 7
        with self.assertRaisesRegex(smoke.SmokeFailure, 'MUTED_COOLDOWN_CHANGED'):
            self.check(native, listener, True)

    def test_queued_registration_and_enter_must_originate_in_episode(self):
        for stage in ('REGISTERED', 'ENTER'):
            for timing in ('old', 'future'):
                native, listener = example(True)
                event = next(e for e in native if e['stage'] == 'qualification' and e['data']['stage'] == stage)
                since = 1_000_000_000
                event['data']['observed_elapsed_ns'] = since if timing == 'old' else event['elapsed_ns'] + 1
                with self.subTest(stage=stage, timing=timing), self.assertRaisesRegex(
                        smoke.SmokeFailure, 'STALE_OR_FUTURE_SOURCE_EVENT'):
                    smoke.episode(native, listener, since, 1, len(listener) - 1, True)

    def test_real_enter_uses_source_time_not_drain_time(self):
        for timing in ('old', 'future'):
            native, _ = example(True)
            event = next(e for e in native if e['stage'] == 'qualification' and e['data']['stage'] == 'ENTER')
            since = 1_000_000_000
            event['data']['observed_elapsed_ns'] = since if timing == 'old' else event['elapsed_ns'] + 1
            with self.subTest(timing=timing):
                self.assertEqual(smoke.real_enter(native, since), [])
        native, _ = example(True)
        self.assertEqual(len(smoke.real_enter(native, 1_000_000_000)), 1)

    def test_wrong_android_content_removal_update_duplicate_and_listener_gap_fail(self):
        for change in ('content', 'remove', 'update', 'duplicate', 'gap', 'late-baseline'):
            native, listener = example(False)
            if change == 'content':
                listener[2]['data']['notification']['text'] = 'another card'
            elif change == 'remove':
                listener[2]['stage'] = 'listener_remove'
            elif change == 'update':
                listener[2]['data']['change'] = 'update'
            elif change == 'duplicate':
                listener.insert(3, copy.deepcopy(listener[2]))
            elif change == 'gap':
                listener.insert(3, {'stage': 'listener_disconnected', 'data': {}, 'elapsed_ns': 110_000_000_004})
            else:
                listener[1]['elapsed_ns'] = native[0]['elapsed_ns'] + 1
            with self.subTest(change=change), self.assertRaises(smoke.SmokeFailure):
                self.check(native, listener, False)

    def test_default_verifier_token_geometry_freshness_and_mock_are_not_overridden(self):
        for change in ('priority', 'token', 'phase', 'geometry', 'stale', 'mock', 'moving', 'dwell', 'gms', 'enter'):
            native, listener = example(False)
            request = next(e for e in native if e['stage'] == 'verification_request')
            fix = next(e for e in native if e['stage'] == 'verification_sample')['data']['sample']
            if change == 'priority':
                request['data']['priority'] = 102
            elif change == 'token':
                request['data']['attempts'] = {smoke.FENCE: {'token': 99}}
            elif change == 'phase':
                request['data']['attempts'][smoke.FENCE]['phase'] = 'FETCHING_RECHECK'
            elif change == 'geometry':
                fix['lat'] = 0
            elif change == 'stale':
                fix['elapsed_realtime_ns'] -= 121_000_000_000
            elif change == 'mock':
                fix['is_mock'] = True
            elif change == 'moving':
                fix['speed_mps'] = 3
            elif change == 'dwell':
                native[0]['data']['dwell_seconds'] += 1
            elif change == 'gms':
                native[2]['data']['count'] = 0
            else:
                next(e for e in native if e['stage'] == 'qualification' and e['data']['stage'] == 'ENTER')['data']['fence'] = 'wrong'
            with self.subTest(change=change), self.assertRaises(smoke.SmokeFailure):
                self.check(native, listener, False)

    def test_verification_bounds_are_exact(self):
        # Each change breaks exactly one bound; the unmodified example passes (control below).
        def run(edit, muted=False):
            native, listener = example(muted)
            request = next(e for e in native if e['stage'] == 'verification_request')
            fix = next(e for e in native if e['stage'] == 'verification_sample')['data']['sample']
            edit(request, fix)
            return self.check(native, listener, muted)
        self.assertEqual(run(lambda r, f: None)['status'], 'PASS')
        # 0.002 degrees of latitude is ~222 m, outside the 100 m geofence but not "wrong place".
        # Exactly 120 s old is still fresh; one nanosecond older is stale (CURRENT_MAX_AGE_MS).
        self.assertEqual(run(lambda r, f: f.update(observed_elapsed_ns=f['elapsed_realtime_ns'] + 120_000_000_000))['status'], 'PASS')
        self.assertEqual(run(lambda r, f: f.update(accuracy_m=50))['status'], 'PASS')
        self.assertEqual(run(lambda r, f: f.update(speed_mps=2))['status'], 'PASS')
        for name, edit in {
            'outside_100m': lambda r, f: f.update(lat=f['lat'] + 0.002),
            'future_fix': lambda r, f: f.update(elapsed_realtime_ns=f['observed_elapsed_ns'] + 1),
            'stale_by_1ns': lambda r, f: f.update(observed_elapsed_ns=f['elapsed_realtime_ns'] + 120_000_000_001),
            'accuracy_51m': lambda r, f: f.update(accuracy_m=51),
            'accuracy_zero': lambda r, f: f.update(accuracy_m=0),
            'speed_over_2': lambda r, f: f.update(speed_mps=2.1),
            'negative_speed': lambda r, f: f.update(speed_mps=-1),
            'short_duration': lambda r, f: r['data'].update(duration_ms=2499),
            'wrong_max_age': lambda r, f: r['data'].update(max_age_ms=119_999),
            'premature_request': lambda r, f: r.update(elapsed_ns=r['elapsed_ns'] - 1_000_000_001),
        }.items():
            with self.subTest(change=name), self.assertRaises(smoke.SmokeFailure):
                run(edit)

    def test_a_sample_must_be_sampled_strictly_after_the_entry_receipt(self):
        native, listener = example(False)
        receipt = next(e for e in native if e['stage'] == 'attempts' and e['data'])['data'][smoke.FENCE]['entryReceiptNanos']
        fix = next(e for e in native if e['stage'] == 'verification_sample')['data']['sample']
        fix['elapsed_realtime_ns'] = receipt  # equal is not after
        with self.assertRaisesRegex(smoke.SmokeFailure, 'NO_QUALIFYING_VERIFICATION_SAMPLE'):
            self.check(native, listener, False)
        fix['elapsed_realtime_ns'] = receipt + 1
        self.assertEqual(self.check(native, listener, False)['status'], 'PASS')

    def test_old_null_or_pre_entry_samples_may_come_first_but_never_pass_alone(self):
        native, listener = example(False)
        good = next(e for e in native if e['stage'] == 'verification_sample')
        receipt = next(e for e in native if e['stage'] == 'attempts' and e['data'])['data'][smoke.FENCE]['entryReceiptNanos']
        stale = copy.deepcopy(good)
        stale['data']['sample'].update(elapsed_realtime_ns=receipt - 1, observed_elapsed_ns=receipt + 200_000_000_000)
        null = copy.deepcopy(good)
        null['data']['sample'] = {'available': False, 'provider': None, 'is_mock': None}
        early = copy.deepcopy(good)
        early['data']['sample'].update(elapsed_realtime_ns=receipt - 2)
        for name, bad in (('stale', stale), ('null', null), ('pre_entry', early)):
            alone = [e for e in native if e is not good] + [bad]
            with self.subTest(sample=name), self.assertRaisesRegex(smoke.SmokeFailure, 'NO_QUALIFYING_VERIFICATION_SAMPLE'):
                self.check(alone, listener, False)
            first = next(i for i, e in enumerate(native) if e is good)
            with_good = native[:first] + [bad] + native[first:]
            with self.subTest(sample=name, then='good'):
                self.assertEqual(self.check(with_good, listener, False)['status'], 'PASS')

    def test_updates_request_is_at_most_one_at_priority_100(self):
        native, listener = example(False)
        req = next(e for e in native if e['stage'] == 'verification_request')

        def updates(priority):
            return {'seq': req['seq'], 'stage': 'verification_updates_request', 'elapsed_ns': req['elapsed_ns'],
                    'data': {'priority': priority, 'interval_ms': 1000,
                             'attempts': copy.deepcopy(req['data']['attempts'])}}
        self.assertEqual(self.check(native + [updates(smoke.UPDATES_PRIORITY)], listener, False)['status'], 'PASS')
        with self.subTest(case='priority_102'), self.assertRaisesRegex(smoke.SmokeFailure, 'VERIFICATION_UPDATES_REQUEST'):
            self.check(native + [updates(102)], listener, False)
        with self.subTest(case='two_requests'), self.assertRaisesRegex(smoke.SmokeFailure, 'VERIFICATION_UPDATES_REQUEST'):
            self.check(native + [updates(100), updates(100)], listener, False)

    def test_second_verification_request_old_deadline_and_dwell_30_fail(self):
        native, listener = example(False)
        native.append(copy.deepcopy(next(e for e in native if e['stage'] == 'verification_request')))
        with self.subTest(case='second_request'), self.assertRaisesRegex(smoke.SmokeFailure, 'DEFAULT_VERIFICATION_MISSING_OR_RECHECK'):
            self.check(native, listener, False)
        native, listener = example(False)
        attempt = next(e for e in native if e['stage'] == 'attempts' and e['data'])['data'][smoke.FENCE]
        attempt['deadlineElapsedNanos'] = attempt['createdAtElapsedNanos'] + 180_000_000_000  # the old 2*dwell+120
        with self.subTest(case='old_180_deadline'), self.assertRaisesRegex(smoke.SmokeFailure, 'NORMAL_DWELL_OR_ATTEMPT_IDENTITY'):
            self.check(native, listener, False)
        native, listener = example(False)
        next(e for e in native if e['stage'] == 'seed_readback')['data']['dwell_seconds'] = 30
        with self.subTest(case='dwell_30'), self.assertRaises(smoke.SmokeFailure) as raised:
            self.check(native, listener, False)
        self.assertEqual(['dwell_seconds'], raised.exception.detail)

    def test_seed_mismatch_reports_field_names_never_values(self):
        native, listener = example(False)
        next(e for e in native if e['stage'] == 'seed_readback')['data']['card_name'] = 'Private Name'
        with self.assertRaises(smoke.SmokeFailure) as raised:
            self.check(native, listener, False)
        self.assertEqual(['card_name'], raised.exception.detail)
        self.assertNotIn('Private', repr(raised.exception.detail))

    def test_signed_long_limits_are_valid_zero_bool_and_overflow_are_not(self):
        for token in (-(1 << 63), -42, (1 << 63) - 1, 0, True, 1 << 63):
            native, listener = example(True)
            next(e for e in native if e['stage'] == 'attempts' and e['data'])['data'][smoke.FENCE]['token'] = token
            for event in native:
                if event['stage'] in ('verification_request', 'verification_sample', 'poster_call'):
                    event['data']['attempts'][smoke.FENCE]['token'] = token
            for event in native:
                if event['stage'] == 'qualification' and event['data']['stage'] in ('DECISION', 'OUTCOME'):
                    event['data']['token'] = token
            if type(token) is int and token != 0 and -(1 << 63) <= token < (1 << 63):
                self.assertEqual(self.check(native, listener, True)['status'], 'PASS')
            else:
                with self.subTest(token=token), self.assertRaisesRegex(smoke.SmokeFailure, 'SIGNED_ATTEMPT_TOKEN'):
                    self.check(native, listener, True)


class WaitNativeTests(unittest.TestCase):
    """wait_native must stop at its deadline and must not stop before the predicate holds."""

    def clock(self, timeout):
        state = {'now': 1000.0}

        def sleep(seconds):
            state['now'] += seconds
            if state['now'] > 1000.0 + timeout + 10:
                raise AssertionError('wait_native ran past its deadline')
        return state, mock.patch.object(smoke.time, 'monotonic', lambda: state['now']), \
            mock.patch.object(smoke.time, 'sleep', sleep)

    def test_times_out_with_infrastructure_error_at_the_deadline(self):
        state, mono, sleep = self.clock(5)
        with mono, sleep, mock.patch.object(smoke, 'read_native', return_value=[]), \
                self.assertRaisesRegex(owned_avd.InfrastructureError, 'NATIVE_STAGE_TIMEOUT'):
            smoke.wait_native(object(), lambda events: False, 5, 'TEST')
        self.assertGreaterEqual(state['now'], 1005.0)

    def test_returns_events_once_predicate_holds_and_retries_partial_json(self):
        state, mono, sleep = self.clock(30)
        reads = [json.JSONDecodeError('partial', '', 0), [], [{'stage': 'done'}]]

        def read(owner):
            item = reads.pop(0)
            if isinstance(item, Exception):
                raise item
            return item
        with mono, sleep, mock.patch.object(smoke, 'read_native', side_effect=read):
            events = smoke.wait_native(object(), lambda e: bool(e), 30, 'TEST')
        self.assertEqual(events, [{'stage': 'done'}])
        self.assertEqual(reads, [])


class HostTests(unittest.TestCase):
    def test_the_linux_ci_image_is_api_35_and_its_directory_follows_the_image_string(self):
        # Runs 50990639374-50995859664: API 36+ x86_64 emulator images abort in the graphics mapper
        # (reports in the README). CI runs Android 15 until a fixed x86_64 image exists.
        with mock.patch.object(owned_avd.platform, 'system', return_value='Linux'), \
                mock.patch.object(owned_avd.platform, 'machine', return_value='x86_64'):
            image, abi, flutter = owned_avd.image_spec()
        self.assertEqual(('system-images;android-35;google_apis;x86_64', 'x86_64', 'android-x64'),
                         (image, abi, flutter))
        self.assertEqual(Path('/sdk/system-images/android-35/google_apis/x86_64'),
                         owned_avd.image_directory(Path('/sdk'), image))
        self.assertEqual(Path('/sdk/system-images/android-36.1/google_apis/arm64-v8a'),
                         owned_avd.image_directory(Path('/sdk'), owned_avd.IMAGE))

    def test_only_installed_platform_allowlist_is_selected(self):
        for system, machine, abi in [('Darwin', 'arm64', 'arm64-v8a'), ('Linux', 'x86_64', 'x86_64')]:
            with mock.patch.object(owned_avd.platform, 'system', return_value=system), \
                    mock.patch.object(owned_avd.platform, 'machine', return_value=machine):
                self.assertEqual(owned_avd.image_spec()[1], abi)
        with mock.patch.object(owned_avd.platform, 'system', return_value='Windows'):
            with self.assertRaises(owned_avd.InfrastructureError):
                owned_avd.image_spec()


def oracle_mutations():
    path = Path(smoke.__file__)
    before = hashlib.sha256(path.read_bytes()).hexdigest()
    source = path.read_text()
    cases = [
        ('full-window', "end['elapsed_ns'] >= attempt['createdAtElapsedNanos'] + WINDOW_NS", 'True',
         'test_both_cases_require_complete_window'),
        ('negative-no-callback', "len(observed) == (0 if muted else 1)", '(muted or len(observed) == 1)',
         'test_negative_requires_zero_callbacks_and_poster_calls'),
        ('terminal-not-intermediate', "outcomes[0]['outcome'] == outcome", 'True',
         'test_intermediate_verified_posted_then_muted_is_not_positive'),
        ('actual-add-not-metadata', "results[0]['data']['count'] == 1",
         'True', 'test_default_verifier_token_geometry_freshness_and_mock_are_not_overridden'),
        ('default-balanced', "req['data'].get('priority') == CURRENT_PRIORITY", 'True',
         'test_default_verifier_token_geometry_freshness_and_mock_are_not_overridden'),
        ('listener-no-gap', "not any(e['stage'] == 'listener_disconnected' for e in listener)", 'True',
         'test_wrong_android_content_removal_update_duplicate_and_listener_gap_fail'),
        ('real-enter-unique', 'len(enters) == 1', 'len(enters) >= 1',
         'test_typed_stages_are_unique_and_correlated'),
        ('decision-verdict', "decisions[0]['verdict'] == 'VERIFIED'", 'True',
         'test_typed_stages_are_unique_and_correlated'),
        ('outcome-token', "outcomes[0]['token'] == attempt['token']", 'True',
         'test_typed_stages_are_unique_and_correlated'),
        ('muted-cooldown', "before[0]['data'] == after[0]['data'] == {'timestamp': None}", 'True',
         'test_muted_cooldown_write_is_rejected'),
        ('episode-source-time', "if e['data']['stage'] in ('REGISTERED', 'ENTER')", 'if False',
         'test_queued_registration_and_enter_must_originate_in_episode'),
        ('enter-source-time', "            since < e['data']['observed_elapsed_ns'] <= e['elapsed_ns']]",
         '            True]', 'test_real_enter_uses_source_time_not_drain_time'),
    ]
    results = []
    module = sys.modules[__name__]
    for name, find, replace, test in cases:
        if source.count(find) != 1:
            raise AssertionError('mutation target missing: ' + name)
        mutant = types.ModuleType('smoke_mutant')
        mutant.__file__ = str(path)
        exec(compile(source.replace(find, replace), str(path), 'exec'), mutant.__dict__)
        outcome = unittest.TestResult()
        with mock.patch.object(module, 'smoke', mutant):
            unittest.TestSuite([EpisodeTests('test_positive_and_causally_active_muted_control'),
                                EpisodeTests(test)]).run(outcome)
        results.append({'mutation': name, 'detected': bool(outcome.failures) and not outcome.errors and
                        all(test in case.id() for case, _ in outcome.failures)})
    return {'status': 'PASS' if all(r['detected'] for r in results) else 'FAIL', 'mutations': results,
            'source_unchanged': hashlib.sha256(path.read_bytes()).hexdigest() == before}


class MutationTests(unittest.TestCase):
    def test_actual_oracle_mutations_fail_with_passing_controls(self):
        result = oracle_mutations()
        self.assertEqual(result['status'], 'PASS', json.dumps(result))
        self.assertTrue(result['source_unchanged'])
