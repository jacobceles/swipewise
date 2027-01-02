import 'dart:convert';
import 'dart:io';
import 'dart:math' as math;

import 'package:flutter_test/flutter_test.dart';
import 'package:swipewise/api/reward_category_mapper.dart';
import 'package:swipewise/api/settings_repository.dart';
import 'package:swipewise/api/types.dart';
import 'package:swipewise/models/insights.dart';
import 'package:swipewise/models/reward_category.dart';
import 'package:swipewise/nearby/geofence_manager.dart';
import 'package:swipewise/nearby/merchant.dart';
import 'package:swipewise/nearby/tile_cache.dart';
import 'package:swipewise/offers/offer_advice.dart';

import '../offers/offer_samples.dart';

double _metres(double lat1, double lng1, double lat2, double lng2) {
  const r = 6371000.0;
  double rad(double d) => d * math.pi / 180;
  final dLat = rad(lat2 - lat1);
  final dLng = rad(lng2 - lng1);
  final a =
      math.pow(math.sin(dLat / 2), 2) +
      math.cos(rad(lat1)) *
          math.cos(rad(lat2)) *
          math.pow(math.sin(dLng / 2), 2);
  return r * 2 * math.atan2(math.sqrt(a), math.sqrt(1 - a));
}

NearbyMerchant _m(String id, double lat, double lng, double distanceMi) =>
    NearbyMerchant(
      id: id,
      name: id,
      lat: lat,
      lng: lng,
      distanceMi: distanceMi,
    );

void main() {
  test('automatic payload passes user waits and marks density', () {
    const dining = NearbyMerchant(
      id: 'dining',
      name: 'Cafe',
      placeType: 'restaurant',
      lat: 40,
      lng: -74,
      distanceMi: 0,
    );
    const gas = NearbyMerchant(
      id: 'gas',
      name: 'Fuel',
      placeType: 'gas_station',
      lat: 40,
      lng: -74,
      distanceMi: 0,
    );
    applyCategoriesJson(
      File('assets/vocab/categories.json').readAsStringSync(),
    );
    List<Map<String, dynamic>> payload(bool? dense) => buildPayloadForTest(
      merchants: const [dining, gas],
      lookup: const BestCardLookup(byCategory: {}, byBrand: {}),
      dense: dense,
    );
    final sparse = payload(false);
    expect(sparse.map((m) => m['dwell_seconds']), [10, 10]);
    expect(sparse.every((m) => m['dense'] == false), isTrue);
    final dense = payload(true);
    // Dart passes the user's wait; native GeofencePlugin applies the dense minimum.
    expect(dense.map((m) => m['dwell_seconds']), [10, 10]);
    expect(dense.every((m) => m['dense'] == true), isTrue);
    expect(payload(null).every((m) => !m.containsKey('dense')), isTrue);
  });
  test('transit pins stay searchable but are not walk-in candidates', () {
    for (final type in [
      'atm',
      'bus_stop',
      'lodging',
      'apartment_building',
      'apartment_complex',
    ]) {
      final merchant = NearbyMerchant(
        id: type,
        name: type,
        placeType: type,
        lat: 40,
        lng: -74,
        distanceMi: 0,
      );
      expect(merchant.name, type);
      expect(merchant.walkinEligible, isFalse);
    }
    expect(_m('shop', 40, -74, 0).walkinEligible, isTrue);
    expect(
      const NearbyMerchant(
        id: 'train',
        name: 'Train',
        placeType: 'train_station',
        lat: 40,
        lng: -74,
        distanceMi: 0,
      ).walkinEligible,
      isTrue,
    );
  });
  // A strip mall: three storefronts within 50 m, plus a pad site ~150 m away.
  const lat = 40.5014, lng = -74.8549;
  List<NearbyMerchant> stripMall({required bool userAtSouthEnd}) => [
    _m('kyoto', lat, lng, userAtSouthEnd ? 0.02 : 0.05),
    _m('atm', lat + 0.0002, lng, userAtSouthEnd ? 0.04 : 0.03),
    _m('lennys', lat + 0.0003, lng, userAtSouthEnd ? 0.05 : 0.01),
    _m('pad', lat + 0.0014, lng, 0.1),
  ];

  List<String> anchors(List<NearbyMerchant> ms) => [
    for (final c in clusterMerchantsForTest(ms, _metres)) c.anchor.id,
  ];

  test('the same places give the same fence ids wherever the user stands', () {
    // Distance-anchored clustering named this strip after whichever store was
    // nearest at registration, so a re-register mid-visit renamed the fence and
    // orphaned its running dwell timer.
    final a = anchors(stripMall(userAtSouthEnd: true));
    final b = anchors(stripMall(userAtSouthEnd: false).reversed.toList());
    expect(a.toSet(), b.toSet());
    expect(a.toSet(), {'atm', 'pad'});
  });

  test(
    'storefronts within 50 m share one fence; the pad site gets its own',
    () {
      final clusters = clusterMerchantsForTest(
        stripMall(userAtSouthEnd: true),
        _metres,
      );
      final mall = clusters.firstWhere((c) => c.anchor.id == 'atm');
      expect(
        {mall.anchor.id, ...mall.others.map((m) => m.id)},
        {'atm', 'kyoto', 'lennys'},
      );
      expect(
        clusters.any((c) => c.anchor.id == 'pad' && c.others.isEmpty),
        isTrue,
      );
    },
  );

  test(
    'clusters come closest first, so the merchant cap keeps the nearest',
    () {
      final clusters = clusterMerchantsForTest(
        stripMall(userAtSouthEnd: true),
        _metres,
      );
      expect(clusters.first.anchor.id, 'atm');
      expect(clusters.last.anchor.id, 'pad');
    },
  );

  // Policy 12 (owner, 2026-12-21): suburban alerts must land before the person
  // pays, so every kind waits 10 s; a moving check rechecks 10 s later, natively.
  // Dense waits are applied natively.
  test('every kind waits 10 s', () {
    expect(SettingsRepository.defaultDwellSeconds, const {
      'Dining': 10,
      'Coffee': 10,
      'Shopping': 10,
      'Big-box': 10,
      'Grocery': 10,
      'Gas': 10,
    });
    expect(GeofenceManager.fallbackDwellSeconds, 10);
  });

  test('Big-box stores take the Big-box wait; unknown kinds fall back', () {
    const dwell = {'Big-box': 300, 'Shopping': 120};
    expect(dwellSecondsFor('Department Stores', dwell), 300);
    expect(dwellSecondsFor('Wholesale', dwell), 300);
    expect(dwellSecondsFor('Shopping', dwell), 120);
    expect(dwellSecondsFor('ATM', dwell), GeofenceManager.fallbackDwellSeconds);
    expect(dwellSecondsFor(null, dwell), GeofenceManager.fallbackDwellSeconds);
    expect(dwellSecondsFor('Dining', const {'Dining': 10}), 10);
    expect(dwellSecondsFor('Coffee', const {'Coffee': 20}), 20);
  });

  test('a cached search covers only the user standing well inside it', () {
    // A dense-town search: complete out to 300 m from its centre.
    double left(double dLat) => TileCache.coverageLeftM(
      centerLat: lat,
      centerLng: lng,
      coveredM: 300,
      lat: lat + dLat,
      lng: lng,
    );
    expect(left(0), closeTo(300, 1));
    // ~100 m from the centre: still a hit (200 m to spare).
    expect(left(0.0009), greaterThanOrEqualTo(TileCache.edgeM));
    // ~500 m away (the Flemington arrival): outside, so search afresh.
    expect(left(0.0045), lessThan(0));
  });

  test('travel subcategory falls back to travel card when specific category missing', () {
    applyCategoriesJson(
      File('assets/vocab/categories.json').readAsStringSync(),
    );
    const travelPick = BestCardEntry(
      id: 'card-1',
      name: 'Venture X',
      rate: 2.0,
      currency: 'USD',
      category: RewardCategory.travel,
    );
    final lookup = BestCardLookup(
      byCategory: {RewardCategory.travel: travelPick},
      byBrand: {},
    );
    const hotel = NearbyMerchant(
      id: 'h1',
      name: 'Grand Hotel',
      placeType: 'hotel',
      lat: 40,
      lng: -74,
      distanceMi: 0.1,
    );
    final payload = buildPayloadForTest(
      merchants: const [hotel],
      lookup: lookup,
    );
    final options = (payload.single['options'] as List).cast<Map>();
    expect(options.single['best_card_name'], 'Venture X');
  });

  test('the alert is told what a card costs, only when it costs', () {
    applyCategoriesJson(
      File('assets/vocab/categories.json').readAsStringSync(),
    );
    applyBrandsJson(File('assets/vocab/brands.json').readAsStringSync());
    NearbyMerchant store(String name, String type) => NearbyMerchant(
      id: name,
      name: name,
      placeType: type,
      lat: 40,
      lng: -100,
      distanceMi: 0.05,
    );
    Map<Object?, Object?> costs(double? cost) {
      final payload = buildPayloadForTest(
        merchants: [
          store('Walmart', 'store'),
          store('Some Diner', 'restaurant'),
          store('Some Shop', 'store'),
        ],
        lookup: BestCardLookup(
          byCategory: {
            RewardCategory.dining: BestCardEntry(
              id: 'c',
              name: 'Card',
              rate: 1,
              category: RewardCategory.dining,
              cost: cost,
            ),
          },
          byBrand: {
            'walmart': BestCardEntry(
              id: 'c',
              name: 'Card',
              rate: 1,
              category: RewardCategory.other,
              cost: cost == null ? null : cost + 1,
            ),
          },
        ),
        catchAll: CardPick(
          id: 'c',
          name: 'Card',
          rate: 1,
          cost: cost == null ? null : cost + 2,
        ),
      );
      return {
        for (final z in payload)
          for (final o in (z['options'] as List).cast<Map>())
            if (o.containsKey('best_cost')) o['name']: o['best_cost'],
      };
    }

    expect(costs(0.5), {'Walmart': 1.5, 'Some Diner': 0.5, 'Some Shop': 2.5});
    expect(costs(null), isEmpty);
  });

  test('the alert names the best card there that has the offer', () {
    applyCategoriesJson(
      File('assets/vocab/categories.json').readAsStringSync(),
    );
    applyBrandsJson(File('assets/vocab/brands.json').readAsStringSync());
    final cards = [
      for (final id in ['a', 'b', 'c']) sampleCard(id, 'Card $id'),
    ];
    final offer = onCards(sampleOffer('Some Diner'), cards.sublist(0, 2));
    String? says(String name, String type, {bool category = false}) {
      BestCardEntry pick(List<String> order) => BestCardEntry(
        id: 'c',
        name: 'Card c',
        rate: 3,
        category: RewardCategory.dining,
        cardOrder: order,
      );
      final zone = buildPayloadForTest(
        merchants: [
          NearbyMerchant(
            id: name,
            name: name,
            placeType: type,
            lat: 40,
            lng: -100,
            distanceMi: 0.05,
          ),
        ],
        lookup: BestCardLookup(
          byCategory: {
            if (category) RewardCategory.dining: pick(['c', 'b', 'a']),
          },
          byBrand: const {},
        ),
        catchAll: const CardPick(
          id: 'c',
          name: 'Card c',
          rate: 1,
          cardOrder: ['c', 'a', 'b'],
        ),
        offers: OfferIndex([offer]),
        wallet: {for (final c in cards) c.cardId: c},
      ).single;
      return ((zone['options'] as List).single as Map)['offer'] as String?;
    }

    expect(
      says('Some Diner', 'restaurant', category: true),
      '10% back, up to \$5, on Card b or 1 more card',
    );
    expect(
      says('Some Diner', 'restaurant'),
      '10% back, up to \$5, on Card a or 1 more card',
      reason: 'the everyday order where no category is known',
    );
  });

  test('the alert is told why a store takes none of the cards', () {
    applyBrandsJson(File('assets/vocab/brands.json').readAsStringSync());
    Map<Object?, Object?> option(String name, {required bool category}) =>
        (buildPayloadForTest(
                  merchants: [
                    NearbyMerchant(
                      id: name,
                      name: name,
                      placeType: 'warehouse_store',
                      lat: 40,
                      lng: -100,
                      distanceMi: 0.05,
                    ),
                  ],
                  lookup: BestCardLookup(
                    byCategory: {
                      if (category)
                        RewardCategory.wholesale: const BestCardEntry(
                          id: 'c',
                          name: 'Card',
                          rate: 2,
                          category: RewardCategory.wholesale,
                        ),
                    },
                    byBrand: const {},
                    noCardByBrand: const {
                      'costco': 'Costco takes Mastercard only',
                    },
                  ),
                  catchAll: const CardPick(id: 'c', name: 'Card', rate: 1),
                ).single['options']
                as List)
            .cast<Map>()
            .single;
    for (final category in [true, false]) {
      final refused = option('Costco', category: category);
      expect(refused['best_card_name'], isNull);
      expect(refused['best_rate'], isNull);
      expect(refused['no_card_reason'], 'Costco takes Mastercard only');
      final other = option('Some Warehouse', category: category);
      expect(other['best_card_name'], 'Card');
      expect(other.containsKey('no_card_reason'), isFalse);
    }
  });

  // 2026-12-19: a dollar store 72 m away took the first of four slots ahead of the store
  // the owner was in, because "department stores" (a reward category that also holds dollar
  // stores, beauty and phone shops) gave it a big-box footprint. Size is physical: Google's
  // place type, or a big-format brand's main store.
  test('only physically big stores get the big-box footprint and fence', () {
    applyCategoriesJson(
      File('assets/vocab/categories.json').readAsStringSync(),
    );
    applyBrandsJson(File('assets/vocab/brands.json').readAsStringSync());
    NearbyMerchant store(String id, String name, String type) => NearbyMerchant(
      id: id,
      name: name,
      placeType: type,
      lat: 40.5,
      lng: -74.8,
      distanceMi: 0.05,
    );
    final cases = {
      store('dollar', 'Dollar General', 'discount_store'): 0,
      store('clothing', 'Burlington', 'clothing_store'): 0,
      store('beauty', 'Sephora', 'beauty_store'): 0,
      store('dept', 'Marshalls', 'department_store'): 80,
      store('walmart', 'Walmart Supercenter', 'supermarket'): 80,
      store('target', 'Target', 'discount_store'): 80,
      store('warehouse', 'Costco Wholesale', 'warehouse_store'): 80,
      store('fuel', 'Walmart Fuel Station', 'gas_station'): 0,
      store('rx', 'Walmart Pharmacy', 'pharmacy'): 0,
      // 2026-12-21: Google types chimney sweeps and contractors as home improvement
      // stores; one 33 m away led a main-street list ahead of the restaurant 8 m away.
      store('trade', 'Synthetic Chimney Sweep', 'home_improvement_store'): 0,
      store('depot', 'The Home Depot', 'home_improvement_store'): 80,
      store('lowes', "Lowe's Home Improvement", 'home_improvement_store'): 80,
    };
    final payload = buildPayloadForTest(
      merchants: cases.keys.toList(),
      lookup: const BestCardLookup(byCategory: {}, byBrand: {}),
    );
    for (final fence in payload) {
      final option = (fence['options'] as List).cast<Map>().single;
      final want = cases.entries
          .firstWhere((e) => e.key.id == option['merchant_id'])
          .value;
      expect(option['footprint_m'], want, reason: option['name'] as String);
      expect(
        fence['radius_m'],
        GeofenceManager.defaultMerchantRadiusM + want,
        reason: option['name'] as String,
      );
    }
  });

  test('every big-format brand exists in the brand vocabulary', () {
    final ids = (jsonDecode(
      File('assets/vocab/brands.json').readAsStringSync(),
    ) as List).map((b) => (b as Map)['brandId']).toSet();
    expect(GeofenceManager.bigBoxBrandIds.difference(ids), isEmpty);
  });

  test(
    'every big-box kind widens its fence by the footprint, 25 m when dense',
    () {
      applyCategoriesJson(
        File('assets/vocab/categories.json').readAsStringSync(),
      );
      const lookup = BestCardLookup(byCategory: {}, byBrand: {});
      for (final type in GeofenceManager.bigBoxPlaceTypes) {
        for (final dense in [false, true]) {
          final fence = buildPayloadForTest(
            merchants: [
              NearbyMerchant(
                id: 'synthetic_$type',
                name: 'Synthetic $type',
                placeType: type,
                lat: 40,
                lng: -100,
                distanceMi: 0,
              ),
            ],
            lookup: lookup,
            dense: dense,
          ).single;
          final footprint = dense
              ? GeofenceManager.denseBigBoxFootprintM
              : GeofenceManager.bigBoxFootprintM;
          final option = (fence['options'] as List).cast<Map>().single;
          expect(
            option['footprint_m'],
            footprint,
            reason: '$type dense=$dense',
          );
          expect(
            fence['radius_m'],
            GeofenceManager.defaultMerchantRadiusM + footprint,
            reason: '$type dense=$dense',
          );
          expect(fence['dense'], dense);
        }
      }
    },
  );

  test('a mall pin widens the fence only when no store shares it', () {
    applyCategoriesJson(
      File('assets/vocab/categories.json').readAsStringSync(),
    );
    ({int radius, Map<String, int> footprints}) fence(
      List<String> types, {
      required bool dense,
    }) {
      final f = buildPayloadForTest(
        merchants: [
          for (final (i, type) in types.indexed)
            NearbyMerchant(
              id: '$i $type',
              name: 'Synthetic $type',
              placeType: type,
              lat: 40,
              lng: -100,
              distanceMi: 0,
            ),
        ],
        lookup: const BestCardLookup(byCategory: {}, byBrand: {}),
        dense: dense,
        oneFence: true,
      ).single;
      return (
        radius: f['radius_m'] as int,
        footprints: {
          for (final o in (f['options'] as List).cast<Map>())
            o['place_type'] as String: o['footprint_m'] as int,
        },
      );
    }

    const mall = 'shopping_mall', small = 'clothing_store';
    const big = 'department_store';
    for (final (dense, reach) in [(false, 80), (true, 25)]) {
      // Whichever of the two anchors the fence.
      for (final types in [
        [mall, small],
        [small, mall],
      ]) {
        final shared = fence(types, dense: dense);
        expect(shared.radius, 100, reason: '$types dense=$dense');
        expect(shared.footprints, {mall: reach, small: 0});
      }
      expect(fence([mall], dense: dense).radius, 100 + reach);
      expect(fence([mall, mall], dense: dense).radius, 100 + reach);
      expect(fence([mall, big], dense: dense).radius, 100 + reach);
      expect(fence([mall, small, big], dense: dense).radius, 100 + reach);
    }
  });

  test('supermarkets get no big-box footprint; dense big-box is capped', () {
    applyCategoriesJson(
      File('assets/vocab/categories.json').readAsStringSync(),
    );
    const lookup = BestCardLookup(byCategory: {}, byBrand: {});
    NearbyMerchant store(String id, String type) => NearbyMerchant(
      id: id,
      name: 'Store $id',
      placeType: type,
      lat: 40,
      lng: -100,
      distanceMi: 0,
    );
    int footprint(String type, {required bool dense}) {
      final fence = buildPayloadForTest(
        merchants: [store(type, type)],
        lookup: lookup,
        dense: dense,
      ).single;
      final m = (fence['options'] as List).cast<Map>().single;
      expect(
        fence['radius_m'],
        GeofenceManager.defaultMerchantRadiusM + (m['footprint_m'] as int),
      );
      return m['footprint_m'] as int;
    }

    for (final dense in [false, true]) {
      expect(footprint('supermarket', dense: dense), 0);
      expect(footprint('discount_store', dense: dense), 0);
    }
    expect(footprint('department_store', dense: false), 80);
    expect(footprint('department_store', dense: true), lessThanOrEqualTo(25));
    expect(footprint('department_store', dense: true), greaterThan(0));
  });
}
