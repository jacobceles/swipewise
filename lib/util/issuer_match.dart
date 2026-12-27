import '../api/reward_category_mapper.dart' show stripDiacritics;
import '../api/reward_engine.dart' show CardProduct;

/// Collapses a bank or issuer label so spacing, case and punctuation can't
/// block a match: "U.S. Bank" and the catalog's "Usbank" both become "usbank".
String issuerKey(String s) =>
    s.toLowerCase().replaceAll(RegExp(r'[^a-z0-9]'), '');

/// What a card search compares: the query and each name both go through this,
/// so "altitude connect" finds "Altitude® Connect". For comparing only.
String cardSearchKey(String s) =>
    stripDiacritics(s.toLowerCase())
        .replaceAll(RegExp('[®™℠*†]'), '')
        .replaceAll(RegExp(r'\s+'), ' ')
        .trim();

/// Listed by Capital One as well as Discover; the `discover.*` card is the
/// real one. Holders keep it, but nobody is newly matched to it or offered it.
bool isDuplicateListing(CardProduct product) =>
    product.id == 'capitalone.discover-it-cash-back';

/// Whether [bank] (a linked bank's name, or a catalog issuer) sells [product].
///
/// Discover is part of Capital One, and the catalog may list its cards under
/// either. Discover logins keep working until every account has moved, so both
/// banks match the `discover.*` cards.
bool bankSellsProduct(String bank, CardProduct product) {
  final bankKey = issuerKey(bank);
  final productKey = issuerKey(product.issuer);
  if (bankKey.isEmpty || productKey.isEmpty) return false;
  if (isDuplicateListing(product)) return false;
  if (bankKey.contains('discover')) return _isDiscover(product.id);
  if (bankKey.contains('capitalone') && _isDiscover(product.id)) return true;
  return productKey.contains(bankKey) || bankKey.contains(productKey);
}

/// Who to name when a card's bonus has to be activated. A Discover account may
/// or may not have moved to Capital One yet, and we can't tell.
String activationIssuer(String displayIssuer, String cardProductId) =>
    displayIssuer == 'Capital One' && _isDiscover(cardProductId)
    ? 'Discover or Capital One'
    : displayIssuer;

bool _isDiscover(String cardProductId) => cardProductId.startsWith('discover.');
