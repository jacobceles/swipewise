import 'dart:async';

import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:sqflite_common_ffi/sqflite_ffi.dart';
import 'package:swipewise/api/data_repository.dart';
import 'package:swipewise/api/database_helper.dart';
import 'package:swipewise/api/entitlement_client.dart';
import 'package:swipewise/api/settings_repository.dart';
import 'package:swipewise/providers/auth_provider.dart';
import 'package:swipewise/providers/entitlement_provider.dart';

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  sqfliteFfiInit();

  setUp(() async {
    DatabaseHelper.setTestDatabaseFactory(
      () => databaseFactoryFfi.openDatabase(
        inMemoryDatabasePath,
        options: OpenDatabaseOptions(
          onCreate: (db, _) => DatabaseHelper.bootstrapSchema(db),
          version: 1,
        ),
      ),
    );
    final db = await DatabaseHelper().database;
    await db.insert('users', {'id': 'a', 'identifier': 'A'});
    await db.insert('users', {'id': 'b', 'identifier': 'B'});
  });

  tearDown(() async {
    await (await DatabaseHelper().database).close();
    DatabaseHelper.setTestDatabaseFactory(null);
  });

  test(
    "a late answer for the previous user is neither shown nor cached",
    () async {
      final answer = Completer<bool?>();
      final container = ProviderContainer(
        overrides: [
          authProvider.overrideWith(_Auth.new),
          entitlementClientProvider.overrideWithValue(_Client(answer.future)),
        ],
      );
      addTearDown(container.dispose);
      final sub = container.listen(proEntitlementProvider, (_, _) {});
      addTearDown(sub.close);
      await Future<void>.delayed(const Duration(milliseconds: 50));

      // The user switches while user A's answer is still in flight.
      (container.read(authProvider.notifier) as _Auth).switchTo('b');
      answer.complete(true);
      await Future<void>.delayed(const Duration(milliseconds: 100));

      final settings = SettingsRepository(DataRepository());
      expect(container.read(proEntitlementProvider), isFalse);
      expect(await settings.getProCached('a'), isFalse);
    },
  );

  Future<(bool shown, bool cached)> settle({
    required bool? answer,
    required bool cachedBefore,
  }) async {
    final settings = SettingsRepository(DataRepository());
    await settings.setProCached('a', cachedBefore);
    final container = ProviderContainer(
      overrides: [
        authProvider.overrideWith(_Auth.new),
        entitlementClientProvider.overrideWithValue(
          _Client(Future.value(answer)),
        ),
      ],
    );
    addTearDown(container.dispose);
    final sub = container.listen(proEntitlementProvider, (_, _) {});
    addTearDown(sub.close);
    await Future<void>.delayed(const Duration(milliseconds: 100));
    return (
      container.read(proEntitlementProvider),
      await settings.getProCached('a'),
    );
  }

  test('a server yes turns Pro on and is cached', () async {
    expect(await settle(answer: true, cachedBefore: false), (true, true));
  });

  test(
    'an explicit server no downgrades a cached yes, state and cache',
    () async {
      expect(await settle(answer: false, cachedBefore: true), (false, false));
    },
  );

  test(
    'no answer (offline) keeps a cached yes, trusted indefinitely',
    () async {
      expect(await settle(answer: null, cachedBefore: true), (true, true));
    },
  );

  test('without a session it asks nobody, and asks again after signing '
      'in', () async {
    final settings = SettingsRepository(DataRepository());
    await settings.setProCached('a', true);
    final auth = _Auth();
    final client = _Client(Future.value(true));
    final container = ProviderContainer(
      overrides: [
        authProvider.overrideWith(() => auth),
        entitlementClientProvider.overrideWithValue(client),
      ],
    );
    addTearDown(container.dispose);
    container.read(authProvider);
    auth.session(ended: true);
    final shown = <bool>[];
    final sub = container.listen(
      proEntitlementProvider,
      (_, v) => shown.add(v),
    );
    addTearDown(sub.close);
    await Future<void>.delayed(const Duration(milliseconds: 100));
    expect(client._calls, 0);
    expect(shown, [true], reason: 'the cached yes still counts');

    auth.session(ended: false);
    await Future<void>.delayed(const Duration(milliseconds: 100));
    expect(client._calls, 1);
    expect(shown, [true], reason: 'no flicker through free');
  });

  test('no answer and no cache stays free', () async {
    expect(await settle(answer: null, cachedBefore: false), (false, false));
  });
}

class _Auth extends AuthNotifier {
  @override
  AuthState build() =>
      AuthState(isLoggedIn: true, userId: 'a', email: 'a@example.com');

  void session({required bool ended}) =>
      state = state.copyWith(needsSignIn: ended);

  void switchTo(String id) =>
      state = AuthState(isLoggedIn: true, userId: id, email: '$id@example.com');
}

class _Client extends EntitlementClient {
  _Client(this._first);
  final Future<bool?> _first;
  var _calls = 0;

  /// The first call is user A's slow answer; later calls (user B) say "free".
  @override
  Future<bool?> isPro() => _calls++ == 0 ? _first : Future.value(false);
}
