import 'package:flutter_test/flutter_test.dart';
import 'package:swipewise/offers/offer_models.dart';
import 'package:swipewise/offers/offer_normalizer.dart';

/// The wordings are the banks' standard ones; stores and amounts are made up.
void main() {
  Map<String, Object?> raw({
    String kind = 'percent',
    Object? amount = 10,
    Object? max,
    Object? min,
    Object? multi,
    String reward = '',
    String terms = '',
    Object? channels,
    Object? types,
    String store = 'Harvest Bowl',
    String ends = '2027-01-01T04:59:59Z',
  }) => {
    'id': 'o1',
    'store': store,
    'kind': kind,
    'amount': amount,
    'max': max,
    'min': min,
    'multi': multi,
    'reward': reward,
    'terms': terms,
    'channels': channels,
    'types': types,
    'starts': '2026-12-01T00:00:00Z',
    'ends': ends,
    'category': 'FOOD',
  };
  BankOffer read(Map<String, Object?> r, [OfferBank bank = OfferBank.chase]) =>
      OfferNormalizer.offer(bank, r)!;

  test('the maximum comes from the text when the field is empty', () {
    final o = read(
      raw(
        reward:
            'Earn 10% cash back on your Harvest Bowl purchase, including taxes '
            'and after any discounts, with a \$5.00 cash back maximum.',
      ),
    );
    expect(o.maxBack, 5);
    expect(o.rewardText, '10% back, up to \$5');
  });

  test('several uses: the field is the total, the text is per use', () {
    final o = read(
      raw(
        max: 12,
        reward: 'Earn 10% back on your first three payments, \$4 max.',
      ),
    );
    expect(o.maxBack, 4);
    expect(o.maxUses, 3);
    expect(o.subscription, isTrue);
  });

  test('a maximum for each use beats the total', () {
    double? max(double field, String reward) =>
        read(raw(max: field, reward: reward)).maxBack;
    expect(
      max(16, 'Limit of 2 statement credits up to \$8 each (total of \$16).'),
      8,
    );
    expect(
      max(
        60,
        'Receive up to \$30 in statement credit on each eligible payment, up '
        'to \$60 total per customer.',
      ),
      30,
    );
    expect(max(50, 'Limit of 2 statement credits (up to \$50 total).'), 50);
  });

  test('a dollar offer has a minimum and no maximum', () {
    final o = read(
      raw(
        kind: 'dollars',
        amount: 25,
        max: 25,
        reward: 'Earn \$25 back when you spend \$1,250 or more.',
      ),
    );
    expect(o.minSpend, 1250);
    expect(o.maxBack, isNull);
    expect(o.rewardText, '\$25 back');
  });

  test("a bank's floor of a few cents is no minimum", () {
    double? min(Object? field, [String terms = '']) =>
        read(raw(min: field, terms: terms)).minSpend;
    expect(min(0.2), isNull);
    expect(min(0.2, 'Minimum of \$20 required.'), 20);
    expect(min(3), 3);
  });

  test('how often it can be used', () {
    int? uses(String terms, {bool? multi}) =>
        read(raw(terms: terms, multi: multi)).maxUses;
    expect(uses('Offer valid one time only.'), 1);
    expect(uses('Offer valid on up to three redemptions.'), 3);
    expect(
      uses(
        'Cash back may be earned over multiple purchases until the \$5 maximum '
        'is reached. Offer valid one time only.',
      ),
      isNull,
    );
    expect(uses('', multi: false), 1);
    expect(uses('', multi: true), isNull);
  });

  group('where it works', () {
    OfferChannel where(String terms, [List<String>? channels]) =>
        read(raw(terms: terms, channels: channels)).channel;

    test('from the sentence that says so', () {
      expect(where('Offer valid online only.'), OfferChannel.online);
      expect(where('Offer valid in-store only.'), OfferChannel.inStore);
      expect(where('Offer valid in-store or online.'), OfferChannel.both);
      expect(
        where(
          'Offer valid only on the Tilden app or online at tilden.example.',
        ),
        OfferChannel.online,
      );
      expect(
        where(
          'Offer valid in-restaurant and for food purchases made online at US '
          'website harvest.example.',
        ),
        OfferChannel.both,
      );
      expect(
        where(
          'Offer valid in-store in the US and online at US website a.example '
          'only. Not valid for online orders shipped outside of the US.',
        ),
        OfferChannel.both,
      );
    });

    test('is unknown when the terms only mention a website', () {
      expect(
        where(
          'To cancel, please visit merchant website for details. Not valid for '
          'online orders shipped outside of the US.',
        ),
        OfferChannel.unknown,
      );
      expect(
        where('With 100+ stores and online shopping, we have it all.'),
        OfferChannel.unknown,
      );
    });

    test('is unknown when field and terms disagree', () {
      expect(
        where('Offer valid online only.', ['In Store', 'Online']),
        OfferChannel.unknown,
      );
      expect(where('', ['In Store', 'Online']), OfferChannel.both);
      expect(
        where('Offer valid online only.', ['Online']),
        OfferChannel.online,
      );
      expect(where('Pay at the pump.', ['Pay at pump']), OfferChannel.pump);
    });

    test('"not valid in-store" is a limit, not a place', () {
      expect(
        where('Offer valid online only. Offer not valid in-store.'),
        OfferChannel.online,
      );
    });
  });

  test('subscriptions, by field or by terms', () {
    expect(read(raw(types: ['Subscription'])).subscription, isTrue);
    expect(
      read(raw(terms: 'Offer valid on first payment only.')).subscription,
      isTrue,
    );
    expect(read(raw(terms: 'Offer valid online only.')).subscription, isFalse);
  });

  test("the Freedom cards' quarterly 5% is a reward rate, not an offer", () {
    expect(
      OfferNormalizer.offer(
        OfferBank.chase,
        raw(
          store: 'Freedom Flex Quarterly Categories',
          amount: 5,
          min: 1500,
          reward:
              'Earn 5% cash back on up to \$1,500 in combined purchases on '
              'Grocery Stores and Dining.',
        ),
      ),
      isNull,
    );
  });

  test("the last day is the bank's, in winter and in summer", () {
    String? day(String ends) => read(raw(ends: ends)).endsOn;
    expect(day('2027-01-01T04:59:59Z'), '2026-12-31');
    expect(day('2026-07-01T03:59:59Z'), '2026-06-30');
    expect(day('2026-07-01T04:00:00Z'), '2026-07-01');
    // Clocks change March 14, 2027 at 07:00 UTC and back November 7 at 06:00.
    expect(day('2027-03-14T04:59:59Z'), '2027-03-13');
    expect(day('2027-03-15T03:59:59Z'), '2027-03-14');
    expect(day('2027-11-08T04:59:59Z'), '2027-11-07');
  });

  test('a record that makes no sense is dropped', () {
    for (final bad in <Object?>[
      null,
      'offer',
      {...raw(), 'id': 7},
      {...raw(), 'id': 'x' * 300},
      {...raw(), 'store': ''},
      {...raw(), 'kind': 'points'},
      raw(amount: -5),
      raw(amount: double.nan),
      raw(amount: 250),
      raw(amount: '10'),
    ]) {
      expect(
        OfferNormalizer.offer(OfferBank.chase, bad),
        isNull,
        reason: '$bad',
      );
    }
  });

  test('markup is removed from what people read', () {
    final o = read(raw(store: 'Fern &amp; Field', terms: '<p>One<br/>two</p>'));
    expect(o.store, 'Fern & Field');
    expect(o.terms, 'One two');
  });

  test('money back on a purchase', () {
    final percent = read(raw(max: 5, min: 10));
    expect(percent.backOn(9.99), isNull);
    expect(percent.backOn(20), 2);
    expect(percent.backOn(500), 5);
    expect(read(raw(kind: 'dollars', amount: 10, min: 50)).backOn(50), 10);
  });
}
