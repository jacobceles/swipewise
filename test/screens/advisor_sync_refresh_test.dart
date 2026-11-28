import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:google_fonts/google_fonts.dart';
import 'package:material_ui/material_ui.dart';
import 'package:swipewise/models/reward_category.dart';
import 'package:swipewise/providers/data_providers.dart';
import 'package:swipewise/providers/settings_provider.dart';
import 'package:swipewise/screens/advisor_screen.dart';
import 'package:swipewise/theme/app_theme.dart';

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
    await tester.pumpAndSettle();
    expect(find.textContaining('Old Card'), findsNothing);
    expect(find.textContaining('New Card'), findsOneWidget);
  });
}

class _CategoriesView extends AdvisorViewNotifier {
  @override
  AdvisorView build() => AdvisorView.categories;
}
