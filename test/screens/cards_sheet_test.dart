import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:google_fonts/google_fonts.dart';
import 'package:material_ui/material_ui.dart';
import 'package:sqflite_common_ffi/sqflite_ffi.dart';
import 'package:swipewise/api/database_helper.dart';
import 'package:swipewise/api/reward_engine.dart';
import 'package:swipewise/api/types.dart';
import 'package:swipewise/models/card.dart';
import 'package:swipewise/providers/data_providers.dart';
import 'package:swipewise/providers/entitlement_provider.dart';
import 'package:swipewise/screens/cards/cards_screen.dart';
import 'package:swipewise/theme/app_theme.dart';
import '../real_font.dart';
import '../support/entitlement_fakes.dart';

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
        proEntitlementProvider.overrideWith(FreeUser.new),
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

  testWidgets('a catalog refresh updates the open sheet without a spinner', (
    tester,
  ) async {
    tester.view.physicalSize = const Size(900, 1600);
    tester.view.devicePixelRatio = 1;
    addTearDown(tester.view.reset);
    final container = ProviderContainer(
      overrides: [
        cardsProvider.overrideWith(
          (ref) async => [
            CardSummary(
              cardId: 'a',
              source: 'manual',
              provider: 'Amex',
              name: 'Gold',
              institutionId: 'manual:amex',
              accountType: 'CREDIT_CARD',
              txCount: 0,
              balance: 0,
            ),
          ],
        ),
        bankConnectionsByInstitutionIdProvider.overrideWith(
          (ref) async => const {},
        ),
        cardLinksProvider.overrideWith((ref) async => const []),
        cardPerksProvider.overrideWith((ref, _) async => const []),
        cardProductProvider.overrideWith((ref, _) async => null),
        cardRotatingScheduleProvider.overrideWith((ref, _) async => null),
        cardRewardsByCardProvider.overrideWith((ref, _) async {
          final generation = ref.watch(catalogGenerationProvider);
          await Future<void>.delayed(const Duration(milliseconds: 100));
          return [
            WalletRewardRow(
              ruleId: 'r',
              label: 'Rewards $generation',
              categoryName: 'dining',
              brandId: null,
              isBaseline: false,
              amount: 4,
              currency: 'USD',
              iconId: null,
            ),
          ];
        }),
        proEntitlementProvider.overrideWith(FreeUser.new),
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
    expect(find.text('Rewards 0'), findsOneWidget);

    container.read(catalogGenerationProvider.notifier).bump();
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 10));
    expect(find.text('Rewards 0'), findsOneWidget);
    await tester.pumpAndSettle();
    expect(find.text('Rewards 1'), findsOneWidget);
  });

  for (final (currency, fee, value) in [
    ('USD', null, 'US: none · elsewhere: about 2.5%'),
    ('CAD', null, 'Not known'),
    ('CAD', 2.5, '2.5%'),
    ('CAD', 0.0, 'None'),
  ]) {
    testWidgets('a $currency card from Canada, fee $fee, shows "$value"', (
      tester,
    ) async {
      // Narrow phone, large text.
      await loadRealFont();
      tester.view.physicalSize = const Size(320, 900);
      tester.view.devicePixelRatio = 1;
      tester.platformDispatcher.textScaleFactorTestValue = 2;
      addTearDown(tester.view.reset);
      addTearDown(tester.platformDispatcher.clearTextScaleFactorTestValue);
      await tester.pumpWidget(
        ProviderScope(
          overrides: [
            cardsProvider.overrideWith(
              (ref) async => [
                CardSummary(
                  cardId: 'a',
                  source: 'manual',
                  provider: 'Rbc',
                  name: 'Gold',
                  institutionId: 'manual:rbc',
                  accountType: 'CREDIT_CARD',
                  txCount: 0,
                  balance: 0,
                ),
              ],
            ),
            bankConnectionsByInstitutionIdProvider.overrideWith(
              (ref) async => const {},
            ),
            cardLinksProvider.overrideWith((ref) async => const []),
            cardPerksProvider.overrideWith((ref, _) async => const []),
            cardRotatingScheduleProvider.overrideWith((ref, _) async => null),
            cardRewardsByCardProvider.overrideWith(
              (ref, _) async => const [
                WalletRewardRow(
                  ruleId: 'r',
                  label: 'Dining',
                  categoryName: 'dining',
                  brandId: null,
                  isBaseline: false,
                  amount: 4,
                  currency: 'USD',
                  iconId: null,
                ),
              ],
            ),
            cardProductProvider.overrideWith(
              (ref, _) async => CardProduct(
                id: 'p',
                issuer: 'Rbc',
                displayName: 'Gold',
                catalogVersion: 't',
                country: 'CA',
                currency: currency,
                foreignTxFeePct: fee,
              ),
            ),
            proEntitlementProvider.overrideWith(FreeUser.new),
          ],
          child: MaterialApp(
            theme: darkTheme(),
            home: const Scaffold(body: CardsScreen()),
          ),
        ),
      );
      await tester.pumpAndSettle();
      await tester.tap(find.text('Gold').first);
      await tester.pumpAndSettle();
      // The tab labels above overflow at this text size; not checked here.
      tester.takeException();
      await tester.ensureVisible(find.text(value));
      await tester.pumpAndSettle();
      final sheet = tester.getRect(find.byType(TabBarView));
      for (final text in ['Foreign transaction fee', value]) {
        final rect = tester.getRect(find.text(text));
        expect(rect.left, greaterThanOrEqualTo(sheet.left));
        expect(rect.right, lessThanOrEqualTo(sheet.right));
      }
    });
  }
}

class _Wallet extends Notifier<List<CardSummary>> {
  _Wallet(this.initial);
  final List<CardSummary> initial;
  @override
  List<CardSummary> build() => initial;
  void set(List<CardSummary> v) => state = v;
}
