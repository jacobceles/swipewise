import 'package:flutter/services.dart';
import 'package:flutter/widgets.dart';
import 'package:flutter_local_notifications/flutter_local_notifications.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:sqflite_common_ffi/sqflite_ffi.dart';
import 'package:swipewise/api/database_helper.dart';
import 'package:swipewise/api/remote_asset_service.dart';
import 'package:swipewise/offers/offer_models.dart';
import 'package:swipewise/offers/offer_providers.dart';
import 'package:swipewise/offers/offer_run.dart';
import 'package:swipewise/offers/offer_settings.dart';
import 'package:swipewise/providers/auth_provider.dart';
import 'package:swipewise/providers/data_providers.dart';

import 'fake_bank.dart';
import 'offer_samples.dart';

/// Leaving the app in the middle of a sync.
void main() {
  final binding = TestWidgetsFlutterBinding.ensureInitialized();
  sqfliteFfiInit();
  setUpAll(AndroidFlutterLocalNotificationsPlugin.registerWith);

  const channel = MethodChannel('dexterous.com/flutter/local_notifications');
  const card = 'Freedom Flex (...1234)';
  final login = OfferLogin.first(OfferBank.chase);

  /// The notification that is there now.
  Map<Object?, Object?>? note;
  late FakeBank bank;
  late ProviderContainer container;

  /// The sync under way.
  late Future<void> done;

  setUp(() async {
    note = null;
    binding.defaultBinaryMessenger.setMockMethodCallHandler(channel, (
      call,
    ) async {
      if (call.method == 'show') note = call.arguments as Map;
      if (call.method == 'cancel') note = null;
      return call.method == 'initialize' ? true : null;
    });
    DatabaseHelper.setTestDatabaseFactory(
      () => databaseFactoryFfi.openDatabase(
        inMemoryDatabasePath,
        options: OpenDatabaseOptions(
          version: 1,
          onCreate: (db, _) => DatabaseHelper.bootstrapSchema(db),
        ),
      ),
    );
    final db = await DatabaseHelper().database;
    await db.insert('users', {'id': 'me', 'identifier': 'Owner'});
    bank = FakeBank(OfferBank.chase, {
      card: {for (var i = 0; i < 12; i++) 'o$i': false},
    });
    container = ProviderContainer(
      overrides: [
        authProvider.overrideWith(_User.new),
        offerBankViewProvider.overrideWithValue(bank),
        cardsProvider.overrideWith(
          (_) async => [sampleCard('w1', 'Freedom Flex', lastFour: '1234')],
        ),
        offerSettingsLoaderProvider.overrideWith(
          (_) => OfferSettingsLoader(
            bank,
            remote: _Nothing(),
            readKept: () async => null,
            keep: (_) async {},
          ),
        ),
      ],
    );
    container.listen(offerSyncProvider, (_, _) {});
  });

  tearDown(() async {
    binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
    container.dispose();
    await (await DatabaseHelper().database).close();
    DatabaseHelper.setTestDatabaseFactory(null);
    binding.defaultBinaryMessenger.setMockMethodCallHandler(channel, null);
  });

  OfferRun? run() => container.read(offerSyncProvider)?.run;
  Future<void> until(bool Function() there) async {
    for (var i = 0; i < 400 && !there(); i++) {
      await Future<void>.delayed(const Duration(milliseconds: 20));
    }
    expect(there(), isTrue);
  }

  void leave() {
    for (final s in [
      AppLifecycleState.inactive,
      AppLifecycleState.hidden,
      AppLifecycleState.paused,
    ]) {
      binding.handleAppLifecycleStateChanged(s);
    }
  }

  void comeBack() {
    for (final s in [
      AppLifecycleState.hidden,
      AppLifecycleState.inactive,
      AppLifecycleState.resumed,
    ]) {
      binding.handleAppLifecycleStateChanged(s);
    }
  }

  /// Starts a sync and leaves while the first offer is being added. With
  /// [signedOut], the bank signs out in that moment.
  Future<void> leaveWhileAdding({bool signedOut = false}) async {
    var left = false;
    bank.onAsk = (op, _) {
      if (op != 'add' || left) return false;
      left = true;
      expect(bank.working?.body, '0 of 12 added');
      leave();
      if (signedOut) bank.signOut();
      return signedOut;
    };
    done = container.read(offerSyncProvider.notifier).start(login);
    await until(() => left);
  }

  test('it goes on, and says when it is done', () async {
    await leaveWhileAdding();
    await done;
    expect(bank.offers[card]!.values, everyElement(isTrue));
    await until(() => note != null);
    expect(note!['title'], '12 offers ready');
    expect(bank.working, isNull);
    comeBack();
    await until(() => note == null);
  });

  test('where Android does not let it, it waits and says so', () async {
    bank.letsWork = false;
    await leaveWhileAdding();
    await until(() => note != null);
    expect(note!['title'], 'Adding offers is paused');
    expect(note!['payload'], 'offers_paused:${login.id}');
    expect(run()!.isPaused, isTrue);
    expect(bank.working, isNull);
    // Also not when the page says something meanwhile.
    run()!.onChange();
    expect(bank.working, isNull);
    final groups = bank.groups.length;
    await Future<void>.delayed(const Duration(seconds: 2));
    expect(bank.groups.length, groups);
    comeBack();
    await done;
    expect(bank.offers[card]!.values, everyElement(isTrue));
    expect(note, isNull);
  });

  test('a sign-in needs the person, and nothing runs meanwhile', () async {
    await leaveWhileAdding(signedOut: true);
    await until(() => note != null);
    expect(note!['title'], 'Chase needs you');
    expect(note!['body'], 'Tap to sign in and go on.');
    expect(bank.working, isNull);
    comeBack();
    bank.signIn();
    await done;
    expect(bank.offers[card]!.values, everyElement(isTrue));
  });

  test('leaving to look up a sign-in code says nothing', () async {
    bank.signedIn = false;
    done = container.read(offerSyncProvider.notifier).start(login);
    await until(() => run()?.step == OfferStep.signIn);
    leave();
    await Future<void>.delayed(const Duration(milliseconds: 600));
    expect((note, bank.working), (null, null));
    comeBack();
    bank.signIn();
    await done;
    expect(bank.offers[card]!.values, everyElement(isTrue));
  });
}

class _User extends AuthNotifier {
  @override
  AuthState build() => AuthState(isLoggedIn: true, userId: 'me');
}

class _Nothing extends RemoteAssetService {
  @override
  Future<String?> fetchIfUpdated(String key, String url) async => null;
  @override
  Future<String?> readCached(String key) async => null;
}
