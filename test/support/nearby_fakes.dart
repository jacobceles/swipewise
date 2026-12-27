import 'dart:async';

import 'package:flutter_test/flutter_test.dart';
import 'package:geolocator/geolocator.dart';
// ignore: depend_on_referenced_packages
import 'package:geocoding_platform_interface/geocoding_platform_interface.dart'
    as geo;
import 'package:material_ui/material_ui.dart';
import 'package:swipewise/api/brand_resolver.dart';
import 'package:swipewise/api/data_repository.dart';
import 'package:swipewise/api/types.dart';
import 'package:swipewise/models/card.dart';
import 'package:swipewise/models/insights.dart';
import 'package:swipewise/nearby/merchant.dart';
import 'package:swipewise/nearby/merchant_search_provider.dart';
import 'package:swipewise/nearby/tile_cache.dart';
import 'package:swipewise/providers/nearby_providers.dart';
import 'package:swipewise/providers/settings_provider.dart';

/// What the Stores list asks of Android, the search and the wallet.

Position positionAt((double, double) place, [Duration age = Duration.zero]) =>
    Position(
      latitude: place.$1,
      longitude: place.$2,
      timestamp: DateTime.now().subtract(age),
      accuracy: 5,
      altitude: 0,
      altitudeAccuracy: 0,
      heading: 0,
      headingAccuracy: 0,
      speed: 0,
      speedAccuracy: 0,
    );

class FakeAndroid extends GeolocatorPlatform {
  Position? last;
  Future<Position?>? slowLast;
  Position? fix;
  Future<Position>? pending;
  int requests = 0;
  bool on = true;

  @override
  Future<bool> isLocationServiceEnabled() async => on;

  @override
  Future<LocationPermission> checkPermission() async =>
      LocationPermission.whileInUse;

  @override
  Future<Position?> getLastKnownPosition({
    bool forceLocationManager = false,
  }) async => slowLast ?? last;

  @override
  Future<Position> getCurrentPosition({LocationSettings? locationSettings}) {
    requests++;
    if (pending case final wait?) return wait;
    return fix == null ? Completer<Position>().future : Future.value(fix);
  }
}

class FakeGeocoder extends geo.GeocodingPlatformFactory {
  var answer = Completer<List<geo.Placemark>>();
  @override
  geo.Geocoding createGeocoding(geo.GeocodingCreationParams params) =>
      _Lookup(params, this);
}

class _Lookup extends geo.Geocoding {
  _Lookup(super.params, this.owner) : super.implementation();
  final FakeGeocoder owner;
  @override
  Future<List<geo.Placemark>> placemarkFromCoordinates(
    double latitude,
    double longitude, {
    Locale? locale,
  }) => owner.answer.future;
}

class NoCache extends TileCache {
  @override
  Future<NearbySearchResult?> read({
    required double lat,
    required double lng,
    String queryKey = '',
    bool allowDegraded = false,
  }) async => null;

  @override
  Future<NearbySearchResult?> readFallback({
    required double lat,
    required double lng,
    String queryKey = '',
    double maxDistanceM = 1000,
  }) async => null;

  @override
  Future<NearbySearchResult> write({
    required String userId,
    required double lat,
    required double lng,
    required NearbySearchResult result,
    String queryKey = '',
  }) async => result;
}

class FakeSearch extends Fake implements MerchantSearchProvider {
  int calls = 0;
  bool fails = false;

  /// Holds the next search until completed.
  Completer<void>? hold;
  bool partial = false;
  List<String> stores = ['S'];
  Set<String> closed = const {};

  @override
  Future<void> resetCircuitBreaker() async {}

  @override
  Future<NearbySearchResult> nearbyCovered({
    required double lat,
    required double lng,
    required int radiusMi,
    Set<String>? categoryIds,
  }) async {
    calls++;
    final wait = hold;
    hold = null;
    await wait?.future;
    if (fails) throw Exception('offline');
    return NearbySearchResult(
      merchants: [
        for (final s in stores)
          NearbyMerchant(id: s, name: s, lat: lat, lng: lng, distanceMi: 0),
      ],
      centerLat: lat,
      centerLng: lng,
      coveredM: partial ? 0 : 1000,
      partial: partial,
      closedIds: closed,
    );
  }
}

class FakeRepo extends Fake implements DataRepository {
  final countries = <String?>[];

  @override
  BrandResolver loadBrandResolver() => BrandResolver.fromDefaultRegistry();

  @override
  Future<String?> homeCountry(String userId) async => 'US';

  @override
  Future<BestCardLookup> queryBestCardByCategory(
    String userId, {
    List<String> cardPreferenceOrder = const [],
    String? currentCountry,
  }) async {
    countries.add(currentCountry);
    return BestCardLookup.empty;
  }

  @override
  Future<CardPick?> queryBestCatchAllCard(
    String userId, {
    List<String> cardPreferenceOrder = const [],
    String? currentCountry,
  }) async => null;
}

/// Nothing found, nothing looked for.
const StoreList<NearbyMerchantWithReward> noStores = (place: null, stores: []);

class FakeCard extends Fake implements CardSummary {}

class NearbyOn extends NearbyEnabledNotifier {
  @override
  bool build() => true;
}

class NearbyOff extends NearbyEnabledNotifier {
  @override
  bool build() => false;
}

class GateDone extends PermissionGateCompleteNotifier {
  @override
  bool build() => true;
}

class FixedView extends AdvisorViewNotifier {
  FixedView(this.view);
  final AdvisorView view;

  @override
  AdvisorView build() => view;
}

class FixedRadius extends NearbyRadiusNotifier {
  @override
  int build() => 5;
}

class NoTypes extends NearbyPlaceTypesNotifier {
  @override
  Set<String> build() => const {};
}

class NoOrder extends CardPreferenceOrderNotifier {
  @override
  Future<List<String>> build() async => const [];
}
