import 'package:flutter_test/flutter_test.dart';
import 'package:swipewise/api/reward_category_mapper.dart';
import 'package:swipewise/models/reward_category.dart';
import 'package:swipewise/offers/offer_advice.dart';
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
    RewardCategory? kind,
  }) => OfferIndex([
    OfferWithCards(
      BankOffer(
        bank: OfferBank.chase,
        id: '1',
        store: offerStore,
        isPercent: true,
        value: 10,
        category: category,
      ),
      [
        (
          status: OfferStatus(
            login: OfferLogin.first(OfferBank.chase),
            offerId: '1',
            bankCardId: 'a',
            state: OfferState.added,
          ),
          card: null,
        ),
      ],
    ),
  ]).at(storeName: place, category: kind).isNotEmpty;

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
        kind: RewardCategory.hotels,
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
        kind: RewardCategory.dining,
      ),
      isTrue,
    );
    expect(
      sure(bowl, bowl, category: 'FOOD', kind: RewardCategory.gas),
      isFalse,
    );
    expect(sure(bowl, bowl, category: 'FOOD'), isFalse);
    expect(
      sure(bowl, bowl, category: 'OTHER', kind: RewardCategory.dining),
      isFalse,
    );
    expect(
      sure(bowl, '$bowl Annex', category: 'FOOD', kind: RewardCategory.dining),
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
