import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:google_fonts/google_fonts.dart';
import 'package:material_ui/material_ui.dart';
import 'package:sqflite_common_ffi/sqflite_ffi.dart';
import 'package:swipewise/api/catalog_loader.dart';
import 'package:swipewise/api/data_repository.dart';
import 'package:swipewise/api/database_helper.dart';
import 'package:swipewise/models/card.dart';
import 'package:swipewise/providers/auth_provider.dart';
import 'package:swipewise/providers/data_providers.dart';
import 'package:swipewise/providers/entitlement_provider.dart';
import 'package:swipewise/screens/add_cards_screen.dart';
import 'package:swipewise/screens/cards/cards_screen.dart';
import 'package:swipewise/screens/manual_card_flow_screen.dart';
import 'package:swipewise/theme/app_theme.dart';

import '../support/entitlement_fakes.dart';

const _older = 'Opened before Nov 18, 2026';
const _newer = 'Opened Nov 18, 2026 or later';
const _name = 'Atmos Rewards Business Card';

/// A card whose terms changed for new customers only is two products with one
/// printed name; the version line is all that tells them apart.
void main() {
  sqfliteFfiInit();
  setUpAll(() => GoogleFonts.config.allowRuntimeFetching = false);

  setUp(() async {
    DatabaseHelper.setTestDatabaseFactory(
      () => databaseFactoryFfiNoIsolate.openDatabase(
        inMemoryDatabasePath,
        options: OpenDatabaseOptions(
          version: 1,
          onCreate: (db, _) => DatabaseHelper.bootstrapSchema(db),
        ),
      ),
    );
    final db = await DatabaseHelper().database;
    await db.insert('users', {'id': 'u1', 'identifier': 'u1@test'});
    for (final (id, name, note) in [
      ('boa.atmos', _name, _older),
      ('boa.atmos-2026', _name, _newer),
      ('boa.cash', 'Customized Cash', null),
    ]) {
      await db.insert('card_products', {
        'card_product_id': id,
        'issuer': 'Bankofamerica',
        'display_name': name,
        'catalog_version': 't',
        'version_note': note,
      });
    }
  });

  tearDown(() async {
    await (await DatabaseHelper().database).close();
    DatabaseHelper.setTestDatabaseFactory(null);
  });

  Future<void> pump(WidgetTester tester, Widget home) async {
    tester.view.physicalSize = const Size(900, 1600);
    tester.view.devicePixelRatio = 1;
    addTearDown(tester.view.reset);
    await tester.pumpWidget(
      ProviderScope(
        overrides: [
          authProvider.overrideWith(_Auth.new),
          proEntitlementProvider.overrideWith(FreeUser.new),
          cardsProvider.overrideWith(
            (ref) => ref.read(dataRepositoryProvider).queryAllCards('u1'),
          ),
          catalogReadyProvider.overrideWith(
            (ref) async => CatalogLoadResult.upToDate,
          ),
          bankConnectionsByInstitutionIdProvider.overrideWith(
            (ref) async => const {},
          ),
        ],
        child: MaterialApp(theme: darkTheme(), home: home),
      ),
    );
    await tester.pumpAndSettle();
  }

  testWidgets('adding: newest first, Select all leaves versions to the user', (
    tester,
  ) async {
    await pump(
      tester,
      const ManualCardFlowScreen(
        issuerQuery: 'Bankofamerica',
        displayName: 'Bank of America',
        addAnotherLabel: 'Add another',
      ),
    );
    expect(
      tester.getTopLeft(find.text(_newer)).dy,
      lessThan(tester.getTopLeft(find.text(_older)).dy),
    );

    await tester.tap(find.text('Select all'));
    await tester.pumpAndSettle();
    expect(find.text('Continue · 1 selected'), findsOneWidget);
    await tester.tap(find.text(_older));
    await tester.pumpAndSettle();
    expect(find.text('Continue · 2 selected'), findsOneWidget);
    await tester.tap(find.text('Clear all'));
    await tester.pumpAndSettle();
    expect(find.text('Continue · 0 selected'), findsOneWidget);

    // Only the two versions in view: nothing to select in bulk, but a picked
    // one can be cleared.
    await tester.enterText(find.byType(TextField), 'atmos');
    await tester.pumpAndSettle();
    await tester.tap(find.text('Select all'));
    await tester.pumpAndSettle();
    expect(find.text('Continue · 0 selected'), findsOneWidget);
    await tester.tap(find.text(_newer));
    await tester.pumpAndSettle();
    await tester.tap(find.text('Clear all'));
    await tester.pumpAndSettle();
    expect(find.text('Continue · 0 selected'), findsOneWidget);

    await tester.tap(find.text(_older));
    await tester.pumpAndSettle();
    await tester.tap(find.text('Continue · 1 selected'));
    await tester.pumpAndSettle();
    expect(find.text(_older), findsOneWidget);
    expect(find.text(_newer), findsNothing);
    await tester.tap(find.text('Add 1 card'));
    await tester.pumpAndSettle();
    expect(find.text('1 card added'), findsOneWidget);
    expect(find.text(_older), findsOneWidget);

    final List<CardSummary> cards = await DataRepository().queryAllCards('u1');
    expect(cards.single.versionNote, _older);
  });

  testWidgets('a name typed without its marks finds the bank and the card', (
    tester,
  ) async {
    final db = await DatabaseHelper().database;
    const altitude = 'Altitude® Connect Visa Signature® Card';
    for (final (id, name) in [
      ('usbank.altitude-connect', altitude),
      ('usbank.shield', 'Shield® Visa® Card'),
    ]) {
      await db.insert('card_products', {
        'card_product_id': id,
        'issuer': 'Usbank',
        'display_name': name,
        'catalog_version': 't',
      });
    }
    await pump(tester, const AddCardsScreen());
    expect(find.text('Bank of America'), findsOneWidget);
    await tester.enterText(find.byType(TextField), 'altitude  connect visa');
    await tester.pumpAndSettle();
    expect(find.text('Bank of America'), findsNothing);
    await tester.tap(find.text('U.S. Bank'));
    await tester.pumpAndSettle();
    expect(find.text(altitude), findsOneWidget, reason: 'the name as printed');
    expect(find.text('Shield® Visa® Card'), findsNothing);
  });

  testWidgets('cards page: the version is shown, and the pencil changes it', (
    tester,
  ) async {
    final repo = DataRepository();
    for (final (id, name) in [
      ('boa.atmos', _name),
      ('boa.cash', 'Customized Cash'),
    ]) {
      await repo.addManualCard(
        userId: 'u1',
        productId: id,
        issuer: 'Bankofamerica',
        name: name,
        network: 'Visa',
        imageUrl: null,
        lastFour: '1234',
      );
    }
    await pump(tester, const Scaffold(body: CardsScreen()));
    if (find.text(_name).evaluate().isEmpty) {
      await tester.tap(find.text('Bank of America'));
      await tester.pumpAndSettle();
    }
    expect(find.text('•••• 1234 · $_older'), findsOneWidget);
    expect(find.text('•••• 1234'), findsOneWidget); // the card without versions

    await tester.tap(find.text(_name));
    await tester.pumpAndSettle();
    final sheet = find.byType(BottomSheet);
    expect(
      find.descendant(of: sheet, matching: find.text('•••• 1234 · $_older')),
      findsOneWidget,
    );

    await tester.tap(find.byTooltip('Identify card'));
    await tester.pumpAndSettle();
    await tester.tap(find.text(_newer));
    await tester.pumpAndSettle();
    expect(
      find.descendant(
        of: find.byType(AlertDialog),
        matching: find.text(_newer),
      ),
      findsOneWidget,
    );
    await tester.tap(find.text('Yes, identify'));
    await tester.pumpAndSettle();
    expect(find.text('•••• 1234 · $_newer'), findsWidgets);
    expect(find.text('•••• 1234 · $_older'), findsNothing);
  });
}

class _Auth extends AuthNotifier {
  @override
  AuthState build() => AuthState(isLoggedIn: true, userId: 'u1');
}
