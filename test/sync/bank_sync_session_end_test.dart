import 'dart:convert';

import 'package:firebase_core/firebase_core.dart';
// ignore: depend_on_referenced_packages
import 'package:firebase_auth_platform_interface/firebase_auth_platform_interface.dart';
// ignore: depend_on_referenced_packages
import 'package:firebase_core_platform_interface/test.dart';
import 'package:flutter/services.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:http/http.dart' as http;
import 'package:http/testing.dart';
import 'package:sqflite_common_ffi/sqflite_ffi.dart';
import 'package:swipewise/api/account_api.dart';
import 'package:swipewise/api/data_repository.dart';
import 'package:swipewise/api/database_helper.dart';
import 'package:swipewise/api/settings_repository.dart';
import 'package:swipewise/api/sophtron_auth_service.dart';
import 'package:swipewise/providers/auth_provider.dart';
import 'package:swipewise/providers/bank_sync_provider.dart';
import 'package:swipewise/providers/entitlement_provider.dart';

import '../support/auth_fakes.dart';
import '../support/entitlement_fakes.dart';

/// A sign-out or deletion that fails after all leaves the account here: the
/// sync it stopped must then have left every bank as it was.
void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  sqfliteFfiInit();
  final firebase = FakeFirebase();
  const crashlytics = MethodChannel('plugins.flutter.io/firebase_crashlytics');
  final messenger =
      TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
  late Database db;
  late SettingsRepository settings;
  late List<String> crashReports;

  setUpAll(() async {
    setupFirebaseCoreMocks();
    await Firebase.initializeApp();
    FirebaseAuthPlatform.instance = firebase;
  });

  setUp(() async {
    SophtronConfig.debugConfigured = true;
    DatabaseHelper.setTestDatabaseFactory(
      () => databaseFactoryFfi.openDatabase(
        inMemoryDatabasePath,
        options: OpenDatabaseOptions(
          version: 1,
          onConfigure: DatabaseHelper.configureForTesting,
          onCreate: (db, _) => DatabaseHelper.bootstrapSchema(db),
        ),
      ),
    );
    db = await DatabaseHelper().database;
    settings = SettingsRepository(DataRepository());
    await db.insert('users', {
      'id': 'uid',
      'identifier': 'A',
      'email': 'a@example.com',
      'first_sync_completed_at': '2020-01-01 00:00:00',
    });
    firebase.user = fakeUser('uid', 'a@example.com');
    crashReports = [];
    messenger.setMockMethodCallHandler(crashlytics, (call) async {
      crashReports.add(call.method);
      return null;
    });
  });

  tearDown(() async {
    messenger.setMockMethodCallHandler(crashlytics, null);
    SophtronConfig.debugConfigured = null;
    await db.close();
    DatabaseHelper.setTestDatabaseFactory(null);
  });

  Future<void> seedBank(
    String id, {
    String? syncedAt = '2020-01-02 00:00:00',
    String status = 'ok',
  }) async {
    await db.insert('bank_connections', {
      'user_institution_id': id,
      'user_id': 'uid',
      'member_id': id,
      'institution_id': 'i-$id',
      'institution_name': 'Bank $id',
      'last_synced_at': syncedAt,
      'last_sync_status': status,
      'created_at': '2020-01-01 00:00:00',
    });
    await db.insert('cards', {
      'id': 'bank:i-$id:1234:card',
      'user_id': 'uid',
      'source': 'bank',
      'name': 'Card $id',
      'last_four': '1234',
      'institution_id': 'i-$id',
      'member_id': id,
    });
    // Not due for a refresh, unless the sync is forced.
    await settings.setMemberRefreshedAt('uid', id, DateTime.now().toUtc());
  }

  Future<String> rows() async => jsonEncode([
    for (final table in ['bank_connections', 'cards', 'transactions'])
      await db.query(table, orderBy: 'rowid'),
    await db.query(
      'settings',
      where: "key NOT LIKE 'member_refresh%'",
      orderBy: 'key',
    ),
    await db.query('users'),
  ]);

  Map<String, String> member(String id, {String? bank, DateTime? modified}) => {
    'MemberID': id,
    'InstitutionID': 'i-${bank ?? id}',
    'LastModified': (modified ?? DateTime(2020)).toIso8601String(),
  };

  /// Syncs as the app does. The [nth] request that matches [endAt] is the one
  /// during which the session ends; it still answers, or fails with [status].
  Future<ProviderContainer> syncUntil(
    String endAt, {
    required List<Map<String, String>> members,
    int nth = 1,
    int status = 200,
    bool force = false,
    String? waitFor,
    Set<String> noAccounts = const {},
  }) async {
    var matched = 0;
    var after = 0;
    final client = MockClient((request) async {
      final path = request.url.path.split('/aggregator/').last;
      if (matched >= nth) after++;
      if (matched < nth &&
          RegExp(endAt).hasMatch('${request.method} $path') &&
          ++matched == nth) {
        AccountApi.endedSessions++;
        return http.Response('{}', status);
      }
      final id = RegExp(r'embers/([^/]+)/accounts').firstMatch(path)?.group(1);
      return http.Response(
        jsonEncode(switch (path) {
          _ when path.endsWith('/members') => members,
          _ when path.startsWith('Institution/') => {
            'InstitutionName':
                'Bank ${(jsonDecode(request.body) as Map)['InstitutionID'].toString().substring(2)}',
          },
          _ when path.startsWith('v2/job/bad') => {
            'SuccessFlag': false,
            'LastStatus': 'Completed',
            'LastStep': 'x',
          },
          _ when path.startsWith('v2/job/') => {'JobID': 'j'},
          _ when path.endsWith('/aggregate') => {'JobID': 'j'},
          _ when id != null && !noAccounts.contains(id) => [
            {
              'depositAccount': {
                'accountId': 'a-$id',
                'accountNumberDisplay': 'xxxx1234',
                'accountType': 'Credit_Card',
                'nickname': 'Card',
              },
            },
          ],
          _ => <Object>[],
        }),
        200,
      );
    });
    final container = ProviderContainer(
      overrides: [
        authProvider.overrideWith(_Auth.new),
        proEntitlementProvider.overrideWith(ProUser.new),
      ],
    );
    addTearDown(container.dispose);
    final watch = Stopwatch()..start();
    await http.runWithClient(() async {
      final notifier = container.read(bankSyncProvider.notifier);
      await notifier.runSync(waitForMemberId: waitFor, forceRefresh: force);
    }, () => client);
    expect(matched, nth, reason: 'the request that ends it');
    // Only what the other banks (four at a time) had already sent.
    expect(after, lessThan(4));
    // Not the 30 s that a loop goes on trying.
    expect(watch.elapsed, lessThan(const Duration(seconds: 15)));
    return container;
  }

  /// Ended quietly: no error, no crash report, no time of a last sync.
  Future<void> expectQuiet(ProviderContainer container) async {
    expect(container.read(bankSyncProvider).hasError, isFalse);
    expect(crashReports, isEmpty);
    expect(await settings.getLastSyncAt('uid'), isNull);
    expect(
      await db.query('api_circuit_breakers'),
      everyElement(containsPair('failure_count', 0)),
    );
    final run = (await db.query('sync_runs')).single;
    expect((run['outcome'], run['error_count']), ('cancelled', 0));
  }

  final five = ['1', '2', '3', '4', '5'];
  final old = DateTime(2020);

  for (final (moment, endAt, nth, force) in [
    ('the list of banks', r'GET .*/members$', 1, false),
    ('a bank name', 'POST Institution', 3, false),
    ('the first accounts', 'GET .*/accounts', 1, false),
    ('the first transactions', 'GET .*/transactions', 1, false),
    ('a refresh', 'POST .*/aggregate', 1, true),
    ('waiting for a refresh', 'GET v2/job/', 1, true),
  ]) {
    test('ending during $moment leaves every bank as it was', () async {
      for (final id in five) {
        await seedBank(id, status: id == '2' ? 'stale' : 'ok');
      }
      final before = await rows();
      final container = await syncUntil(
        endAt,
        nth: nth,
        force: force,
        members: [for (final id in five) member(id)],
      );
      expect(await rows(), before);
      await expectQuiet(container);
    });
  }

  test('ending during a retry leaves every bank as it was', () async {
    for (final id in five) {
      await seedBank(id);
    }
    final before = await rows();
    // The server fails, the client waits and asks again.
    final container = await syncUntil(
      'GET .*/accounts',
      status: 503,
      members: [for (final id in five) member(id)],
    );
    expect(await rows(), before);
    await expectQuiet(container);
  });

  test('ending in the middle keeps the banks that were done, and touches no '
      'other', () async {
    for (final id in five) {
      await seedBank(id);
    }
    final before = await db.query('bank_connections');
    final container = await syncUntil(
      r'GET .*/Members/5/accounts',
      members: [for (final id in five) member(id)],
    );
    final after = await db.query('bank_connections');
    expect(after.last, before.last);
    expect(after.map((r) => r['last_sync_status']), everyElement('ok'));
    expect(after.first['last_synced_at'], isNot('2020-01-02 00:00:00'));
    await expectQuiet(container);
  });

  test('ending while a new bank is awaited stops the wait', () async {
    await seedBank('1');
    final before = await rows();
    final container = await syncUntil(
      r'GET .*/members$',
      nth: 2,
      waitFor: 'new',
      members: [member('1')],
    );
    expect(await rows(), before);
    await expectQuiet(container);
  });

  // A bank the list no longer has is dropped only by a sync that goes on.
  for (final (what, endAt, nth) in [
    ('comparing two logins', 'GET .*/accounts', 1),
    ('removing a repeated login', 'DELETE', 1),
  ]) {
    test('ending while $what drops no bank and adds none', () async {
      await seedBank('1');
      await seedBank('gone');
      final before = await rows();
      final container = await syncUntil(
        endAt,
        nth: nth,
        members: [
          member('1', modified: old),
          member(
            'again',
            bank: '1',
            modified: old.add(const Duration(days: 1)),
          ),
        ],
      );
      expect(await rows(), before);
      await expectQuiet(container);
    });
  }

  test('ending while a leftover link is removed drops no bank', () async {
    await seedBank('gone');
    final before = await rows();
    final container = await syncUntil(
      'DELETE',
      members: [
        {
          ...member('leftover', modified: DateTime.now()),
          // The sandbox bank: the sync asks nothing more about it.
          'InstitutionID': '8d0d9991-5e35-4b82-afa4-e93695e5ca7d',
        },
      ],
    );
    expect(await rows(), before);
    await expectQuiet(container);
  });

  test('ending while an abandoned link is removed keeps it', () async {
    await seedBank('1', syncedAt: null);
    final before = await rows();
    final container = await syncUntil(
      'DELETE',
      noAccounts: {'1'},
      members: [member('1')],
    );
    expect(await rows(), before);
    await expectQuiet(container);
  });

  test('ending while an earlier refresh is looked up keeps it', () async {
    await seedBank('1');
    await settings.setMemberRefreshJobId('uid', '1', 'earlier');
    final container = await syncUntil(
      'GET v2/job/earlier',
      members: [member('1')],
    );
    expect(await settings.getMemberRefreshJobId('uid', '1'), 'earlier');
    await expectQuiet(container);
  });

  test(
    "a new bank keeps its one retry when the session ends before it",
    () async {
      await seedBank('1', syncedAt: null);
      await settings.setMemberRefreshJobId('uid', '1', 'bad');
      final container = await syncUntil(
        'POST .*/aggregate',
        members: [member('1')],
      );
      expect(await settings.getMemberFirstJobRetried('uid', '1'), isFalse);
      final bank = (await db.query('bank_connections')).single;
      expect(bank['last_sync_status'], 'ok');
      await expectQuiet(container);
    },
  );

  test('a sync still waiting for its turn never starts', () async {
    await seedBank('1');
    final before = await rows();
    final container = ProviderContainer(
      overrides: [
        authProvider.overrideWith(_Auth.new),
        proEntitlementProvider.overrideWith(ProUser.new),
      ],
    );
    addTearDown(container.dispose);
    var requests = 0;
    await http.runWithClient(
      () async {
        final release = await container.read(bankDataLockProvider).acquire();
        final run = container.read(bankSyncProvider.notifier).runSync();
        AccountApi.endedSessions++;
        release();
        await run;
      },
      () => MockClient((_) async {
        requests++;
        return http.Response('[]', 200);
      }),
    );
    expect(requests, 0);
    expect(await rows(), before);
    await expectQuiet(container);
  });
}

class _Auth extends AuthNotifier {
  @override
  AuthState build() =>
      AuthState(isLoggedIn: true, userId: 'uid', email: 'a@example.com');
}
