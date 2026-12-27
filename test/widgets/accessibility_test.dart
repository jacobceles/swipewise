import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:google_fonts/google_fonts.dart';
import 'package:lucide_icons_flutter/lucide_icons.dart';
import 'package:material_ui/material_ui.dart';
import 'package:sqflite_common_ffi/sqflite_ffi.dart';
import 'package:swipewise/api/database_helper.dart';
import 'package:swipewise/models/card.dart';
import 'package:swipewise/providers/data_providers.dart';
import 'package:swipewise/providers/entitlement_provider.dart';
import 'package:swipewise/providers/settings_provider.dart';
import 'package:swipewise/screens/advisor_screen.dart';
import 'package:swipewise/screens/cards/cards_screen.dart';
import 'package:swipewise/screens/onboarding/onboarding_ui.dart';
import 'package:swipewise/theme/app_theme.dart';
import 'package:swipewise/widgets/app_tab_bar.dart';
import 'package:swipewise/widgets/round_icon_button.dart';

import '../support/entitlement_fakes.dart';

/// Icon-only controls are named and big enough to hit; tabs say which one
/// is selected; the setup tracker speaks words, not enum names.
void main() {
  setUpAll(() {
    GoogleFonts.config.allowRuntimeFetching = false;
    sqfliteFfiInit();
  });

  Widget app(Widget child) => MaterialApp(
    theme: darkTheme(),
    home: Scaffold(body: child),
  );

  testWidgets('RoundIconButton: named, 48 dp target, 36 px circle', (
    tester,
  ) async {
    final handle = tester.ensureSemantics();
    await tester.pumpWidget(
      app(
        Center(
          child: RoundIconButton(
            icon: LucideIcons.plus,
            tooltip: 'Add cards',
            onPressed: () {},
          ),
        ),
      ),
    );
    expect(
      tester.getSemantics(find.byType(RoundIconButton)),
      isSemantics(tooltip: 'Add cards', isButton: true, hasTapAction: true),
    );
    expect(tester.getSize(find.byType(RoundIconButton)), const Size(48, 48));
    expect(
      tester.getSize(
        find.descendant(
          of: find.byType(RoundIconButton),
          matching: find.byType(Material),
        ),
      ),
      const Size(36, 36),
    );
    await expectLater(tester, meetsGuideline(androidTapTargetGuideline));
    handle.dispose();
  });

  testWidgets('tabs are buttons and say which is selected', (tester) async {
    final handle = tester.ensureSemantics();
    await tester.pumpWidget(
      app(
        AppTabBar(
          tabs: const [ShellTab.cards, ShellTab.advisor],
          active: ShellTab.cards,
          onTap: (_) {},
        ),
      ),
    );
    expect(
      tester.getSemantics(find.text('Cards')),
      isSemantics(label: 'Cards', isButton: true, isSelected: true),
    );
    expect(
      tester.getSemantics(find.text('Advisor')),
      isSemantics(label: 'Advisor', isButton: true, isSelected: false),
    );
    // The pill keeps its 44 dp; the tap target is the bar's full height.
    final pill = find.ancestor(
      of: find.text('Cards'),
      matching: find.byType(DecoratedBox),
    );
    expect(tester.getSize(pill.first).height, 44);
    await expectLater(tester, meetsGuideline(androidTapTargetGuideline));
    handle.dispose();
  });

  testWidgets('setup tracker reads states as words', (tester) async {
    final handle = tester.ensureSemantics();
    await tester.pumpWidget(
      app(
        const SetupTracker(
          states: {
            SetupStep.cards: TrackState.done,
            SetupStep.notifications: TrackState.now,
            SetupStep.location: TrackState.off,
            SetupStep.always: TrackState.todo,
          },
        ),
      ),
    );
    for (final label in [
      'Cards: done',
      'Notifications: current',
      'Location: blocked',
    ]) {
      expect(find.bySemanticsLabel(label), findsOneWidget, reason: label);
    }
    expect(find.bySemanticsLabel(RegExp(r': not set up$')), findsOneWidget);
    expect(find.bySemanticsLabel(RegExp(r': (todo|now|off)$')), findsNothing);
    handle.dispose();
  });

  group('screens', () {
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

    testWidgets('Cards "+" is a named button', (tester) async {
      final handle = tester.ensureSemantics();
      await tester.pumpWidget(
        ProviderScope(
          overrides: [
            cardsProvider.overrideWith((ref) async => const <CardSummary>[]),
            bankConnectionsByInstitutionIdProvider.overrideWith(
              (ref) async => const {},
            ),
            proEntitlementProvider.overrideWith(FreeUser.new),
          ],
          child: app(const CardsScreen()),
        ),
      );
      await tester.pumpAndSettle();
      expect(find.byTooltip('Add cards'), findsOneWidget);
      handle.dispose();
    });

    testWidgets('Advisor search and filters are named buttons', (tester) async {
      tester.view.physicalSize = const Size(1000, 1600);
      tester.view.devicePixelRatio = 1;
      addTearDown(tester.view.reset);
      final handle = tester.ensureSemantics();
      await tester.pumpWidget(
        ProviderScope(
          overrides: [
            advisorViewProvider.overrideWith(_StoresView.new),
            nearbyEnabledProvider.overrideWith(_Off.new),
            cardsProvider.overrideWith((ref) async => const <CardSummary>[]),
            categoryTilesProvider.overrideWith((ref) async => const []),
            hereProvider.overrideWith((ref) async => null),
            travelIsForeignProvider.overrideWith((ref) async => false),
          ],
          child: MaterialApp(theme: darkTheme(), home: const AdvisorScreen()),
        ),
      );
      await tester.pump();
      expect(find.byTooltip('Store filters'), findsOneWidget);
      await tester.tap(find.byTooltip('Search'));
      await tester.pump();
      expect(find.byTooltip('Close search'), findsOneWidget);
      handle.dispose();
    });
  });
}

class _StoresView extends AdvisorViewNotifier {
  @override
  AdvisorView build() => AdvisorView.stores;
}

class _Off extends NearbyEnabledNotifier {
  @override
  bool build() => false;
}
