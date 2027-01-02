import '../models/reward_category.dart';

class NearbyMerchant {
  final String id;
  final String name;
  final String? category;

  /// Google Places `primaryType` string (e.g. `'restaurant'`). Stored in the
  /// `foursquare_category_id` DB column — column name kept to avoid a
  /// complex SQLite ALTER TABLE.
  final String? placeType;

  final double lat;
  final double lng;
  final double distanceMi;

  /// Google Places `businessStatus` (`OPERATIONAL` / `CLOSED_TEMPORARILY`).
  /// Places closed for good are `NearbySearchResult.closedIds` instead, so only
  /// these two (or null when the API omitted it) ever reach here.
  final String? businessStatus;

  const NearbyMerchant({
    required this.id,
    required this.name,
    this.category,
    this.placeType,
    required this.lat,
    required this.lng,
    required this.distanceMi,
    this.businessStatus,
  });

  bool get isTemporarilyClosed => businessStatus == 'CLOSED_TEMPORARILY';

  /// Still searchable, but never a walk-in fence or resolution candidate.
  bool get walkinEligible => !const {
    'atm',
    'bus_stop',
    'lodging',
    'apartment_building',
    'apartment_complex',
  }.contains(placeType);
}

/// Merchant enriched with the user's best card for that merchant's
/// category - and, if the merchant name matches a `bonus_brand` the
/// user has a card for, the brand-specific bonus instead.
class NearbyMerchantWithReward {
  final NearbyMerchant merchant;
  final String? bestCardName;
  final double? bestRate;
  final String? bestCardImage;

  /// 'USD' (any cash back) | 'POINTS' | 'MILES' — drives "% vs x" formatting.
  final String? bestCurrency;

  /// Set when the best card costs more than it earns there; 0 when it is named
  /// only for its missing foreign fee (`unratedLine`).
  final double? bestCost;

  /// The ids of the cards that earn something there, best first.
  final List<String> cardOrder;

  /// Why no card is named there ([BestCardLookup.noCardByBrand]).
  final String? noCardReason;

  /// The free-form label the resolver tagged this merchant with
  /// ("Grocery", "Dining"). Kept around for display in the row.
  final String? resolvedLabel;

  /// Our enum bucket - drives the bottom-sheet category lookup.
  final RewardCategory? resolvedCategory;

  /// Non-null when the merchant name matched a brand bonus the user
  /// has. The bottom sheet should open with this brand highlighted.
  final String? matchedBrand;

  const NearbyMerchantWithReward({
    required this.merchant,
    this.bestCardName,
    this.bestRate,
    this.bestCardImage,
    this.bestCurrency,
    this.bestCost,
    this.cardOrder = const [],
    this.noCardReason,
    this.resolvedLabel,
    this.resolvedCategory,
    this.matchedBrand,
  });

  String get name => merchant.name;
  String? get category => merchant.category;
  double get distanceMi => merchant.distanceMi;
  bool get isTemporarilyClosed => merchant.isTemporarilyClosed;
}
