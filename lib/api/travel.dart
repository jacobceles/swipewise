import 'package:flutter/widgets.dart' show WidgetsBinding;

import 'package:geocoding/geocoding.dart';

import '../nearby/geofence_channel.dart';
import 'offline_country.dart';

/// Foreign-travel mode (N7) — where the user is, so the reward engine can rank
/// FX-fee-aware, and whether that is abroad, for the travel banner. The pieces
/// are kept as small pure functions (unit-testable); only
/// [countryForCoordinate] and [lookUpCountry] ask Android.

/// Maps a bank-account currency to the ISO-3166 alpha-2 country we treat as the
/// user's home. Only the currencies the app supports (USD/CAD); null otherwise.
String? homeCountryForCurrency(String? currency) {
  switch ((currency ?? '').toUpperCase()) {
    case 'USD':
      return 'US';
    case 'CAD':
      return 'CA';
    default:
      return null;
  }
}

/// The device's configured region — a home-country fallback for before the
/// first sync tags any transaction with a currency.
String? deviceLocaleCountry() => WidgetsBinding
    .instance
    .platformDispatcher
    .locale
    .countryCode
    ?.toUpperCase();

/// True only when [home] and [current] are both known and differ. Unknown on
/// either side → false: we never guess "abroad".
bool isForeignTravel({String? home, String? current}) {
  if (home == null || current == null) return false;
  return home.toUpperCase() != current.toUpperCase();
}

/// Offline US/CA polygon interiors first, then Android ([lookUpCountry]) for
/// uncertain points. Background fence registration may await this; UI rankings
/// use the non-blocking provider instead.
Future<String?> countryForCoordinate(double lat, double lng) async =>
    await OfflineCountry.countryAt(lat, lng) ?? await lookUpCountry(lat, lng);

/// The OS geocoder's country (free, no Places key). It needs data; without its
/// answer, the country of the mobile network the phone is on. Last, because
/// near a border that tower can stand on the other side.
Future<String?> lookUpCountry(double lat, double lng) async =>
    await _geocodedCountry(lat, lng) ?? await GeofenceChannel.networkCountry();

Future<String?> _geocodedCountry(double lat, double lng) async {
  try {
    final placemarks = await Geocoding()
        .placemarkFromCoordinates(lat, lng)
        .timeout(const Duration(seconds: 4));
    if (placemarks.isEmpty) return null;
    final iso = placemarks.first.isoCountryCode;
    return (iso == null || iso.isEmpty) ? null : iso.toUpperCase();
  } catch (_) {
    return null;
  }
}
