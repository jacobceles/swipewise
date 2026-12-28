import 'package:flutter/rendering.dart' show RenderParagraph;
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:google_fonts/google_fonts.dart';
import 'package:material_ui/material_ui.dart';
import 'package:swipewise/models/reward_category.dart';
import 'package:swipewise/offers/offer_providers.dart';
import 'package:swipewise/offers/offer_settings.dart';
import 'package:swipewise/providers/auth_provider.dart';
import 'package:swipewise/providers/data_providers.dart';
import 'package:swipewise/providers/nearby_providers.dart';
import 'package:swipewise/providers/settings_provider.dart';
import 'package:swipewise/screens/advisor_screen.dart';
import 'package:swipewise/screens/widgets/nearby_stores_view.dart';
import 'package:swipewise/theme/app_theme.dart';
import 'package:swipewise/widgets/app_tab_bar.dart';

import '../offers/offer_samples.dart';
import '../real_font.dart';
import '../support/nearby_fakes.dart';

/// Android's largest text overflowed the category tiles, the view switch and
/// the bottom bar (emulator, 2026-12-26).
void main() {
  setUpAll(() async {
    GoogleFonts.config.allowRuntimeFetching = false;
    await loadRealFont();
  });

  void phone(WidgetTester tester, double width) {
    tester.view.physicalSize = Size(width, 900);
    tester.view.devicePixelRatio = 1;
    addTearDown(tester.view.reset);
  }

  Widget app(TextScaler scaler, Widget home) => MaterialApp(
    theme: darkTheme(),
    builder: (context, child) => MediaQuery(
      data: MediaQuery.of(context).copyWith(textScaler: scaler),
      child: child!,
    ),
    home: home,
  );

  Future<void> openAdvisor(
    WidgetTester tester,
    TextScaler scaler, {
    AdvisorView view = AdvisorView.categories,
    bool offers = true,
  }) async {
    await tester.pumpWidget(
      ProviderScope(
        overrides: [
          authProvider.overrideWith(_Auth.new),
          offersShownProvider.overrideWithValue(offers),
          offersProvider.overrideWith((_) async => const []),
          offerConnectionsProvider.overrideWith((_) async => const []),
          offersSupportedProvider.overrideWith((_) async => offers),
          offerSettingsProvider.overrideWith(
            (_) async => OfferSettings.bundled,
          ),
          advisorViewProvider.overrideWith(() => FixedView(view)),
          nearbyEnabledProvider.overrideWith(NearbyOff.new),
          nearbyRadiusProvider.overrideWith(FixedRadius.new),
          cardsProvider.overrideWith(
            (_) async => [sampleCard('f', 'Freedom Flex')],
          ),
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
        child: app(scaler, const AdvisorScreen()),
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

  /// No word broken over two lines.
  void wholeWords(WidgetTester tester, Finder text) {
    final paragraph = tester.renderObject<RenderParagraph>(
      find.descendant(of: text, matching: find.byType(RichText)),
    );
    expect(
      paragraph.getMinIntrinsicWidth(double.infinity),
      lessThanOrEqualTo(paragraph.size.width),
      reason: '$text',
    );
  }

  for (final (width, scaler) in [
    for (final width in [320.0, 360.0, 412.0])
      for (final scale in _android14.keys) ...[
        (width, _Android14(scale)),
        // Before Android 14 every size grows alike.
        (width, TextScaler.linear(scale)),
      ],
  ]) {
    // An overflow fails the test by itself.
    testWidgets('Advisor fits at $width px and $scaler text', (tester) async {
      phone(tester, width);
      await openAdvisor(tester, scaler);
      for (final label in ['Compare cards', '18 Brand Bonuses']) {
        wholeWords(tester, find.text(label).first);
      }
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
        expect(at.height, moreOrLessEquals(1.4 * scaler.scale(14), epsilon: 1));
        expect(screen.intersect(at), at, reason: 'the picked view is in sight');
      }
    });

    testWidgets('the bottom bar fits at $width px and $scaler text', (
      tester,
    ) async {
      phone(tester, width);
      for (final pro in [false, true]) {
        await tester.pumpWidget(
          app(
            scaler,
            Scaffold(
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
    phone(tester, 320);
    await openAdvisor(tester, _Android14(2), view: AdvisorView.brands);
    expect(tester.getRect(find.text('Brands')).right, lessThan(320));
  });

  testWidgets('a saved choice of Offers falls back to Stores without them', (
    tester,
  ) async {
    phone(tester, 360);
    await openAdvisor(
      tester,
      TextScaler.noScaling,
      view: AdvisorView.offers,
      offers: false,
    );
    expect(find.text('Offers'), findsNothing);
    expect(find.byType(NearbyStoresView), findsOneWidget);
  });

  testWidgets('at normal size nothing moved', (tester) async {
    phone(tester, 360);
    await openAdvisor(tester, TextScaler.noScaling, offers: false);
    // Two tiles to a row.
    final tiles = find.text('Compare cards');
    expect(tester.getTopLeft(tiles.first).dy, tester.getTopLeft(tiles.last).dy);
    Rect pill(String label) => tester.getRect(
      find
          .ancestor(of: find.text(label), matching: find.byType(Container))
          .first,
    );
    // A finger needs 48 dp; 4 dp above and below the switch count too.
    final handle = tester.ensureSemantics();
    for (final view in AdvisorView.values.take(3)) {
      final semantics = tester.getSemantics(find.text(advisorViewLabel(view)));
      expect(
        semantics,
        isSemantics(
          label: advisorViewLabel(view),
          isButton: true,
          hasSelectedState: true,
          isSelected: view == AdvisorView.categories,
          hasTapAction: true,
        ),
      );
      expect(semantics.rect.height, 48);
    }
    handle.dispose();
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
    // The touch target is the bar's whole 56 dp.
    final target = find.ancestor(
      of: find.text('Cards'),
      matching: find.byType(GestureDetector),
    );
    expect(tester.getSize(target.first).height, 56);
  });
}

class _Auth extends AuthNotifier {
  @override
  AuthState build() => AuthState(isLoggedIn: true, userId: 'u1');
}

/// Android 14 and later enlarge small text more than large text: what each of
/// [_sizes] becomes per font scale (FontScaleConverterFactory).
const _sizes = [8.0, 10.0, 12.0, 14.0, 18.0, 20.0, 24.0, 30.0, 100.0];
final _android14 = {
  1.0: _sizes,
  1.3: [10.4, 13.0, 15.6, 18.8, 21.6, 23.6, 26.4, 30.0, 100.0],
  1.5: [12.0, 15.0, 18.0, 22.0, 24.0, 26.0, 28.0, 30.0, 100.0],
  1.8: [14.4, 18.0, 21.6, 24.4, 27.6, 30.8, 32.8, 34.8, 100.0],
  2.0: [16.0, 20.0, 24.0, 26.0, 30.0, 34.0, 36.0, 38.0, 100.0],
};

class _Android14 extends TextScaler {
  const _Android14(this.textScaleFactor);

  @override
  final double textScaleFactor;

  @override
  double scale(double size) {
    final to = _android14[textScaleFactor]!;
    if (size <= _sizes.first) return size * to.first / _sizes.first;
    final i = _sizes.indexWhere((s) => s >= size);
    final part = (size - _sizes[i - 1]) / (_sizes[i] - _sizes[i - 1]);
    return to[i - 1] + part * (to[i] - to[i - 1]);
  }

  @override
  String toString() => 'Android 14 (${textScaleFactor}x)';
}
