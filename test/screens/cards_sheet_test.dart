import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:google_fonts/google_fonts.dart';
import 'package:material_ui/material_ui.dart';
import 'package:sqflite_common_ffi/sqflite_ffi.dart';
import 'package:swipewise/api/database_helper.dart';
import 'package:swipewise/models/card.dart';
import 'package:swipewise/providers/data_providers.dart';
import 'package:swipewise/providers/entitlement_provider.dart';
import 'package:swipewise/screens/cards/cards_screen.dart';
import 'package:swipewise/theme/app_theme.dart';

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

  testWidgets('a card that vanishes under its open sheet closes the sheet', (
    tester,
  ) async {
    tester.view.physicalSize = const Size(900, 1600);
    tester.view.devicePixelRatio = 1;
    addTearDown(tester.view.reset);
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
    final wallet = NotifierProvider<_Wallet, List<CardSummary>>(
      () => _Wallet([gold]),
    );
    final container = ProviderContainer(
      overrides: [
        cardsProvider.overrideWith((ref) async => ref.watch(wallet)),
        bankConnectionsByInstitutionIdProvider.overrideWith(
          (ref) async => const {},
        ),
        proEntitlementProvider.overrideWith(_Free.new),
      ],
    );
    addTearDown(container.dispose);
    await tester.pumpWidget(
      UncontrolledProviderScope(
        container: container,
        child: MaterialApp(
          theme: darkTheme(),
          home: const Scaffold(body: CardsScreen()),
        ),
      ),
    );
    await tester.pumpAndSettle();

    await tester.tap(find.text('Gold').first);
    await tester.pumpAndSettle();
    expect(find.byType(BottomSheet), findsOneWidget);

    container.read(wallet.notifier).set(const []);
    await tester.pumpAndSettle();
    expect(find.byType(BottomSheet), findsNothing);
  });
}

class _Wallet extends Notifier<List<CardSummary>> {
  _Wallet(this.initial);
  final List<CardSummary> initial;
  @override
  List<CardSummary> build() => initial;
  void set(List<CardSummary> v) => state = v;
}

class _Free extends ProEntitlementNotifier {
  @override
  bool build() => false;
}
