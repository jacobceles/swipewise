import 'package:flutter_test/flutter_test.dart';
import 'package:swipewise/api/reward_category_mapper.dart';
import 'package:swipewise/offers/offer_matcher.dart';
import 'package:swipewise/offers/offer_models.dart';

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  setUpAll(() async {
    await initCategoryRegistry();
    await initBrandRegistry();
  });

  bool sure(
    String offerStore,
    String place, {
    String? category,
    String? placeType,
  }) => OfferMatcher().isSure(
    BankOffer(
      bank: OfferBank.chase,
      id: '1',
      store: offerStore,
      isPercent: true,
      value: 10,
      category: category,
    ),
    storeName: place,
    placeType: placeType,
  );

  test('a brand offer fits every store of that brand', () {
    expect(sure('Starbucks', 'Starbucks Coffee Company'), isTrue);
    expect(sure('Starbucks', "Dunkin'"), isFalse);
  });

  test('part of a brand is not the brand', () {
    expect(sure('Hyatt Las Vegas Hotels', 'Hyatt Regency Boston'), isFalse);
    expect(
      sure(
        'Hyatt Las Vegas Hotels',
        'Hyatt Regency Boston',
        category: 'TRAVEL',
        placeType: 'hotel',
      ),
      isFalse,
    );
  });

  test('without a brand: the same name and the right kind of place', () {
    const bowl = 'Harvest Bowl Kitchen';
    expect(
      sure(
        bowl,
        'HARVEST BOWL KITCHEN',
        category: 'FOOD',
        placeType: 'restaurant',
      ),
      isTrue,
    );
    expect(
      sure(bowl, bowl, category: 'FOOD', placeType: 'gas_station'),
      isFalse,
    );
    expect(sure(bowl, bowl, category: 'FOOD'), isFalse);
    expect(
      sure(bowl, bowl, category: 'OTHER', placeType: 'restaurant'),
      isFalse,
    );
    expect(
      sure(bowl, '$bowl Annex', category: 'FOOD', placeType: 'restaurant'),
      isFalse,
    );
  });

  test('spelling differences that mean nothing', () {
    expect(
      OfferMatcher.key("Fern & Field, Inc."),
      OfferMatcher.key('Fern and Field'),
    );
    expect(OfferMatcher.key('Tilden’s®'), OfferMatcher.key("Tilden's"));
  });
}
