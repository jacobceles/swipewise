"""Drift guard: the smoke oracle's constants must equal the app source they mirror.

Each check reads the real file. A name that is missing or ambiguous fails; nothing is skipped, so a
rule change in the app breaks this test instead of silently breaking the smoke test.
"""

import re
import unittest
from pathlib import Path

from geofence_qualification import os_smoke as smoke

ROOT = Path(__file__).resolve().parents[2]
ARRIVAL = ROOT / 'android/app/src/main/kotlin/com/appsoflife/swipewise'
SETTINGS = ROOT / 'lib/api/settings_repository.dart'


def kotlin_const(text, name):
    """The value of `const val NAME = <number>`, with `_` separators and an optional `L` suffix stripped."""
    found = re.findall(r'\bconst\s+val\s+' + name + r'\s*=\s*([\d_]+)L?\b', text)
    if len(found) != 1:
        raise AssertionError(f'{name}: expected exactly one const val, found {len(found)}')
    return int(found[0].replace('_', ''))


def dart_dwell(text, category):
    """The value of `'<category>': <seconds>` inside `defaultDwellSeconds = { ... };`."""
    block = re.search(r'defaultDwellSeconds\s*=\s*\{(.*?)\};', text, re.S)
    if block is None:
        raise AssertionError('defaultDwellSeconds map not found')
    found = re.findall(r"'" + re.escape(category) + r"':\s*(\d+)", block.group(1))
    if len(found) != 1:
        raise AssertionError(f'{category}: expected exactly one dwell entry, found {len(found)}')
    return int(found[0])


def read(path):
    return path.read_text(encoding='utf-8')


class ContractTests(unittest.TestCase):
    def test_the_guard_fails_when_a_name_is_missing_or_ambiguous(self):
        with self.assertRaises(AssertionError):
            kotlin_const('const val OTHER = 1', 'MISSING')
        with self.assertRaises(AssertionError):
            kotlin_const('const val X = 1\nconst val X = 2', 'X')
        with self.assertRaises(AssertionError):
            dart_dwell("defaultDwellSeconds = {'Gas': 10};", 'Dining')

    def test_dining_and_gas_dwell_are_the_app_defaults(self):
        settings = read(SETTINGS)
        self.assertEqual(smoke.DWELL_SECONDS, dart_dwell(settings, 'Dining'))
        self.assertEqual(smoke.GAS_DWELL_SECONDS, dart_dwell(settings, 'Gas'))

    def test_current_location_request_matches_the_app(self):
        fresh = read(ARRIVAL / 'FreshLocationAcquisition.kt')
        policy = read(ARRIVAL / 'ArrivalPolicy.kt')
        self.assertEqual(smoke.CURRENT_BUDGET_MS, kotlin_const(fresh, 'CURRENT_BUDGET_MS'))
        self.assertEqual(smoke.CURRENT_MAX_AGE_MS, kotlin_const(policy, 'MAX_IN_FENCE_FIX_AGE_MS'))
        self.assertEqual(smoke.FIX_BUDGET_SECONDS * 1000, kotlin_const(policy, 'FIX_BUDGET_MS'))

    def test_attempt_deadline_matches_the_app(self):
        alarms = read(ARRIVAL / 'DwellAlarms.kt')
        receiver = read(ARRIVAL / 'DwellCheckReceiver.kt')
        self.assertEqual(smoke.MIN_RECHECK_BUDGET_SECONDS, kotlin_const(alarms, 'MIN_RECHECK_BUDGET_SECONDS'))
        self.assertEqual(smoke.LATE_ALARM_SLACK_SECONDS, kotlin_const(alarms, 'LATE_ALARM_SLACK_SECONDS'))
        self.assertEqual(smoke.OVERDUE_GRACE_SECONDS * 1_000_000_000, kotlin_const(alarms, 'OVERDUE_GRACE_NANOS'))
        self.assertEqual(smoke.RECHECK_BUDGET_SECONDS, kotlin_const(receiver, 'SPARSE_RECHECK_SECONDS'))
        # The formula itself: a changed shape breaks the harness's arithmetic even if each constant holds.
        self.assertRegex(alarms, r'dwellSeconds \+ maxOf\(dwellSeconds, MIN_RECHECK_BUDGET_SECONDS,\s*'
                                 r'DwellCheckReceiver\.recheckBudgetSeconds\(meta, nextDoor\)\)\s*\+ LATE_ALARM_SLACK_SECONDS')
        self.assertEqual(160, smoke.ATTEMPT_LIFE_SECONDS)  # the app's current attempt life, pinned
