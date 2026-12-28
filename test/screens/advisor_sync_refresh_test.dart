import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:google_fonts/google_fonts.dart';
import 'package:sqflite_common_ffi/sqflite_ffi.dart';
import 'package:swipewise/api/database_helper.dart';
import 'package:material_ui/material_ui.dart';
import 'package:swipewise/models/card.dart';
import 'package:swipewise/models/reward_category.dart';
import 'package:swipewise/providers/auth_provider.dart';
import 'package:swipewise/providers/data_providers.dart';
import 'package:swipewise/providers/settings_provider.dart';
import 'package:swipewise/providers/nearby_providers.dart';
import 'package:swipewise/screens/advisor_screen.dart';
import 'package:swipewise/screens/widgets/nearby_stores_view.dart';
import 'package:swipewise/theme/app_theme.dart';

import '../support/nearby_fakes.dart' show noStores;

import '../support/offer_fakes.dart';

/// The Advisor stays mounted off-screen in Home's IndexedStack. A sync ends by
/// bumping [walletGenerationProvider]; the category tiles depend on it, so the
/// grid must re-read without the screen watching the sync state itself.
void main() {
  setUpAll(() => GoogleFonts.config.allowRuntimeFetching = false);

  testWidgets('category grid shows the new best card after a sync', (
    tester,
  ) async {
    tester.view.physicalSize = const Size(1000, 1600);
    tester.view.devicePixelRatio = 1;
    addTearDown(tester.view.reset);
    final container = ProviderContainer(
      overrides: [
        ...noOffers,
        advisorViewProvider.overrideWith(_CategoriesView.new),
        categoryTilesProvider.overrideWith((ref) async {
          final gen = ref.watch(walletGenerationProvider);
          return [
            CategoryTileData(
              category: RewardCategory.dining,
              bestRate: 3,
              bestCardName: gen == 0 ? 'Old Card' : 'New Card',
              isBonus: true,
              brandBonusCount: 0,
            ),
          ];
        }),
        travelIsForeignProvider.overrideWith((ref) async => false),
      ],
    );
    addTearDown(container.dispose);
    await tester.pumpWidget(
      UncontrolledProviderScope(
        container: container,
        child: MaterialApp(theme: darkTheme(), home: const AdvisorScreen()),
      ),
    );
    await tester.pumpAndSettle();
    expect(find.textContaining('Old Card'), findsOneWidget);

    // What the end of a bank sync does.
    container.read(walletGenerationProvider.notifier).bump();
    await tester.pump();
    expect(find.byType(CircularProgressIndicator), findsNothing);
    await tester.pumpAndSettle();
    expect(find.textContaining('Old Card'), findsNothing);
    expect(find.textContaining('New Card'), findsOneWidget);
  });
  // The alert sheet's "Not listed?" brings Advisor to its nearby stores list.
  testWidgets('a stores request shows the nearby stores, closing search', (
    tester,
  ) async {
    sqfliteFfiInit();
    DatabaseHelper.setTestDatabaseFactory(
      () => databaseFactoryFfi.openDatabase(
        inMemoryDatabasePath,
        options: OpenDatabaseOptions(
          version: 1,
          onCreate: (db, _) => DatabaseHelper.bootstrapSchema(db),
        ),
      ),
    );
    addTearDown(() async {
      await (await DatabaseHelper().database).close();
      DatabaseHelper.setTestDatabaseFactory(null);
    });
    tester.view.physicalSize = const Size(1000, 1600);
    tester.view.devicePixelRatio = 1;
    addTearDown(tester.view.reset);
    final container = ProviderContainer(
      overrides: [
        ...noOffers,
        // A fixed session: the real one queries the database in the background.
        authProvider.overrideWith(_Guest.new),
        advisorViewProvider.overrideWith(_CategoriesView.new),
        categoryTilesProvider.overrideWith(
          (ref) async => const [
            CategoryTileData(
              category: RewardCategory.dining,
              bestRate: 3,
              bestCardName: 'Card',
              isBonus: true,
              brandBonusCount: 0,
            ),
          ],
        ),
        nearbyMerchantsProvider.overrideWith((ref) async => noStores),
        nearbyEnabledProvider.overrideWith(_Off.new),
        cardsProvider.overrideWith((ref) async => const <CardSummary>[]),
        travelIsForeignProvider.overrideWith((ref) async => false),
      ],
    );
    addTearDown(container.dispose);
    await tester.pumpWidget(
      UncontrolledProviderScope(
        container: container,
        child: MaterialApp(theme: darkTheme(), home: const AdvisorScreen()),
      ),
    );
    await tester.pumpAndSettle();
    await tester.tap(find.byTooltip('Search'));
    await tester.pumpAndSettle();
    expect(find.byType(TextField), findsOneWidget);
    expect(find.byType(NearbyStoresView), findsNothing);

    container.read(advisorRequestProvider.notifier).show(AdvisorView.stores);
    await tester.pumpAndSettle();
    expect(find.byType(NearbyStoresView), findsOneWidget);
    expect(find.byType(TextField), findsNothing);

    // Drain the settings reads the screen armed before the database closes.
    await tester.runAsync(
      () => Future<void>.delayed(const Duration(milliseconds: 300)),
    );
    await tester.pumpWidget(const SizedBox.shrink());
    await tester.pump(const Duration(seconds: 30));
  });
}

class _CategoriesView extends AdvisorViewNotifier {
  @override
  AdvisorView build() => AdvisorView.categories;
}

class _Guest extends AuthNotifier {
  @override
  AuthState build() => AuthState(isLoggedIn: true, userId: 'u1');
}

class _Off extends NearbyEnabledNotifier {
  @override
  bool build() => false;
}
