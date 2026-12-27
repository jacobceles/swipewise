import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:google_fonts/google_fonts.dart';
import 'package:material_ui/material_ui.dart';
import 'package:swipewise/models/reward_category.dart';
import 'package:swipewise/providers/auth_provider.dart';
import 'package:swipewise/providers/data_providers.dart';
import 'package:swipewise/providers/nearby_providers.dart';
import 'package:swipewise/providers/settings_provider.dart';
import 'package:swipewise/screens/advisor_screen.dart';
import 'package:swipewise/theme/app_theme.dart';
import 'package:swipewise/widgets/app_tab_bar.dart';

import '../real_font.dart';
import '../support/nearby_fakes.dart';

/// Android's largest text overflowed the category tiles, the view switch and
/// the bottom bar (emulator, 2026-12-26).
void main() {
  setUpAll(() async {
    GoogleFonts.config.allowRuntimeFetching = false;
    await loadRealFont();
  });

  void phone(WidgetTester tester, double width, double scale) {
    tester.view.physicalSize = Size(width, 900);
    tester.view.devicePixelRatio = 1;
    tester.platformDispatcher.textScaleFactorTestValue = scale;
    addTearDown(tester.view.reset);
    addTearDown(tester.platformDispatcher.clearTextScaleFactorTestValue);
  }

  Future<void> openAdvisor(
    WidgetTester tester, {
    AdvisorView view = AdvisorView.categories,
  }) async {
    await tester.pumpWidget(
      ProviderScope(
        overrides: [
          authProvider.overrideWith(_Auth.new),
          advisorViewProvider.overrideWith(() => FixedView(view)),
          nearbyEnabledProvider.overrideWith(NearbyOff.new),
          nearbyRadiusProvider.overrideWith(FixedRadius.new),
          cardsProvider.overrideWith((_) async => [FakeCard()]),
          travelIsForeignProvider.overrideWith((_) async => false),
          brandTilesProvider.overrideWith((_) async => []),
          nearbyMerchantsProvider.overrideWith((_) async => noStores),
          categoryTilesProvider.overrideWith(
            (_) async => const [
              CategoryTileData(
                category: RewardCategory.grocery,
                bestRate: 5,
                bestCardName: 'A card with quite a long name',
                isBonus: true,
                brandBonusCount: 18,
              ),
              CategoryTileData(
                category: RewardCategory.gas,
                bestRate: 1.5,
                bestCardName: 'Another card',
                isBonus: true,
                brandBonusCount: 0,
                bestCost: 12.5,
              ),
            ],
          ),
        ],
        child: MaterialApp(theme: darkTheme(), home: const AdvisorScreen()),
      ),
    );
    await tester.pumpAndSettle();
  }

  /// Not shrunk: getRect sees a FittedBox's shrinking, getSize doesn't.
  void fullSize(WidgetTester tester, Finder text) => expect(
    tester.getRect(text).height,
    moreOrLessEquals(tester.getSize(text).height, epsilon: 0.1),
    reason: '$text',
  );

  for (final (width, scale) in [
    (360.0, 1.0),
    (360.0, 1.3),
    (412.0, 2.0),
    (320.0, 2.0),
  ]) {
    // An overflow fails the test by itself.
    testWidgets('Advisor fits at $width px and ${scale}x text', (tester) async {
      phone(tester, width, scale);
      await openAdvisor(tester);
      for (final label in ['Compare cards', '18 Brand Bonuses']) {
        fullSize(tester, find.text(label).first);
      }
      final screen = Offset.zero & Size(width, 900);
      for (final view in AdvisorView.values) {
        final label = find.text(advisorViewLabel(view));
        await tester.ensureVisible(label);
        await tester.tap(label);
        await tester.pumpAndSettle();
        fullSize(tester, label);
        final at = tester.getRect(label);
        // One whole line of 14 px text at 1.4: neither wrapped nor clipped.
        expect(at.height, moreOrLessEquals(14 * 1.4 * scale, epsilon: 1));
        expect(screen.intersect(at), at, reason: 'the picked view is in sight');
      }
    });

    testWidgets('the bottom bar fits at $width px and ${scale}x text', (
      tester,
    ) async {
      phone(tester, width, scale);
      for (final pro in [false, true]) {
        await tester.pumpWidget(
          MaterialApp(
            theme: darkTheme(),
            home: Scaffold(
              body: Align(
                alignment: Alignment.bottomCenter,
                child: AppTabBar(
                  tabs: shellTabs(pro),
                  active: ShellTab.advisor,
                  onTap: (_) {},
                ),
              ),
            ),
          ),
        );
        final bar = tester.getRect(
          find
              .descendant(
                of: find.byType(AppTabBar),
                matching: find.byType(Container),
              )
              .first,
        );
        for (final label in [
          'Cards',
          'Advisor',
          'Profile',
          if (pro) 'Transactions',
        ]) {
          final at = tester.getRect(find.text(label));
          expect(bar.intersect(at), at, reason: label);
          expect(at.width, lessThan((width - 44) / shellTabs(pro).length));
        }
        if (!pro) fullSize(tester, find.text('Advisor'));
      }
    });
  }

  testWidgets('a view opened off to the side scrolls into sight', (
    tester,
  ) async {
    phone(tester, 320, 2);
    await openAdvisor(tester, view: AdvisorView.brands);
    expect(tester.getRect(find.text('Brands')).right, lessThan(320));
  });

  testWidgets('at normal size nothing moved', (tester) async {
    phone(tester, 360, 1);
    await openAdvisor(tester);
    Rect pill(String label) => tester.getRect(
      find
          .ancestor(of: find.text(label), matching: find.byType(Container))
          .first,
    );
    // Three equal segments in a 40 dp switch with 3 dp around them.
    for (final (i, label) in ['Stores', 'Categories', 'Brands'].indexed) {
      expect(pill(label).height, 34);
      expect(pill(label).width, moreOrLessEquals(314 / 3, epsilon: 0.01));
      expect(pill(label).left, moreOrLessEquals(23 + i * 314 / 3));
    }
    await tester.pumpWidget(
      MaterialApp(
        home: Center(
          child: AppTabBar(
            tabs: shellTabs(false),
            active: ShellTab.cards,
            onTap: (_) {},
          ),
        ),
      ),
    );
    expect(tester.getSize(find.byType(AppTabBar)).height, 68);
  });
}

class _Auth extends AuthNotifier {
  @override
  AuthState build() => AuthState(isLoggedIn: true, userId: 'u1');
}
