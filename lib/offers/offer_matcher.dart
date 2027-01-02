import '../api/brand_resolver.dart';
import '../api/reward_category_mapper.dart';
import '../models/reward_category.dart';
import 'offer_models.dart';

/// Compares store names the strict way, for `OfferIndex`.
class OfferMatcher {
  OfferMatcher([BrandResolver? brands])
    : _brands = brands ?? BrandResolver.fromDefaultRegistry();

  final BrandResolver _brands;

  /// Letters and digits only, without a trailing company form or `.com`.
  static String key(String name) => name
      .toLowerCase()
      .replaceAll(RegExp(r'\.com\b'), '')
      .replaceAll(RegExp(r"[®™'’.]"), '')
      .replaceAll('&', ' and ')
      .replaceAll(RegExp('[^a-z0-9]+'), ' ')
      .trim()
      .replaceFirst(RegExp(r'\s+(?:inc|llc|co|usa|us)$'), '');

  /// The brand a store is, however its name is written.
  String? brandOf(String storeName) => _brands.resolve(storeName);

  /// The registry brand whose name or alias is the whole of [store].
  String? wholeBrand(String store) {
    final id = _brands.resolve(store);
    if (id == null) return null;
    final wanted = key(store);
    return brandNames(id).any((n) => key(n) == wanted) ? id : null;
  }

  /// The places an offer for a whole kind of store is for. Exactly these names,
  /// the ones U.S. Bank uses (January 2027); any other is a store's.
  static const _wholeKinds = {
    // "A restaurant or fast food restaurant", which most cafes are.
    'dining': {RewardCategory.dining, RewardCategory.coffee},
    'grocery': {RewardCategory.grocery},
    'home improvement': {RewardCategory.homeImprovement},
  };

  /// Whether [o] is for every [place] of a kind, as the card network files it.
  static bool isForKind(BankOffer o, RewardCategory place) =>
      o.bank == OfferBank.usBank &&
      (_wholeKinds[key(o.store)]?.contains(place) ?? false);

  /// Whether an offer the bank files under [offerCategory] can be for a [place]
  /// of that kind. Needed when only the name says it is the same store.
  static bool agrees(String? offerCategory, RewardCategory place) {
    final said = (offerCategory ?? '').toLowerCase();
    bool any(List<RewardCategory> kinds) => kinds.contains(place);
    if (said.contains('food') || said.contains('dining')) {
      return any([
        RewardCategory.dining,
        RewardCategory.coffee,
        RewardCategory.grocery,
      ]);
    }
    if (said.contains('grocer')) return any([RewardCategory.grocery]);
    if (said.contains('gas')) return place == RewardCategory.gas;
    if (said.contains('travel')) {
      return any([
        RewardCategory.hotels,
        RewardCategory.travel,
        RewardCategory.airlines,
        RewardCategory.carRentals,
      ]);
    }
    if (said.contains('pet')) return place == RewardCategory.pets;
    if (said.contains('shopping') || said.contains('home')) {
      return !any([
        RewardCategory.dining,
        RewardCategory.coffee,
        RewardCategory.gas,
        RewardCategory.hotels,
        RewardCategory.medical,
        RewardCategory.other,
      ]);
    }
    if (said.contains('entertainment')) {
      return any([RewardCategory.entertainment, RewardCategory.movieTheaters]);
    }
    if (said.contains('health')) {
      return any([
        RewardCategory.fitness,
        RewardCategory.medical,
        RewardCategory.drugStores,
      ]);
    }
    return false;
  }
}
