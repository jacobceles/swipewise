import 'dart:ui' show Locale;

import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
// ignore: depend_on_referenced_packages
import 'package:geocoding_platform_interface/geocoding_platform_interface.dart'
    as geo;
import 'package:swipewise/api/travel.dart';

/// N7 — the decision helpers behind foreign-travel mode.
void main() {
  TestWidgetsFlutterBinding.ensureInitialized();

  group('countryForCoordinate', () {
    const channel = MethodChannel('com.appsoflife/geofence');
    late _Geocoder geocoder;
    String? network;
    var asked = 0;

    setUp(() {
      final original = geo.GeocodingPlatformFactory.instance;
      geo.GeocodingPlatformFactory.instance = geocoder = _Geocoder();
      network = null;
      asked = 0;
      final messenger =
          TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
      messenger.setMockMethodCallHandler(channel, (call) async {
        expect(call.method, 'networkCountry');
        asked++;
        return network;
      });
      addTearDown(() {
        messenger.setMockMethodCallHandler(channel, null);
        if (original != null) geo.GeocodingPlatformFactory.instance = original;
      });
    });

    Future<String?> paris() => countryForCoordinate(48.8566, 2.3522);

    test('offline, the mobile network answers', () async {
      network = 'fr';
      expect(await paris(), 'FR');
    });
    test('the geocoder wins over a tower across the border', () async {
      network = 'ca';
      geocoder.country = 'US';
      expect(await countryForCoordinate(42.3314, -83.0458), 'US'); // Detroit
      expect(asked, 0);
    });
    test('well inside a country nothing is asked', () async {
      network = 'ca';
      expect(await countryForCoordinate(39.7392, -104.9903), 'US'); // Denver
      expect((geocoder.calls, asked), (0, 0));
    });
    test('airplane mode (empty) or no answer stays unknown', () async {
      network = '';
      expect(await paris(), isNull);
      network = null;
      expect(await paris(), isNull);
    });
    test('a phone without the channel stays unknown', () async {
      TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
          .setMockMethodCallHandler(channel, null);
      expect(await paris(), isNull);
    });
  });

  group('homeCountryForCurrency', () {
    test('maps the supported account currencies', () {
      expect(homeCountryForCurrency('USD'), 'US');
      expect(homeCountryForCurrency('usd'), 'US');
      expect(homeCountryForCurrency('CAD'), 'CA');
    });
    test('unknown / null / empty → null (no guess)', () {
      expect(homeCountryForCurrency('GBP'), isNull);
      expect(homeCountryForCurrency(null), isNull);
      expect(homeCountryForCurrency(''), isNull);
    });
  });

  group('isForeignTravel', () {
    test('different countries → abroad', () {
      expect(isForeignTravel(home: 'US', current: 'FR'), isTrue);
      expect(
        isForeignTravel(home: 'us', current: 'FR'),
        isTrue,
      ); // case-insensitive
    });
    test('same country → not abroad', () {
      expect(isForeignTravel(home: 'US', current: 'US'), isFalse);
      expect(isForeignTravel(home: 'US', current: 'us'), isFalse);
    });
    test('unknown on either side → not abroad (never guess)', () {
      expect(isForeignTravel(home: null, current: 'FR'), isFalse);
      expect(isForeignTravel(home: 'US', current: null), isFalse);
      expect(isForeignTravel(home: null, current: null), isFalse);
    });
  });
}

class _Geocoder extends geo.GeocodingPlatformFactory {
  String? country;
  int calls = 0;
  @override
  geo.Geocoding createGeocoding(geo.GeocodingCreationParams params) =>
      _Lookup(params, this);
}

class _Lookup extends geo.Geocoding {
  _Lookup(super.params, this.owner) : super.implementation();
  final _Geocoder owner;
  @override
  Future<List<geo.Placemark>> placemarkFromCoordinates(
    double latitude,
    double longitude, {
    Locale? locale,
  }) async {
    owner.calls++;
    if (owner.country == null) throw Exception('offline');
    return [geo.Placemark(isoCountryCode: owner.country)];
  }
}
