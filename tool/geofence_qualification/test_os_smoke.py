"""Offline oracle controls; these are never reported as Android execution."""

import copy
import hashlib
import json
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
           'deadlineElapsedNanos': created + (dwell * 2 + 120) * 1_000_000_000}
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
        ('verification_request', {'delegate': 'DefaultLocationProvider', 'priority': 102,
                                 'duration_ms': 8000, 'max_age_ms': 15000,
                                 'attempts': {smoke.FENCE: fetching}}, due),
        ('verification_sample', {'sample': fix, 'attempts': {smoke.FENCE: fetching}}, due + 1),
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
            smoke.install(owner, Path('/nowhere/x.apk'), smoke.PACKAGE, 'fixture')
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
                self.assertEqual(smoke.sha(apk), smoke.install(owner, apk, smoke.PACKAGE, 'fixture'))
            self.assertEqual(1, sleep.call_count)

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
                request['data']['priority'] = 100
            elif change == 'token':
                request['data']['attempts'] = {smoke.FENCE: {'token': 99}}
            elif change == 'phase':
                request['data']['attempts'][smoke.FENCE]['phase'] = 'FETCHING_RECHECK'
            elif change == 'geometry':
                fix['lat'] = 0
            elif change == 'stale':
                fix['elapsed_realtime_ns'] -= 16_000_000_000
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
        # Exactly 15 s old is still fresh; one nanosecond older is stale.
        self.assertEqual(run(lambda r, f: f.update(elapsed_realtime_ns=f['observed_elapsed_ns'] - 15_000_000_000))['status'], 'PASS')
        self.assertEqual(run(lambda r, f: f.update(accuracy_m=50))['status'], 'PASS')
        self.assertEqual(run(lambda r, f: f.update(speed_mps=2))['status'], 'PASS')
        for name, edit in {
            'outside_100m': lambda r, f: f.update(lat=f['lat'] + 0.002),
            'future_fix': lambda r, f: f.update(elapsed_realtime_ns=f['observed_elapsed_ns'] + 1),
            'stale_by_1ns': lambda r, f: f.update(elapsed_realtime_ns=f['observed_elapsed_ns'] - 15_000_000_001),
            'accuracy_51m': lambda r, f: f.update(accuracy_m=51),
            'accuracy_zero': lambda r, f: f.update(accuracy_m=0),
            'speed_over_2': lambda r, f: f.update(speed_mps=2.1),
            'negative_speed': lambda r, f: f.update(speed_mps=-1),
            'short_duration': lambda r, f: r['data'].update(duration_ms=7999),
            'wrong_max_age': lambda r, f: r['data'].update(max_age_ms=14999),
            'premature_request': lambda r, f: r.update(elapsed_ns=r['elapsed_ns'] - 1_000_000_001),
        }.items():
            with self.subTest(change=name), self.assertRaises(smoke.SmokeFailure):
                run(edit)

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
            smoke.wait_native(object(), lambda events: False, 5)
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
            events = smoke.wait_native(object(), lambda e: bool(e), 30)
        self.assertEqual(events, [{'stage': 'done'}])
        self.assertEqual(reads, [])


class HostTests(unittest.TestCase):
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
        ('default-balanced', "req['data']['priority'] == 102", 'True',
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
