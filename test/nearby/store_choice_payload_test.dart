import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:geolocator/geolocator.dart';
import 'package:sqflite_common_ffi/sqflite_ffi.dart';
import 'package:swipewise/api/data_repository.dart';
import 'package:swipewise/api/database_helper.dart';
import 'package:swipewise/nearby/geofence_manager.dart';
import 'package:swipewise/nearby/location_service.dart';
import 'package:swipewise/nearby/merchant.dart';
import 'package:swipewise/nearby/merchant_search_provider.dart';
import 'package:swipewise/nearby/tile_cache.dart';

/// Native reads mutes and picks from the registration, never from swipewise.db.
void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  sqfliteFfiInit();

  test('registration carries picks and mutes per option, after the user '
      'seed', () async {
    DatabaseHelper.setTestDatabaseFactory(
      () => databaseFactoryFfi.openDatabase(
        inMemoryDatabasePath,
        options: OpenDatabaseOptions(
          version: 1,
          onConfigure: (db) => db.execute('PRAGMA foreign_keys = ON'),
          onCreate: (db, _) => DatabaseHelper.bootstrapSchema(db),
        ),
      ),
    );
    final db = await DatabaseHelper().database;
    await db.insert('users', {'id': 'local:guest', 'identifier': 'You'});
    await db.insert('cards', {
      'id': 'card',
      'user_id': 'local:guest',
      'source': 'manual',
      'name': 'Card',
    });
    final repo = DataRepository();
    await repo.muteMerchant('local:guest', 'muted', 'Muted');
    await repo.recordStorePick('local:guest', 'picked');
    final pickedAt = (await db.query('store_picks')).single['picked_at'] as int;

    final calls = <MethodCall>[];
    const channel = MethodChannel('com.appsoflife/geofence');
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
        .setMockMethodCallHandler(channel, (call) async {
          calls.add(call);
          if (call.method == 'accountEpoch') return 7;
          if (call.method == 'optionRevision') {
            // A mute committed just after the revision read: the payload
            // must see it, or native would not know to keep it.
            await repo.muteMerchant('local:guest', 'plain', 'plain');
            return 3;
          }
          if (call.method == 'seedUserIfUnset') return true;
          if (call.method == 'registerSet') {
            return ((call.arguments as Map)['zones'] as List).length;
          }
          return null;
        });
    addTearDown(() async {
      TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
          .setMockMethodCallHandler(channel, null);
      await db.close();
      DatabaseHelper.setTestDatabaseFactory(null);
    });

    expect(
      await GeofenceManager(
        cache: TileCache(),
        search: _Search(),
        location: _Location(),
        repo: repo,
      ).ensureRegistered(userId: 'local:guest', enabled: true, radiusMi: 1),
      isTrue,
    );

    final methods = calls.map((c) => c.method).toList();
    final seed = methods.indexOf('seedUserIfUnset');
    expect(seed, greaterThanOrEqualTo(0));
    expect(seed, lessThan(methods.indexOf('registerSet')));
    expect(calls[seed].arguments, {
      'user_id': 'local:guest',
      'account_epoch': 7,
    });

    final payload =
        calls.firstWhere((c) => c.method == 'registerSet').arguments as Map;
    expect(payload['option_revision'], 3);
    final options = {
      for (final z in payload['zones'] as List)
        for (final o in (z as Map)['options'] as List)
          (o as Map)['merchant_id']: o,
    };
    expect(options.keys.toSet(), {'picked', 'plain', 'muted'});
    expect(options['picked']!['picked_at'], pickedAt);
    expect(options['plain']!.containsKey('picked_at'), isFalse);
    expect(options['muted']!['muted'], isTrue);
    expect(options['plain']!['muted'], isTrue);
    expect(options['picked']!.containsKey('muted'), isFalse);
  });
}

class _Location extends LocationService {
  @override
  Future<({double lat, double lng, double accuracyM})> getOneShot({
    bool sharp = false,
  }) async => (lat: 39.74, lng: -104.99, accuracyM: 10.0);
  @override
  Future<LocationPermission> currentPermission() async =>
      LocationPermission.always;
}

class _Search extends MerchantSearchProvider {
  @override
  Future<NearbySearchResult> nearbyCovered({
    required double lat,
    required double lng,
    required int radiusMi,
    Set<String>? categoryIds,
  }) async => NearbySearchResult(
    centerLat: 39.74,
    centerLng: -104.99,
    coveredM: 1000,
    merchants: [
      // About 110 m apart: three fences, not one cluster.
      for (final (i, id) in ['picked', 'plain', 'muted'].indexed)
        NearbyMerchant(
          id: id,
          name: id,
          placeType: 'store',
          lat: 39.74 + i * 0.001,
          lng: -104.99,
          distanceMi: 0,
        ),
    ],
  );
}
