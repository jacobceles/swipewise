import 'dart:io';

import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:swipewise/api/catalog_repository.dart';
import 'package:swipewise/api/engine_ranker.dart';
import 'package:swipewise/api/reward_category_mapper.dart';
import 'package:swipewise/api/reward_engine.dart';
import 'package:swipewise/models/insights.dart';
import 'package:swipewise/providers/data_providers.dart';

/// A subscription is billed at home, wherever the user is. A card listed only for
/// its missing foreign fee neither is a tip nor hides one. Nor does one of unknown value,
/// or one the store refuses.
void main() {
  /// The tip for a payment charged to `one`. [cards]: id → everyday rate (null:
  /// no rewards), foreign fee, network, point system.
  Future<String?> tip(
    Map<String, (double?, double, String, String)> cards, {
    String country = 'US',
    String? merchant,
  }) async {
    final container = ProviderContainer(
      overrides: [
        recurringPaymentsProvider.overrideWith(
          (_) async => RecurringPaymentsSummary(
            items: [
              RecurringPayment(
                id: 'r',
                chargedCardId: 'one',
                merchant: merchant,
              ),
            ],
            monthlyTotal: 0,
            paidThisMonth: 0,
          ),
        ),
        engineRankerProvider.overrideWith(
          (_) async => EngineRanker(
            snapshot: CatalogSnapshot(
              products: {
                for (final MapEntry(key: id, value: c) in cards.entries)
                  id: CardProduct(
                    id: id,
                    issuer: 'x',
                    displayName: id,
                    network: c.$3,
                    catalogVersion: 't',
                    foreignTxFeePct: c.$2,
                  ),
              },
              rulesByProduct: {
                for (final MapEntry(key: id, value: c) in cards.entries)
                  if (c.$1 case final rate?)
                    id: [
                      RewardRule(
                        ruleId: id,
                        productId: id,
                        kind: RewardRuleKind.baseline,
                        rate: rate,
                        pointSystemId: c.$4,
                      ),
                    ],
              },
              exclusionsByRule: const {},
              pointSystems: {
                for (final (id, cents) in [
                  ('usd', 1.0),
                  ('mr', 1.0),
                  ('other', 0.0),
                ])
                  id: PointSystem(
                    id: id,
                    displayName: id,
                    baselineCentValue: cents,
                  ),
              },
            ),
            linkedCards: [
              for (final id in cards.keys)
                LinkedCard(cardId: id, cardProductId: id, cardName: id),
            ],
            when: DateTime(2026),
            currentCountry: country,
          ),
        ),
      ],
    );
    addTearDown(container.dispose);
    final t = (await container.read(recurringSwitchTipsProvider.future))['r'];
    return t == null ? null : '${t.cardName} ${t.deltaLabel}';
  }

  test('abroad, the better earner is still the tip', () async {
    expect(
      await tip({
        'one': (1, 3, 'Visa', 'usd'),
        'two': (2, 3, 'Visa', 'usd'),
        'free': (null, 0, 'Visa', 'usd'),
      }, country: 'FR'),
      'two +1%',
    );
  });

  test('a trip changes no tip: a subscription is billed at home', () async {
    const cards = {
      'one': (1.0, 0.0, 'Visa', 'usd'),
      'two': (2.0, 3.0, 'Visa', 'usd'),
    };
    // Abroad two's fee would take more than it earns.
    expect(await tip(cards, country: 'FR'), 'two +1%');
    // Costco takes Mastercard in Canada, but this one is paid in the US.
    applyBrandsJson(File('assets/vocab/brands.json').readAsStringSync());
    addTearDown(resetBrandRegistry);
    expect(
      await tip(
        {...cards, 'refused': (3.0, 0.0, 'Mastercard', 'usd')},
        country: 'CA',
        merchant: 'Costco',
      ),
      'two +1%',
    );
  });

  test('a reward of unknown value is no tip and hides none', () async {
    // Abroad its missing fee ranks it first; the charged card pays one.
    const store = (4.0, 0.0, 'Visa', 'other');
    expect(
      await tip({'one': (1, 3, 'Visa', 'mr'), 'store': store}, country: 'FR'),
      isNull,
    );
    expect(
      await tip({
        'one': (1, 3, 'Visa', 'mr'),
        'two': (2, 3, 'Visa', 'mr'),
        'store': store,
      }, country: 'FR'),
      'two +1x',
    );
    // Charged to one: nothing to compare with.
    expect(
      await tip({'one': (1, 0, 'Visa', 'other'), 'two': (2, 0, 'Visa', 'mr')}),
      isNull,
    );
  });

  test('a card the store refuses is no tip and hides none', () async {
    applyBrandsJson(File('assets/vocab/brands.json').readAsStringSync());
    addTearDown(resetBrandRegistry);
    const cards = {
      'one': (1.0, 0.0, 'Visa', 'usd'),
      'two': (2.0, 0.0, 'Visa', 'usd'),
      'refused': (3.0, 0.0, 'Mastercard', 'usd'),
    };
    expect(await tip(cards, merchant: 'Costco'), 'two +1%');
    expect(await tip(cards, merchant: 'Some Shop'), 'refused +2%');
    expect(
      await tip({
        'one': cards['one']!,
        'refused': cards['refused']!,
      }, merchant: 'Costco'),
      isNull,
    );
    // Nor when the store is said to refuse the charged card too.
    expect(
      await tip({
        'one': (1, 0, 'Mastercard', 'usd'),
        'refused': cards['refused']!,
      }, merchant: 'Costco'),
      isNull,
    );
  });
}
