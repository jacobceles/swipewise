import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:go_router/go_router.dart';
import 'package:google_fonts/google_fonts.dart';
import 'package:material_ui/material_ui.dart';
import 'package:sqflite_common_ffi/sqflite_ffi.dart';
import 'package:swipewise/api/database_helper.dart';
import 'package:swipewise/models/card.dart';
import 'package:swipewise/providers/bank_sync_provider.dart';
import 'package:swipewise/providers/data_providers.dart';
import 'package:swipewise/providers/entitlement_provider.dart';
import 'package:swipewise/screens/cards/cards_screen.dart';
import 'package:swipewise/sync/sync_progress_event.dart';
import 'package:swipewise/theme/app_theme.dart';

import '../support/entitlement_fakes.dart';

/// The Cards tab's non-happy bodies: load failure, nothing yet, a first sync
/// that threw, and one still running.
void main() {
  setUpAll(() {
    GoogleFonts.config.allowRuntimeFetching = false;
    sqfliteFfiInit();
  });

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

  final gold = CardSummary(
    cardId: 'a',
    source: 'manual',
    provider: 'Amex',
    name: 'Gold',
    institutionId: 'manual:amex',
    accountType: 'CREDIT_CARD',
    txCount: 0,
    balance: 0,
  );

  Future<({_Sync sync, List<String> pushed})> pump(
    WidgetTester tester, {
    required Future<List<CardSummary>> Function() cards,
    bool pro = false,
    _Sync? sync,
    bool settle = true,
  }) async {
    tester.view.physicalSize = const Size(400, 1600);
    tester.view.devicePixelRatio = 1;
    addTearDown(tester.view.reset);
    final fake = sync ?? _Sync();
    final pushed = <String>[];
    final router = GoRouter(
      routes: [
        GoRoute(
          path: '/',
          builder: (_, _) => const Scaffold(body: CardsScreen()),
        ),
        GoRoute(
          path: '/add-cards',
          builder: (_, state) {
            pushed.add(state.uri.path);
            return const Scaffold(body: Text('add cards page'));
          },
        ),
      ],
    );
    await tester.pumpWidget(
      ProviderScope(
        overrides: [
          cardsProvider.overrideWith((ref) => cards()),
          bankConnectionsByInstitutionIdProvider.overrideWith(
            (ref) async => const {},
          ),
          proEntitlementProvider.overrideWith(pro ? ProUser.new : FreeUser.new),
          bankSyncProvider.overrideWith(() => fake),
        ],
        child: MaterialApp.router(theme: darkTheme(), routerConfig: router),
      ),
    );
    // A running first sync animates forever, so it cannot settle.
    settle
        ? await tester.pumpAndSettle()
        : await tester.pump(const Duration(milliseconds: 500));
    return (sync: fake, pushed: pushed);
  }

  testWidgets('a failed load says so without the exception; Retry reloads', (
    tester,
  ) async {
    var calls = 0;
    await pump(
      tester,
      cards: () async {
        if (++calls == 1) throw StateError('SQLITE_CORRUPT');
        return [gold];
      },
    );
    expect(find.text('Could not load cards'), findsOneWidget);
    expect(find.textContaining('SQLITE'), findsNothing);
    expect(find.text('Gold'), findsNothing);

    await tester.tap(find.text('Retry'));
    await tester.pumpAndSettle();
    expect(calls, 2);
    expect(find.text('Could not load cards'), findsNothing);
    expect(find.textContaining('Gold'), findsWidgets);
  });

  testWidgets('free with no cards: the empty state sends them to Add cards', (
    tester,
  ) async {
    final r = await pump(tester, cards: () async => []);
    expect(find.text('No cards yet'), findsOneWidget);
    expect(find.text("We couldn't finish setting up"), findsNothing);
    await tester.tap(find.widgetWithText(ElevatedButton, 'Add cards'));
    await tester.pumpAndSettle();
    expect(r.pushed, ['/add-cards']);
  });

  testWidgets('Pro with no cards: the empty state speaks of banks', (
    tester,
  ) async {
    await pump(tester, cards: () async => [], pro: true);
    expect(find.text('No banks linked yet'), findsOneWidget);
    expect(find.text('No cards yet'), findsNothing);
    expect(find.widgetWithText(ElevatedButton, 'Add bank'), findsOneWidget);
  });

  testWidgets(
    'no cards after a sync that threw: failure with a working Retry',
    (tester) async {
      final sync = _Sync(failed: true);
      await pump(tester, cards: () async => [], pro: true, sync: sync);
      expect(find.text("We couldn't finish setting up"), findsOneWidget);
      expect(find.text('No banks linked yet'), findsNothing);
      expect(find.textContaining('boom'), findsNothing);

      await tester.tap(find.text('Try again'));
      await tester.pump();
      expect(sync.runs, 1);
    },
  );

  testWidgets(
    'no cards while a first sync runs: progress, not the empty state',
    (tester) async {
      await pump(
        tester,
        cards: () async => [],
        pro: true,
        sync: _Sync(progress: const SyncStarted()),
        settle: false,
      );
      expect(find.text('Setting up your accounts…'), findsOneWidget);
      expect(find.text('No banks linked yet'), findsNothing);
      expect(find.text("We couldn't finish setting up"), findsNothing);
    },
  );

  testWidgets('a failed sync does not hide cards the user already has', (
    tester,
  ) async {
    await pump(
      tester,
      cards: () async => [gold],
      pro: true,
      sync: _Sync(failed: true),
    );
    expect(find.textContaining('Gold'), findsWidgets);
    expect(find.text("We couldn't finish setting up"), findsNothing);
  });
}

class _Sync extends BankSyncNotifier {
  _Sync({this.failed = false, this.progress});
  final bool failed;
  final SyncProgressEvent? progress;
  int runs = 0;

  @override
  AsyncValue<BankSyncState> build() => failed
      ? AsyncValue.error('boom', StackTrace.empty)
      : AsyncValue.data(BankSyncState(lastProgress: progress));

  @override
  Future<void> runSync({
    String? waitForMemberId,
    bool forceRefresh = true,
  }) async {
    runs++;
  }
}
