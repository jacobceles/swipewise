import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:swipewise/api/catalog_repository.dart';
import 'package:swipewise/api/engine_ranker.dart';
import 'package:swipewise/api/reward_engine.dart';
import 'package:swipewise/models/insights.dart';
import 'package:swipewise/providers/data_providers.dart';

/// A subscription is paid from anywhere, so a card listed only for its missing
/// foreign fee neither is a tip nor hides one.
void main() {
  test('abroad, the better earner is still the tip', () async {
    CardProduct product(String id, double fee) => CardProduct(
      id: id,
      issuer: 'x',
      displayName: id,
      network: 'Visa',
      catalogVersion: 't',
      foreignTxFeePct: fee,
    );
    RewardRule base(String id, double rate) => RewardRule(
      ruleId: id,
      productId: id,
      kind: RewardRuleKind.baseline,
      rate: rate,
      pointSystemId: 'usd',
    );
    final container = ProviderContainer(
      overrides: [
        recurringPaymentsProvider.overrideWith(
          (_) async => const RecurringPaymentsSummary(
            items: [RecurringPayment(id: 'r', chargedCardId: 'one')],
            monthlyTotal: 0,
            paidThisMonth: 0,
          ),
        ),
        engineRankerProvider.overrideWith(
          (_) async => EngineRanker(
            snapshot: CatalogSnapshot(
              products: {
                'one': product('one', 3),
                'two': product('two', 3),
                'free': product('free', 0),
              },
              rulesByProduct: {
                'one': [base('one', 1)],
                'two': [base('two', 2)],
              },
              exclusionsByRule: const {},
              pointSystems: const {},
            ),
            linkedCards: [
              for (final id in ['one', 'two', 'free'])
                LinkedCard(cardId: id, cardProductId: id, cardName: id),
            ],
            when: DateTime(2026),
            currentCountry: 'FR',
          ),
        ),
      ],
    );
    addTearDown(container.dispose);
    final tips = await container.read(recurringSwitchTipsProvider.future);
    expect(tips['r']?.cardName, 'two');
    expect(tips['r']?.deltaLabel, '+1%');
  });
}
