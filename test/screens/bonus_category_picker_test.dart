import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:google_fonts/google_fonts.dart';
import 'package:material_ui/material_ui.dart';
import 'package:swipewise/api/catalog_repository.dart';
import 'package:swipewise/api/data_repository.dart';
import 'package:swipewise/api/reward_engine.dart';
import 'package:swipewise/models/card.dart';
import 'package:swipewise/models/reward_category.dart';
import 'package:swipewise/providers/auth_provider.dart';
import 'package:swipewise/providers/data_providers.dart';
import 'package:swipewise/screens/bonus_category_picker_screen.dart';
import 'package:swipewise/theme/app_theme.dart';

void main() {
  setUpAll(() => GoogleFonts.config.allowRuntimeFetching = false);

  testWidgets('a catalog refresh keeps the picks, and shows the saved pick of '
      'a group it adds', (tester) async {
    tester.view.physicalSize = const Size(900, 1600);
    tester.view.devicePixelRatio = 1;
    addTearDown(tester.view.reset);
    List<String> groupIds(Ref ref) => [
      'g1',
      if (ref.watch(catalogGenerationProvider) > 0) 'g2',
    ];
    final container = ProviderContainer(
      overrides: [
        authProvider.overrideWith(_Auth.new),
        dataRepositoryProvider.overrideWithValue(_Repo()),
        cardsProvider.overrideWith(
          (ref) async => [
            CardSummary(
              cardId: 'a',
              source: 'manual',
              provider: 'X',
              name: 'Picker Card',
              accountType: 'CREDIT_CARD',
              txCount: 0,
              balance: 0,
            ),
          ],
        ),
        cardLinksProvider.overrideWith(
          (ref) async => const [
            LinkedCard(cardId: 'a', cardProductId: 'p', cardName: 'X'),
          ],
        ),
        bonusSelectionsProvider.overrideWith(
          (ref) async => const {
            'g1': {RewardCategory.dining},
            'g2': {RewardCategory.dining},
          },
        ),
        bonusSelectionGroupsProvider.overrideWith(
          (ref, _) async => [
            for (final id in groupIds(ref))
              BonusSelectionGroup(
                groupId: id,
                productId: 'p',
                choose: 1,
                mode: BonusSelectionMode.userChoice,
              ),
          ],
        ),
        catalogSnapshotProvider.overrideWith(
          (ref) async => CatalogSnapshot(
            products: const {},
            rulesByProduct: {
              'p': [
                for (final id in groupIds(ref))
                  for (final c in [
                    RewardCategory.dining,
                    RewardCategory.travel,
                  ])
                    RewardRule(
                      ruleId: '$id#${c.name}',
                      productId: 'p',
                      kind: RewardRuleKind.category,
                      category: c,
                      rate: 3,
                      pointSystemId: 'usd',
                      selectionGroup: id,
                    ),
              ],
            },
            exclusionsByRule: const {},
            pointSystems: const {},
          ),
        ),
      ],
    );
    addTearDown(container.dispose);
    await tester.pumpWidget(
      UncontrolledProviderScope(
        container: container,
        child: MaterialApp(
          theme: darkTheme(),
          home: const BonusCategoryPickerScreen(cardId: 'a'),
        ),
      ),
    );
    await tester.pumpAndSettle();
    await tester.tap(find.text(RewardCategory.travel.label));
    await tester.pumpAndSettle();

    /// The picked row's border color, per group in order, for [c].
    List<bool> picked(RewardCategory c) => [
      for (final row in tester.widgetList<Container>(
        find.ancestor(
          of: find.text(c.label),
          matching: find.byWidgetPredicate(
            (w) => w is Container && w.decoration is BoxDecoration,
          ),
        ),
      ))
        ((row.decoration! as BoxDecoration).border! as Border).top.color ==
            AppColors.primary,
    ];
    expect(picked(RewardCategory.travel), [true]);

    container.read(catalogGenerationProvider.notifier).bump();
    await tester.pumpAndSettle();
    expect(picked(RewardCategory.travel), [true, false]);
    expect(picked(RewardCategory.dining), [false, true]);

    // Nothing was saved, so the page stays and says so.
    await tester.tap(find.textContaining('Save selection'));
    await tester.pumpAndSettle();
    expect(find.text("Couldn't save. Try again."), findsOneWidget);
    expect(find.byType(BonusCategoryPickerScreen), findsOneWidget);
  });
}

class _Auth extends AuthNotifier {
  @override
  AuthState build() => AuthState(isLoggedIn: true, userId: 'u1');
}

class _Repo extends Fake implements DataRepository {
  @override
  final catalog = _Catalog();
}

/// Saves for an account that has left.
class _Catalog extends Fake implements CatalogRepository {
  @override
  Future<bool> setBonusSelection({
    required String userId,
    required String groupId,
    required String cardProductId,
    required Iterable<RewardCategory> categories,
    DateTime? at,
  }) async => false;
}
