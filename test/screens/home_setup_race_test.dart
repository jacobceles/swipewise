import 'dart:convert';

import 'package:flutter/services.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:google_fonts/google_fonts.dart';
import 'package:material_ui/material_ui.dart';
import 'package:sqflite_common_ffi/sqflite_ffi.dart';
import 'package:swipewise/api/catalog_loader.dart';
import 'package:swipewise/api/data_repository.dart';
import 'package:swipewise/api/database_helper.dart';
import 'package:swipewise/api/settings_repository.dart';
import 'package:swipewise/models/card.dart';
import 'package:swipewise/providers/activation_reminder_provider.dart';
import 'package:swipewise/providers/auth_provider.dart';
import 'package:swipewise/providers/backup_provider.dart';
import 'package:swipewise/providers/bank_sync_provider.dart';
import 'package:swipewise/providers/data_providers.dart';
import 'package:swipewise/providers/entitlement_provider.dart';
import 'package:swipewise/providers/nearby_providers.dart';
import 'package:swipewise/providers/payment_reminder_provider.dart';
import 'package:swipewise/providers/settings_provider.dart';
import 'package:swipewise/screens/home_screen.dart';
import 'package:swipewise/screens/onboarding/setup_flow.dart';
import 'package:swipewise/screens/profile/diagnostics_page.dart';
import 'package:swipewise/screens/widgets/nearby_stores_view.dart';
import 'package:swipewise/theme/app_theme.dart';

import '../support/entitlement_fakes.dart';
import '../support/nearby_fakes.dart' show noStores;

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  sqfliteFfiInit();
  setUpAll(() => GoogleFonts.config.allowRuntimeFetching = false);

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
    await db.insert('users', {'id': 'u1', 'identifier': 'Test'});
    final messenger =
        TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
    messenger.setMockMethodCallHandler(
      const MethodChannel('flutter.baseflow.com/permissions/methods'),
      (_) async => 1,
    );
    messenger.setMockMethodCallHandler(
      const MethodChannel('flutter.baseflow.com/geolocator'),
      (call) async => call.method == 'checkPermission' ? 3 : 0,
    );
  });

  tearDown(() async {
    await (await DatabaseHelper().database).close();
    DatabaseHelper.setTestDatabaseFactory(null);
  });

  testWidgets('a delayed first-card offer does not repeat completed setup', (
    tester,
  ) async {
    final navigator = GlobalKey<NavigatorState>();
    var wallet = <CardSummary>[];
    final container = ProviderContainer(
      overrides: [
        authProvider.overrideWith(_Guest.new),
        proEntitlementProvider.overrideWith(FreeUser.new),
        backupSupportedProvider.overrideWithValue(false),
        walletBackupControllerProvider.overrideWithValue(_NoBackup()),
        paymentReminderControllerProvider.overrideWithValue(
          _NoPaymentReminders(),
        ),
        activationReminderControllerProvider.overrideWithValue(
          _NoActivationReminders(),
        ),
        catalogReadyProvider.overrideWith(
          (_) async => CatalogLoadResult.upToDate,
        ),
        categoryTilesProvider.overrideWith((_) async => []),
        brandTilesProvider.overrideWith((_) async => []),
        nearbyMerchantsProvider.overrideWith((_) async => noStores),
        alertChecksProvider.overrideWith((_) async => {}),
        locationReducedAccuracyProvider.overrideWith((_) async => false),
        cardsProvider.overrideWith((ref) async => wallet),
      ],
    );
    addTearDown(container.dispose);
    await tester.pumpWidget(
      UncontrolledProviderScope(
        container: container,
        child: MaterialApp(
          navigatorKey: navigator,
          theme: darkTheme(),
          home: const HomeScreen(),
        ),
      ),
    );
    addTearDown(() async {
      await tester.pumpWidget(const SizedBox.shrink());
      await tester.pump(const Duration(seconds: 1));
    });
    for (
      var i = 0;
      i < 30 && !container.read(permissionGateCompleteProvider);
      i++
    ) {
      await tester.runAsync(() async {
        await Future<void>.delayed(const Duration(milliseconds: 10));
      });
      await tester.pump();
    }
    expect(container.read(permissionGateCompleteProvider), isTrue);

    // A first card arrives while another route is covering Home. The offer
    // must wait, then re-check whether that route already completed setup.
    navigator.currentState!.push(
      MaterialPageRoute<void>(
        builder: (_) => const Scaffold(body: Text('Setup in progress')),
      ),
    );
    await tester.pump(const Duration(milliseconds: 400));
    wallet = [
      CardSummary(
        cardId: 'x',
        source: 'manual',
        name: 'Test',
        txCount: 0,
        balance: 0,
      ),
    ];
    container.invalidate(cardsProvider);
    await tester.pump();
    await tester.runAsync(() async {
      await Future<void>.delayed(const Duration(milliseconds: 100));
      await SettingsRepository(DataRepository()).setPermissionsAsked('u1');
    });
    navigator.currentState!.pop();
    await tester.pump(const Duration(milliseconds: 800));
    await tester.runAsync(() async {
      await Future<void>.delayed(const Duration(milliseconds: 100));
    });
    await tester.pump();
    expect(find.byType(SetupFlow), findsNothing);
  });

  // The alert can open its sheet over a pushed page and another tab; "Not
  // listed?" must land on Advisor's nearby stores, not under that page.
  testWidgets('Not listed? leaves pushed pages for the nearby stores list', (
    tester,
  ) async {
    final navigator = GlobalKey<NavigatorState>();
    String? pending;
    var countryLooks = 0;
    final messenger =
        TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
    const geofence = MethodChannel('com.appsoflife/geofence');
    messenger.setMockMethodCallHandler(geofence, (call) async {
      if (call.method != 'consumePendingMerchant') return null;
      final value = pending;
      pending = null;
      return value;
    });
    addTearDown(() => messenger.setMockMethodCallHandler(geofence, null));
    final container = ProviderContainer(
      overrides: [
        authProvider.overrideWith(_Guest.new),
        proEntitlementProvider.overrideWith(FreeUser.new),
        advisorViewProvider.overrideWith(_CategoriesView.new),
        currentCountryProvider.overrideWith((ref) async {
          countryLooks++;
          await ref.watch(hereProvider.future);
          return null;
        }),
        nearbyEnabledProvider.overrideWith(_NearbyOff.new),
        backupSupportedProvider.overrideWithValue(false),
        walletBackupControllerProvider.overrideWithValue(_NoBackup()),
        paymentReminderControllerProvider.overrideWithValue(
          _NoPaymentReminders(),
        ),
        activationReminderControllerProvider.overrideWithValue(
          _NoActivationReminders(),
        ),
        catalogReadyProvider.overrideWith(
          (_) async => CatalogLoadResult.upToDate,
        ),
        categoryTilesProvider.overrideWith((_) async => []),
        brandTilesProvider.overrideWith((_) async => []),
        nearbyMerchantsProvider.overrideWith((_) async => noStores),
        alertChecksProvider.overrideWith((_) async => {}),
        locationReducedAccuracyProvider.overrideWith((_) async => false),
        cardsProvider.overrideWith((ref) async => []),
      ],
    );
    addTearDown(container.dispose);
    await tester.pumpWidget(
      UncontrolledProviderScope(
        container: container,
        child: MaterialApp(
          navigatorKey: navigator,
          theme: darkTheme(),
          home: const HomeScreen(),
        ),
      ),
    );
    addTearDown(() async {
      await tester.pumpWidget(const SizedBox.shrink());
      await tester.pump(const Duration(seconds: 1));
    });
    for (
      var i = 0;
      i < 30 && !container.read(permissionGateCompleteProvider);
      i++
    ) {
      await tester.runAsync(() async {
        await Future<void>.delayed(const Duration(milliseconds: 10));
      });
      await tester.pump();
    }
    await tester.tap(find.text('Cards'));
    await tester.pump();
    navigator.currentState!.push(
      MaterialPageRoute<void>(
        builder: (_) => const Scaffold(body: Text('A pushed page')),
      ),
    );
    await tester.pump(const Duration(milliseconds: 400));

    pending = jsonEncode({
      'version': 1,
      'confidence': 'resolved',
      'options': [
        {'merchant_id': 'a', 'name': 'Store A'},
        {'merchant_id': 'b', 'name': 'Store B'},
      ],
    });
    final looksBefore = countryLooks;
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.inactive);
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 400));
    expect(
      countryLooks,
      greaterThan(looksBefore),
      reason: 'a border may have been crossed while the app was away',
    );
    expect(find.text('Store B'), findsOneWidget);
    expect(find.byType(NearbyStoresView), findsNothing);

    await tester.tap(find.text('Not listed? See all nearby stores'));
    await tester.pump();
    await tester.pump(const Duration(seconds: 1));
    expect(find.text('A pushed page'), findsNothing);
    expect(find.text('Store B'), findsNothing);
    expect(find.byType(NearbyStoresView), findsOneWidget);

    // Drain the sqflite timers the screens' database reads armed.
    await tester.runAsync(
      () => Future<void>.delayed(const Duration(milliseconds: 300)),
    );
    await tester.pumpWidget(const SizedBox.shrink());
    await tester.pump(const Duration(seconds: 30));
  });

  testWidgets('a launch restore from a newer build says to update', (
    tester,
  ) async {
    final container = ProviderContainer(
      overrides: [
        authProvider.overrideWith(_Guest.new),
        proEntitlementProvider.overrideWith(FreeUser.new),
        backupSupportedProvider.overrideWithValue(false),
        walletBackupControllerProvider.overrideWithValue(
          _NoBackup(RestoreOutcome.needsAppUpdate),
        ),
        paymentReminderControllerProvider.overrideWithValue(
          _NoPaymentReminders(),
        ),
        activationReminderControllerProvider.overrideWithValue(
          _NoActivationReminders(),
        ),
        catalogReadyProvider.overrideWith(
          (_) async => CatalogLoadResult.upToDate,
        ),
        categoryTilesProvider.overrideWith((_) async => []),
        brandTilesProvider.overrideWith((_) async => []),
        nearbyMerchantsProvider.overrideWith((_) async => noStores),
        alertChecksProvider.overrideWith((_) async => {}),
        locationReducedAccuracyProvider.overrideWith((_) async => false),
        cardsProvider.overrideWith((ref) async => []),
      ],
    );
    addTearDown(container.dispose);
    await tester.pumpWidget(
      UncontrolledProviderScope(
        container: container,
        child: MaterialApp(theme: darkTheme(), home: const HomeScreen()),
      ),
    );
    addTearDown(() async {
      await tester.pumpWidget(const SizedBox.shrink());
      await tester.pump(const Duration(seconds: 1));
    });
    for (
      var i = 0;
      i < 30 && !container.read(permissionGateCompleteProvider);
      i++
    ) {
      await tester.runAsync(() async {
        await Future<void>.delayed(const Duration(milliseconds: 10));
      });
      await tester.pump();
    }
    expect(find.text('Update the app to restore this backup.'), findsOneWidget);
  });

  testWidgets('Home never raises alert reports, even when the recorder fails', (
    tester,
  ) async {
    // The geofence channel is not mocked here, so starting diagnostics fails.
    // Alert reports are only raised in setup and on their own page.
    final container = ProviderContainer(
      overrides: [
        authProvider.overrideWith(_Guest.new),
        proEntitlementProvider.overrideWith(FreeUser.new),
        backupSupportedProvider.overrideWithValue(false),
        walletBackupControllerProvider.overrideWithValue(_NoBackup()),
        paymentReminderControllerProvider.overrideWithValue(
          _NoPaymentReminders(),
        ),
        activationReminderControllerProvider.overrideWithValue(
          _NoActivationReminders(),
        ),
        catalogReadyProvider.overrideWith(
          (_) async => CatalogLoadResult.upToDate,
        ),
        categoryTilesProvider.overrideWith((_) async => []),
        brandTilesProvider.overrideWith((_) async => []),
        nearbyMerchantsProvider.overrideWith((_) async => noStores),
        alertChecksProvider.overrideWith((_) async => {}),
        locationReducedAccuracyProvider.overrideWith((_) async => false),
        cardsProvider.overrideWith((ref) async => []),
      ],
    );
    addTearDown(container.dispose);
    await tester.pumpWidget(
      UncontrolledProviderScope(
        container: container,
        child: MaterialApp(theme: darkTheme(), home: const HomeScreen()),
      ),
    );
    addTearDown(() async {
      await tester.pumpWidget(const SizedBox.shrink());
      await tester.pump(const Duration(seconds: 1));
    });
    for (var i = 0; i < 60; i++) {
      await tester.runAsync(() async {
        await Future<void>.delayed(const Duration(milliseconds: 10));
      });
      await tester.pump();
    }
    expect(container.read(permissionGateCompleteProvider), isTrue);
    expect(find.textContaining('Alert reports'), findsNothing);
    expect(find.textContaining('Improve store alerts'), findsNothing);
  });

  testWidgets("Profile shows setup's answer about alert reports at once", (
    tester,
  ) async {
    await tester.binding.setSurfaceSize(const Size(400, 900));
    addTearDown(() => tester.binding.setSurfaceSize(null));
    const channel = MethodChannel('com.appsoflife/geofence');
    final messenger =
        TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
    var sharing = true; // Android's default until the question is answered.
    messenger.setMockMethodCallHandler(channel, (call) async {
      if (!call.method.startsWith('diagnostics.')) return null;
      if (call.method == 'diagnostics.setSharing') {
        sharing = call.arguments['enabled'] as bool;
      }
      return {
        'sharingPreference': sharing,
        'disclosureRequired': false,
        'effectiveCollection': false,
        'blockedReason': 'off',
        'pendingAttempts': 0,
        'pendingReports': 0,
        'deletionReceipts': 0,
        'deletionStatus': 'idle',
        'lastUpload': {
          'state': 'idle',
          'finishedAt': null,
          'failureReason': null,
        },
      };
    });
    addTearDown(() => messenger.setMockMethodCallHandler(channel, null));
    await tester.runAsync(
      () => SettingsRepository(DataRepository()).setSetupPending('u1', true),
    );
    final container = ProviderContainer(
      overrides: [
        authProvider.overrideWith(_Guest.new),
        proEntitlementProvider.overrideWith(FreeUser.new),
        backupSupportedProvider.overrideWithValue(false),
        walletBackupControllerProvider.overrideWithValue(_NoBackup()),
        paymentReminderControllerProvider.overrideWithValue(
          _NoPaymentReminders(),
        ),
        activationReminderControllerProvider.overrideWithValue(
          _NoActivationReminders(),
        ),
        catalogReadyProvider.overrideWith(
          (_) async => CatalogLoadResult.upToDate,
        ),
        categoryTilesProvider.overrideWith((_) async => []),
        brandTilesProvider.overrideWith((_) async => []),
        nearbyMerchantsProvider.overrideWith((_) async => noStores),
        alertChecksProvider.overrideWith((_) async => {}),
        locationReducedAccuracyProvider.overrideWith((_) async => false),
        cardsProvider.overrideWith((ref) async => []),
      ],
    );
    addTearDown(container.dispose);
    // As Profile's row does behind setup.
    container.listen(diagnosticsSharingProvider, (_, _) {});
    await tester.pumpWidget(
      UncontrolledProviderScope(
        container: container,
        child: MaterialApp(theme: darkTheme(), home: const HomeScreen()),
      ),
    );
    addTearDown(() async {
      await tester.pumpWidget(const SizedBox.shrink());
      await tester.pump(const Duration(seconds: 1));
    });
    Future<void> settle(bool Function() done) async {
      for (var i = 0; i < 60 && !done(); i++) {
        await tester.runAsync(
          () => Future<void>.delayed(const Duration(milliseconds: 10)),
        );
        await tester.pump(const Duration(milliseconds: 50));
      }
      expect(done(), isTrue);
    }

    final no = find.text('Not now').hitTestable();
    await settle(() => no.evaluate().isNotEmpty);
    expect(container.read(diagnosticsSharingProvider).value, isTrue);
    await tester.pump(const Duration(milliseconds: 400)); // the fade ends
    await tester.tap(no); // cards
    final look = find.text('Look around first').hitTestable();
    await settle(() => look.evaluate().isNotEmpty);
    await tester.tap(look);
    final question = find.text('Share alert reports').hitTestable();
    await settle(() => question.evaluate().isNotEmpty);
    await tester.tap(no);
    await settle(() => container.read(permissionGateCompleteProvider));
    expect(sharing, isFalse);
    await settle(
      () => container.read(diagnosticsSharingProvider).value == false,
    );
  });

  testWidgets('a failed sync offers Retry, which runs the sync again', (
    tester,
  ) async {
    final sync = _FakeSync();
    final container = ProviderContainer(
      overrides: [
        authProvider.overrideWith(_Guest.new),
        proEntitlementProvider.overrideWith(ProUser.new),
        bankSyncProvider.overrideWith(() => sync),
        backupSupportedProvider.overrideWithValue(false),
        walletBackupControllerProvider.overrideWithValue(_NoBackup()),
        paymentReminderControllerProvider.overrideWithValue(
          _NoPaymentReminders(),
        ),
        activationReminderControllerProvider.overrideWithValue(
          _NoActivationReminders(),
        ),
        catalogReadyProvider.overrideWith(
          (_) async => CatalogLoadResult.upToDate,
        ),
        categoryTilesProvider.overrideWith((_) async => []),
        brandTilesProvider.overrideWith((_) async => []),
        nearbyMerchantsProvider.overrideWith((_) async => noStores),
        alertChecksProvider.overrideWith((_) async => {}),
        locationReducedAccuracyProvider.overrideWith((_) async => false),
        cardsProvider.overrideWith((ref) async => []),
      ],
    );
    addTearDown(container.dispose);
    await tester.pumpWidget(
      UncontrolledProviderScope(
        container: container,
        child: MaterialApp(theme: darkTheme(), home: const HomeScreen()),
      ),
    );
    for (
      var i = 0;
      i < 30 && !container.read(permissionGateCompleteProvider);
      i++
    ) {
      await tester.runAsync(() async {
        await Future<void>.delayed(const Duration(milliseconds: 10));
      });
      await tester.pump();
    }

    sync.fail();
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 300));
    expect(find.text("Sync didn't complete."), findsOneWidget);
    expect(find.textContaining('Pull down'), findsNothing);

    await tester.tap(find.text('Retry'));
    await tester.pump();
    expect(sync.runs, 1);

    // Drain the 10 s sqflite timers the Pro screens' DB reads armed.
    await tester.runAsync(
      () => Future<void>.delayed(const Duration(milliseconds: 300)),
    );
    await tester.pumpWidget(const SizedBox.shrink());
    await tester.pump(const Duration(seconds: 30));
  });
}

class _Guest extends AuthNotifier {
  @override
  AuthState build() => AuthState(isLoggedIn: true, userId: 'u1');
}

class _CategoriesView extends AdvisorViewNotifier {
  @override
  AdvisorView build() => AdvisorView.categories;
}

class _NearbyOff extends NearbyEnabledNotifier {
  @override
  bool build() => false;
}

class _NoBackup implements WalletBackupController {
  _NoBackup([this.outcome = RestoreOutcome.nothingToRestore]);
  final RestoreOutcome outcome;
  @override
  Future<RestoreOutcome> maybeAutoRestore() async => outcome;
  @override
  dynamic noSuchMethod(Invocation invocation) => super.noSuchMethod(invocation);
}

class _NoPaymentReminders implements PaymentReminderController {
  @override
  Future<void> reschedule() async {}
  @override
  Future<void> waitUntilIdle() async {}
}

class _NoActivationReminders implements ActivationReminderController {
  @override
  Future<void> reschedule() async {}
  @override
  Future<void> waitUntilIdle() async {}
}

class _FakeSync extends BankSyncNotifier {
  int runs = 0;

  @override
  AsyncValue<BankSyncState> build() => const AsyncValue.data(BankSyncState());

  void fail() => state = AsyncValue.error('boom', StackTrace.empty);

  @override
  Future<void> runSync({
    String? waitForMemberId,
    bool forceRefresh = true,
  }) async {
    runs++;
  }
}
