import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:sqflite_common_ffi/sqflite_ffi.dart';
import 'package:swipewise/api/database_helper.dart';
import 'package:swipewise/providers/auth_provider.dart';
import 'package:swipewise/providers/data_providers.dart';
import 'package:swipewise/providers/settings_provider.dart';

/// Settings notifiers load their stored value after `build` returns. A scope
/// torn down while that read is in flight (a screen popped, a test ending)
/// must not see the late answer written into a disposed notifier: that throws.
void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  sqfliteFfiInit();

  setUp(() {
    DatabaseHelper.setTestDatabaseFactory(
      () => databaseFactoryFfi.openDatabase(
        inMemoryDatabasePath,
        options: OpenDatabaseOptions(
          version: 1,
          onCreate: (db, _) => DatabaseHelper.bootstrapSchema(db),
        ),
      ),
    );
  });

  tearDown(() async {
    await (await DatabaseHelper().database).close();
    DatabaseHelper.setTestDatabaseFactory(null);
  });

  final loaders = <String, void Function(ProviderContainer)>{
    'includeDebitAccounts': (c) => c.read(includeDebitAccountsProvider),
    'nearbyEnabled': (c) => c.read(nearbyEnabledProvider),
    'nearbyRadius': (c) => c.read(nearbyRadiusProvider),
    'nearbyPlaceTypes': (c) => c.read(nearbyPlaceTypesProvider),
    'dismissedRecurringTips': (c) => c.read(dismissedRecurringTipsProvider),
  };

  for (final MapEntry(:key, :value) in loaders.entries) {
    test('$key: disposed mid-load, the late value is dropped', () async {
      final container = ProviderContainer(
        overrides: [authProvider.overrideWith(_SignedIn.new)],
      );
      value(container);
      // Let the load start its database read, then tear the scope down.
      await Future<void>.delayed(Duration.zero);
      container.dispose();
      // The read completes after this; an unguarded write would throw here.
      await Future<void>.delayed(const Duration(milliseconds: 100));
    });
  }
}

class _SignedIn extends AuthNotifier {
  @override
  AuthState build() => AuthState(isLoggedIn: true, userId: 'u1');
}
