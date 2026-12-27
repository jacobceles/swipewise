import 'package:firebase_core/firebase_core.dart';
import 'package:firebase_crashlytics/firebase_crashlytics.dart';
import 'package:flutter/foundation.dart';
import 'package:material_ui/material_ui.dart';
import 'package:flutter/services.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';

import 'firebase_options.dart';
import 'api/app_check_service.dart';
import 'api/catalog_loader.dart';
import 'api/data_repository.dart';
import 'api/database_helper.dart';
import 'api/remote_asset_service.dart';
import 'api/reward_category_mapper.dart';
import 'api/settings_repository.dart';
import 'providers/app_effects.dart';
import 'nearby/google_places_provider.dart';
import 'nearby/geofence_manager.dart';
import 'nearby/location_service.dart';
import 'nearby/tile_cache.dart';
import 'providers/data_providers.dart';
import 'router.dart';
import 'screens/database_downgrade_screen.dart';
import 'theme/app_theme.dart';
import 'util/logger.dart';

Future<void> main() async {
  WidgetsFlutterBinding.ensureInitialized();
  await Firebase.initializeApp(options: DefaultFirebaseOptions.currentPlatform);

  // Device attestation for Worker calls. Must also be activated in the headless
  // geofence isolate below — App Check state is per-isolate.
  await AppCheckService.activate();
  // Start the first attestation now rather than inside the user's first nearby
  // search, where it shows up as a Stores tab that hangs. Not awaited.
  AppCheckService.warm();

  // Route uncaught Flutter framework + async Dart errors to Crashlytics.
  // `onError` covers async zone errors too (Flutter 3.3+), so no
  // `runZonedGuarded` wrapper is needed. Collection is left on in every build
  // (dev + prod are both registered Firebase apps) so tester and dev-device
  // failures surface during internal testing.
  // Silent errors are ones Flutter itself keeps out of release logs — chiefly
  // an image URL that failed to load (an issuer CDN's 504), which the widget
  // already covers with its fallback. They are not crashes.
  FlutterError.onError = (details) {
    if (details.silent) {
      FlutterError.presentError(details);
      return;
    }
    FirebaseCrashlytics.instance.recordFlutterFatalError(details);
  };
  PlatformDispatcher.instance.onError = (error, stack) {
    FirebaseCrashlytics.instance.recordError(error, stack, fatal: true);
    return true;
  };

  // Load brand + category recognition into the in-memory classifier registry
  // before the first sync. Tries the local R2 cache first (fast, offline-safe),
  // then falls back to the bundled asset. A background fetch primes the cache
  // for the next cold start. Fallback-safe: a bad asset leaves the table empty.
  final remoteAssets = RemoteAssetService();
  await initBrandRegistry(remote: remoteAssets);
  await initCategoryRegistry(remote: remoteAssets);

  // Launch gate: a database written by a newer build is refused on open
  // rather than wiped, and the user decides. Any other open failure is left
  // to surface where it always has, at the first real use (which retries).
  try {
    await DatabaseHelper().database;
  } on DatabaseDowngradeException catch (e) {
    Log.w('db', 'refusing to open: $e');
    runApp(
      DatabaseDowngradeApp(
        onReset: () async {
          await DatabaseHelper.deleteDatabaseFile();
          runApp(const ProviderScope(child: SwipeWiseApp()));
        },
      ),
    );
    return;
  } catch (_) {}

  runApp(const ProviderScope(child: SwipeWiseApp()));
}

class SwipeWiseApp extends ConsumerWidget {
  const SwipeWiseApp({super.key});

  @override
  Widget build(BuildContext context, WidgetRef ref) {
    final router = ref.watch(routerProvider);
    // Keep the app-lifetime side effects alive. They react to their own
    // inputs; rebuilding this widget never re-runs them.
    ref.watch(geofenceBootstrapProvider);
    ref.watch(popularBanksAutoRefreshProvider);

    return MaterialApp.router(
      title: 'SwipeWise',
      theme: darkTheme(),
      themeMode: ThemeMode.dark,
      routerConfig: router,
      builder: (context, child) =>
          CatalogStatusGate(child: child ?? const SizedBox.shrink()),
    );
  }
}

/// Wraps the app with a non-blocking banner when the rewards catalog can't be
/// loaded or needs a newer app build. Without it the failure is invisible — the
/// app silently shows stale/empty rewards. Renders nothing in the normal case.
class CatalogStatusGate extends ConsumerWidget {
  const CatalogStatusGate({super.key, required this.child});

  final Widget child;

  @override
  Widget build(BuildContext context, WidgetRef ref) {
    final result = ref.watch(catalogReadyProvider).asData?.value;
    final (String, bool)? notice = switch (result) {
      CatalogLoadResult.needsAppUpdate => (
        'Update SwipeWise to see the latest rewards — this version is behind the catalog.',
        false,
      ),
      CatalogLoadResult.error => (
        "Couldn't load the latest rewards. Showing what's saved on this device.",
        true,
      ),
      _ => null,
    };
    if (notice == null) return child;
    final scheme = Theme.of(context).colorScheme;
    return Column(
      children: [
        Material(
          color: scheme.errorContainer,
          child: SafeArea(
            bottom: false,
            child: Padding(
              padding: const EdgeInsets.fromLTRB(16, 10, 8, 10),
              child: Row(
                children: [
                  Expanded(
                    child: Text(
                      notice.$1,
                      style: TextStyle(
                        color: scheme.onErrorContainer,
                        fontSize: 13,
                      ),
                    ),
                  ),
                  if (notice.$2)
                    TextButton(
                      onPressed: () => ref.invalidate(catalogReadyProvider),
                      child: const Text('Retry'),
                    ),
                ],
              ),
            ),
          ),
        ),
        Expanded(child: child),
      ],
    );
  }
}

/// Entrypoint for the spawned-engine background re-registration. Triggered by
/// `BoundaryGeofenceReceiver` → `ReregisterWorker` when the user moves out of
/// the boundary geofence. Runs in its own isolate; reads user/settings from
/// disk and calls `GeofenceManager.ensureRegistered` directly (no Riverpod).
@pragma('vm:entry-point')
void geofenceReregisterEntrypoint() {
  WidgetsFlutterBinding.ensureInitialized();
  runReregisterHandshake(
    const MethodChannel('com.appsoflife/geofence-reregister'),
    _runGeofenceReregister,
  );
}

/// What native asks of one background registration.
typedef ReregisterRequest = ({
  /// What woke the worker (a diagnostics bucket).
  String trigger,

  /// Use saved stores only: no search, so nothing to pay for and no network.
  bool savedOnly,

  /// Where the phone was just measured; null to look for it.
  ({double lat, double lng})? at,
});

/// The background re-registration handshake: 'ready' pulls the arguments
/// native holds, [run] does the registration, and 'done' reports status ok,
/// false or error, and whether it searched (a paid lookup, which native
/// limits). Every exception reports error at once, so native never waits for
/// its timeout; anything but ok stays owed.
@visibleForTesting
Future<void> runReregisterHandshake(
  MethodChannel channel,
  Future<({bool ok, bool searched})> Function(ReregisterRequest request) run,
) async {
  String status;
  bool? searched;
  try {
    final args = await channel.invokeMethod<Map<Object?, Object?>>('ready');
    DatabaseHelper.upgradeElsewhere = args?['uiAlive'] == true;
    final lat = args?['lat'] as double?;
    final lng = args?['lng'] as double?;
    final result = await run((
      trigger: args?['trigger'] as String? ?? 'background',
      savedOnly: args?['savedOnly'] == true,
      at: lat == null || lng == null ? null : (lat: lat, lng: lng),
    ));
    status = result.ok ? 'ok' : 'false';
    searched = result.searched;
  } catch (e) {
    if (kDebugMode) {
      // ignore: avoid_print
      print('[reregister] failed: $e');
    }
    status = 'error';
  }
  try {
    await channel.invokeMethod<void>('done', {
      'status': status,
      'searched': ?searched,
    });
  } catch (_) {
    // Native gone (stopped or timed out): the run is already owed there.
  }
}

Future<({bool ok, bool searched})> _runGeofenceReregister(
  ReregisterRequest request,
) async {
  // Headless isolate: init Firebase so App Check (below) can attest this
  // isolate's Places calls.
  if (Firebase.apps.isEmpty) {
    await Firebase.initializeApp(
      options: DefaultFirebaseOptions.currentPlatform,
    );
  }

  // App Check is per-isolate, and this isolate calls Places through the Worker
  // via `GooglePlacesProvider` below. Without this the background path is
  // tokenless: geofences stop re-registering and arrival notifications stop,
  // with nothing logged. See `AppCheckService`.
  if (!request.savedOnly) {
    await AppCheckService.activate();
    // Overlaps the cold attestation with the DB work below, so the Places call
    // at the end of this entrypoint finds a token waiting instead of fetching
    // one.
    AppCheckService.warm();
  }
  final repo = DataRepository();
  final db = await DatabaseHelper().database;
  final users = await db.query('users', limit: 1);
  if (users.isEmpty) return (ok: true, searched: false);
  final userId = users.first['id'] as String;

  // The classifier registries are per-isolate in-memory state, and this
  // worker runs in its own headless isolate. Without loading them here,
  // `categoryForPlaceType`/`classifyLooseLabel` return `other` for EVERY
  // merchant and the brand resolver matches nothing — so every background-
  // registered fence got the catch-all card baked into its notification
  // ("Use United Explorer 1x" at a restaurant) while the foreground sheet,
  // with registries loaded, correctly ranked the real category (CSP 3x).
  final remoteAssets = RemoteAssetService();
  await initBrandRegistry(remote: remoteAssets);
  await initCategoryRegistry(remote: remoteAssets);

  final settings = SettingsRepository(repo);
  final enabled = await settings.getNearbyEnabled(userId);
  final radius = await settings.getNearbyRadiusMi(userId);
  final cardOrder = await settings.getCardPreferenceOrder(userId);
  final placeTypeIds = await settings.getNearbyPlaceTypeIds(userId);

  final manager = GeofenceManager(
    cache: TileCache(),
    search: GooglePlacesProvider(),
    location: LocationService(),
    repo: repo,
  );
  final ok = await manager.ensureRegistered(
    userId: userId,
    enabled: enabled,
    radiusMi: radius,
    cardPreferenceOrder: cardOrder,
    categoryIds: placeTypeIds ?? const {},
    trigger: request.trigger,
    savedOnly: request.savedOnly,
    at: request.at,
  );
  return (ok: ok, searched: manager.searched);
}
