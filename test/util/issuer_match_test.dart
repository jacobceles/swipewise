import 'package:flutter_test/flutter_test.dart';
import 'package:swipewise/api/reward_engine.dart';
import 'package:swipewise/util/issuer_match.dart';

void main() {
  CardProduct card(String id, String issuer, String name) => CardProduct(
    id: id,
    issuer: issuer,
    displayName: name,
    catalogVersion: 't',
  );

  final venture = card('capitalone.venture', 'Capitalone', 'Venture Rewards');
  final miles = card('discover.miles', 'Discover', 'Discover it Miles');
  final milesMoved = card('discover.miles', 'Capitalone', 'Discover it Miles');

  test('bank labels match the catalog slug whatever the punctuation', () {
    final go = card('usbank.go', 'Usbank', 'Altitude Go');
    expect(bankSellsProduct('U.S. Bank', go), isTrue);
    expect(bankSellsProduct('Usbank', go), isTrue);
    expect(bankSellsProduct('Chase', go), isFalse);
    expect(bankSellsProduct('', go), isFalse);
  });

  test('a Discover login finds Discover cards before and after the move', () {
    expect(bankSellsProduct('Discover', miles), isTrue);
    expect(bankSellsProduct('Discover Bank', milesMoved), isTrue);
    expect(bankSellsProduct('Discover', venture), isFalse);
  });

  test('a Capital One login finds the Discover cards it has taken over', () {
    expect(bankSellsProduct('Capital One', venture), isTrue);
    expect(bankSellsProduct('Capital One', miles), isTrue);
    expect(bankSellsProduct('Capital One', milesMoved), isTrue);
    expect(bankSellsProduct('Chase', miles), isFalse);
  });

  test('the duplicate Capital One listing is never offered', () {
    final copy = card(
      'capitalone.discover-it-cash-back',
      'Capitalone',
      'Discover it Cash Back',
    );
    expect(bankSellsProduct('Capital One', copy), isFalse);
    expect(bankSellsProduct('Discover', copy), isFalse);
  });

  test('activation names both banks only for a Discover card that moved', () {
    expect(
      activationIssuer('Capital One', 'discover.cash-back'),
      'Discover or Capital One',
    );
    expect(activationIssuer('Discover', 'discover.cash-back'), 'Discover');
    expect(
      activationIssuer('Capital One', 'capitalone.venture'),
      'Capital One',
    );
  });

  test('a card search ignores marks, accents, case and double spaces', () {
    for (final (typed, name) in [
      ('altitude connect', 'U.S. Bank Altitude® Connect Visa Signature® Card'),
      ('Altitude®  Connect', 'U.S. Bank Altitude Connect'),
      ('visa infinite', 'Aéroplan® Visa* Infinite† Card'),
      ('aeroplan', 'Aéroplan® Visa* Infinite† Card'),
      ('atmos rewards', 'Atmos™ Rewards℠ Summit'),
      ('ion+', 'RBC ION+ Visa'),
    ]) {
      expect(
        cardSearchKey(name),
        contains(cardSearchKey(typed)),
        reason: '$typed in $name',
      );
    }
    expect(cardSearchKey('Sapphire'), isNot(contains(cardSearchKey('ion+'))));
    expect(cardSearchKey(' ® '), isEmpty);
  });
}
