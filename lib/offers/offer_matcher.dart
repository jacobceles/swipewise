import '../api/brand_resolver.dart';
import '../api/reward_category_mapper.dart';
import '../models/reward_category.dart';
import 'offer_models.dart';

/// Decides whether an offer is for the store at hand.
///
/// Sure or nothing: an offer named on arrival at the wrong store is worse than
/// one left in the list. "Hyatt Las Vegas Hotels" is not every Hyatt.
class OfferMatcher {
  OfferMatcher([BrandResolver? brands])
    : _brands = brands ?? BrandResolver.fromDefaultRegistry();

  final BrandResolver _brands;

  /// Letters and digits only, without a trailing company form or `.com`.
  static String key(String name) => name
      .toLowerCase()
      .replaceAll(RegExp(r"[®™'’.]"), '')
      .replaceAll('&', ' and ')
      .replaceAll(RegExp('[^a-z0-9]+'), ' ')
      .trim()
      .replaceFirst(RegExp(r'\s+(?:inc|llc|co|usa|us)$'), '');

  /// The registry brand whose name or alias is the whole of [store].
  String? wholeBrand(String store) {
    final id = _brands.resolve(store);
    if (id == null) return null;
    final wanted = key(store);
    return brandNames(id).any((n) => key(n) == wanted) ? id : null;
  }

  /// [placeType] is Google's primary type, null when the place is a brand or
  /// a merchant without one.
  bool isSure(
    BankOffer offer, {
    required String storeName,
    String? brandId,
    String? placeType,
  }) {
    final offerBrand = wholeBrand(offer.store);
    if (offerBrand != null) {
      return offerBrand == (brandId ?? _brands.resolve(storeName));
    }
    if (key(offer.store) != key(storeName)) return false;
    // Same name, no brand to confirm it: the kind of place has to agree.
    final place = categoryForPlaceType(placeType);
    return place != null && _agrees(offer.category, place);
  }

  static bool _agrees(String? offerCategory, RewardCategory place) {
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
