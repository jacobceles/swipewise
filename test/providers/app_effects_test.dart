import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:go_router/go_router.dart';
import 'package:material_ui/material_ui.dart';
import 'package:sqflite_common_ffi/sqflite_ffi.dart';
import 'package:swipewise/api/catalog_loader.dart';
import 'package:swipewise/api/database_helper.dart';
import 'package:swipewise/main.dart';
import 'package:swipewise/providers/app_effects.dart';
import 'package:swipewise/providers/auth_provider.dart';
import 'package:swipewise/providers/data_providers.dart';
import 'package:swipewise/providers/entitlement_provider.dart';
import 'package:swipewise/providers/popular_banks_cache_provider.dart';
import 'package:swipewise/router.dart';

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
  });

  tearDown(() async {
    await (await DatabaseHelper().database).close();
    DatabaseHelper.setTestDatabaseFactory(null);
  });

  testWidgets(
    'popular banks refresh once per Pro user, not on every app rebuild',
    (tester) async {
      _refreshes = 0;
      final container = ProviderContainer(
        overrides: [
          authProvider.overrideWith(_Auth.new),
          proEntitlementProvider.overrideWith(_Pro.new),
          popularBanksCacheProvider.overrideWith(_CountingCache.new),
          // Not under test here, and its inputs read the database.
          geofenceBootstrapProvider.overrideWith((_) {}),
          catalogReadyProvider.overrideWith(
            (_) async => CatalogLoadResult.upToDate,
          ),
          routerProvider.overrideWith(
            (_) => GoRouter(
              routes: [GoRoute(path: '/', builder: (_, _) => const SizedBox())],
            ),
          ),
        ],
      );
      addTearDown(container.dispose);
      await tester.pumpWidget(
        UncontrolledProviderScope(
          container: container,
          child: const SwipeWiseApp(),
        ),
      );
      await tester.pump();
      expect(_refreshes, 1, reason: 'cold start with a Pro user');

      // Rebuild the root widget several times; nothing relevant changed.
      for (var i = 0; i < 3; i++) {
        container.invalidate(routerProvider);
        await tester.pump();
        await tester.pump();
      }
      expect(_refreshes, 1, reason: 'rebuilds must not refresh');

      // A different user becoming current is a real transition.
      (container.read(authProvider.notifier) as _Auth).switchTo('b');
      await tester.pump();
      expect(_refreshes, 2);

      // Losing Pro, then regaining it, is one more.
      container.read(proEntitlementProvider.notifier).state = false;
      await tester.pump();
      expect(_refreshes, 2);
      container.read(proEntitlementProvider.notifier).state = true;
      await tester.pump();
      expect(_refreshes, 3);

      await tester.pumpWidget(const SizedBox());
    },
  );
}

class _Auth extends AuthNotifier {
  @override
  AuthState build() => AuthState(isLoggedIn: true, userId: 'a');

  void switchTo(String id) => state = AuthState(isLoggedIn: true, userId: id);
}

class _Pro extends ProEntitlementNotifier {
  @override
  bool build() => true;
}

var _refreshes = 0;

class _CountingCache extends PopularBanksCacheNotifier {
  @override
  Map<String, Map<String, dynamic>> build() => const {};

  @override
  Future<void> refresh() async => _refreshes++;
}
