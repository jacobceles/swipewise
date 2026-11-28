import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'auth_provider.dart';
import 'data_providers.dart';
import 'bank_sync_provider.dart';
import '../api/data_repository.dart';
import '../api/settings_repository.dart';
import '../nearby/place_roots.dart';

export '../api/settings_repository.dart' show DefaultScreen, AdvisorView;

String defaultScreenLabel(DefaultScreen s) {
  switch (s) {
    case DefaultScreen.transactions:
      return 'Transactions';
    case DefaultScreen.cards:
      return 'Cards';
    case DefaultScreen.advisor:
      return 'Advisor';
    case DefaultScreen.profile:
      return 'Profile';
  }
}

String advisorViewLabel(AdvisorView v) {
  switch (v) {
    case AdvisorView.stores:
      return 'Stores';
    case AdvisorView.categories:
      return 'Categories';
    case AdvisorView.brands:
      return 'Brands';
  }
}

final _settings = SettingsRepository(DataRepository());

class DefaultScreenNotifier extends Notifier<DefaultScreen> {
  @override
  DefaultScreen build() {
    final userId = ref.watch(authProvider.select((s) => s.userId));
    if (userId != null) {
      Future.microtask(() async {
        final loaded = await _settings.getDefaultScreen(userId);
        if (ref.mounted && state != loaded) state = loaded;
      });
    }
    return DefaultScreen.transactions;
  }

  Future<void> set(DefaultScreen s) async {
    final userId = ref.read(authProvider).userId;
    state = s;
    if (userId != null) await _settings.setDefaultScreen(userId, s);
  }
}

class AdvisorViewNotifier extends Notifier<AdvisorView> {
  @override
  AdvisorView build() {
    final userId = ref.watch(authProvider.select((s) => s.userId));
    if (userId != null) {
      Future.microtask(() async {
        final loaded = await _settings.getDefaultAdvisorView(userId);
        if (ref.mounted && state != loaded) state = loaded;
      });
    }
    return AdvisorView.stores;
  }

  Future<void> set(AdvisorView v) async {
    final userId = ref.read(authProvider).userId;
    state = v;
    if (userId != null) await _settings.setDefaultAdvisorView(userId, v);
  }
}

final defaultScreenProvider =
    NotifierProvider<DefaultScreenNotifier, DefaultScreen>(
      DefaultScreenNotifier.new,
    );

final advisorViewProvider = NotifierProvider<AdvisorViewNotifier, AdvisorView>(
  AdvisorViewNotifier.new,
);

class NearbyEnabledNotifier extends Notifier<bool> {
  @override
  bool build() {
    final auth = ref.watch(sessionProvider);
    if (auth.userId != null) {
      Future.microtask(() async {
        final loaded = await _settings.getNearbyEnabled(auth.userId!);
        if (ref.mounted && state != loaded) state = loaded;
      });
    }
    return true;
  }

  Future<void> setEnabled(bool enabled) async {
    final userId = ref.read(authProvider).userId;
    state = enabled;
    if (userId != null) await _settings.setNearbyEnabled(userId, enabled);
  }
}

class NearbyRadiusNotifier extends Notifier<int> {
  @override
  int build() {
    final auth = ref.watch(sessionProvider);
    if (auth.userId != null) {
      Future.microtask(() async {
        final loaded = await _settings.getNearbyRadiusMi(auth.userId!);
        if (ref.mounted && state != loaded) state = loaded;
      });
    }
    return 10;
  }

  Future<void> set(int miles) async {
    final userId = ref.read(authProvider).userId;
    state = miles;
    if (userId != null) await _settings.setNearbyRadiusMi(userId, miles);
  }
}

class NearbyDwellNotifier extends Notifier<Map<String, int>> {
  @override
  Map<String, int> build() {
    final auth = ref.watch(sessionProvider);
    if (auth.userId != null) {
      Future.microtask(() async {
        final loaded = await _settings.getDwellSecondsByCategory(auth.userId!);
        if (ref.mounted) state = loaded;
      });
    }
    return Map.of(SettingsRepository.defaultDwellSeconds);
  }

  Future<void> setSeconds(String category, int seconds) async {
    final userId = ref.read(authProvider).userId;
    final next = Map<String, int>.of(state)..[category] = seconds;
    state = next;
    if (userId != null) {
      await _settings.setDwellSecondsByCategory(userId, next);
    }
  }

  Future<void> resetToDefault() async {
    final userId = ref.read(authProvider).userId;
    final next = Map<String, int>.of(SettingsRepository.defaultDwellSeconds);
    state = next;
    if (userId != null) {
      await _settings.setDwellSecondsByCategory(userId, next);
    }
  }
}

final nearbyEnabledProvider = NotifierProvider<NearbyEnabledNotifier, bool>(
  NearbyEnabledNotifier.new,
);

final nearbyRadiusProvider = NotifierProvider<NearbyRadiusNotifier, int>(
  NearbyRadiusNotifier.new,
);

final nearbyDwellProvider =
    NotifierProvider<NearbyDwellNotifier, Map<String, int>>(
      NearbyDwellNotifier.new,
    );

class NearbyPlaceTypesNotifier extends Notifier<Set<String>> {
  @override
  Set<String> build() {
    final auth = ref.watch(sessionProvider);
    if (auth.userId != null) {
      Future.microtask(() async {
        final loaded = await _settings.getNearbyPlaceTypeIds(auth.userId!);
        // Guard on contents, not identity: `getNearbyPlaceTypeIds` returns a
        // fresh Set each call, so a bare `state = loaded` would notify
        // watchers (re-running the nearby chain) even when nothing changed.
        if (ref.mounted &&
            loaded != null &&
            (loaded.length != state.length || !loaded.containsAll(state))) {
          state = loaded;
        }
      });
    }
    return defaultEnabledPlaceRootIds;
  }

  Future<void> setAll(Set<String> ids) async {
    final userId = ref.read(authProvider).userId;
    state = ids;
    if (userId != null) await _settings.setNearbyPlaceTypeIds(userId, ids);
  }

  Future<void> toggle(String id) async {
    final next = Set<String>.of(state);
    if (!next.add(id)) next.remove(id);
    await setAll(next);
  }

  Future<void> resetToDefault() => setAll(defaultEnabledPlaceRootIds);
}

final nearbyPlaceTypesProvider =
    NotifierProvider<NearbyPlaceTypesNotifier, Set<String>>(
      NearbyPlaceTypesNotifier.new,
    );

class CardPreferenceOrderNotifier extends AsyncNotifier<List<String>> {
  @override
  Future<List<String>> build() async {
    final auth = ref.watch(authProvider);
    if (auth.userId == null) return const [];
    return _settings.getCardPreferenceOrder(auth.userId!);
  }

  Future<void> set(List<String> ids) async {
    final userId = ref.read(authProvider).userId;
    final next = List<String>.unmodifiable(ids);
    state = AsyncData(next);
    if (userId != null) {
      await _settings.setCardPreferenceOrder(userId, next);
    }
  }
}

final cardPreferenceOrderProvider =
    AsyncNotifierProvider<CardPreferenceOrderNotifier, List<String>>(
      CardPreferenceOrderNotifier.new,
    );

/// Flips true once `NearbyPermissionGate` has finished running (or was
/// skipped because we'd already asked). The Stores-tab nearby providers
/// watch this and return empty until it's true so their `Geolocator`
/// permission request doesn't race the gate's own prompts - that race
/// caused `permission_handler`'s bulk request to silently return null on
/// fresh installs, hiding the notification + activity-recognition dialogs.
class PermissionGateCompleteNotifier extends Notifier<bool> {
  @override
  bool build() => false;
  void markComplete() {
    if (!state) state = true;
  }

  /// Back to "asking" while the setup flow's permission screens are up (the
  /// first card can arrive after the gate was released), so the Stores tab
  /// and geofence registration don't request location under them.
  void hold() {
    if (state) state = false;
  }
}

final permissionGateCompleteProvider =
    NotifierProvider<PermissionGateCompleteNotifier, bool>(
      PermissionGateCompleteNotifier.new,
    );

/// Set by the welcome screen when a new user answers it: Home then opens the
/// setup flow at "Add your cards". Persisted in SQLite settings so if the app
/// dies before a card is added, the next launch resumes setup.
class SetupPendingNotifier extends Notifier<bool> {
  @override
  bool build() {
    final userId = ref.watch(authProvider.select((s) => s.userId));
    if (userId != null) {
      Future.microtask(() async {
        final loaded = await _settings.getSetupPending(userId);
        if (ref.mounted && state != loaded) state = loaded;
      });
    }
    return false;
  }

  Future<void> set(bool value) async {
    state = value;
    final userId = ref.read(authProvider).userId;
    if (userId != null) await _settings.setSetupPending(userId, value);
  }
}

final setupPendingProvider = NotifierProvider<SetupPendingNotifier, bool>(
  SetupPendingNotifier.new,
);

/// Whether the first-run welcome screen has already been answered.
///
/// `/` renders the welcome screen until this is true, which puts the
/// sign-in-or-skip choice ahead of everything else — including the setup
/// flow and its permission asks, which only start once `HomeScreen` builds.
class OnboardingSeenNotifier extends AsyncNotifier<bool> {
  /// Sticky for the life of the provider. Signing in re-keys `users.id` from
  /// the local UUID to the Firebase UID, which changes the value watched
  /// below and rebuilds this notifier — and that rebuild would re-read the
  /// flag under the *new* id, where nothing has been written yet, throwing
  /// the user back to the welcome screen at the exact moment they finished
  /// with it. Once answered, the answer stands.
  bool _answered = false;

  @override
  Future<bool> build() async {
    if (_answered) return true;
    final userId = ref.watch(authProvider.select((s) => s.userId));
    if (userId == null) {
      // The device-local identity is minted asynchronously on first launch,
      // so a null id here means "not known yet", not "new user". Answering
      // false would flash the welcome screen on *every* launch; instead stay
      // in `loading` and let the watch above rebuild us when the id lands.
      //
      // The delay is a floor, not a wait: if identity arrives first this
      // future is discarded. It only matters when identity never arrives at
      // all, and then falling through to the welcome screen is the right
      // failure — it is still skippable. Ten seconds matches the identity
      // timeout `HomeScreen` uses for the permission gate.
      return Future<bool>.delayed(const Duration(seconds: 10), () => false);
    }
    final seen = await _readSeen(userId);
    // Re-checked AFTER the await, and that is the whole point. Signing in
    // re-keys `users.id`, so a rebuild starts the moment the id changes —
    // which is *before* `markSeen` runs. That rebuild reads the flag under the
    // new uid (nothing written yet → false) and resolves *after* markSeen set
    // true, overwriting it and throwing the user back to the welcome screen.
    // Checking only at the top of build() misses this by construction.
    return _answered || seen;
  }

  /// The flag, retried: the first launch after an upgrade can lose a race for
  /// the database to a background job (2026-10-19), and a failed open is not
  /// cached, so a second read reopens it. Still failing → the error reaches
  /// the launch gate, which offers "Try again", never the welcome screen.
  Future<bool> _readSeen(String userId) async {
    for (var attempt = 1; ; attempt++) {
      try {
        return await _settings.getOnboardingSeen(userId);
      } catch (_) {
        if (attempt == 3) rethrow;
        await Future<void>.delayed(Duration(seconds: attempt));
      }
    }
  }

  /// Records that the choice was made, and shows the app immediately rather
  /// than waiting on the write.
  Future<void> markSeen() async {
    final userId = ref.read(authProvider).userId;
    _answered = true;
    // Written before the state flip, so an in-flight rebuild that re-reads the
    // database finds `true` rather than racing us to `false`. Belt and braces
    // with the `_answered` check in `build`.
    if (userId != null) await _settings.setOnboardingSeen(userId);
    if (ref.mounted) state = const AsyncData(true);
  }
}

final onboardingSeenProvider =
    AsyncNotifierProvider<OnboardingSeenNotifier, bool>(
      OnboardingSeenNotifier.new,
    );

/// "Include debit accounts" - when ON, Sophtron sync pulls deposit
/// accounts (checking/savings) alongside credit cards. Default OFF.
///
/// On change: flip immediately on the UI (state=enabled), then act:
///   - ON  → trigger a sync to backfill the deposit data.
///   - OFF → prune deposit rows locally so the UI reflects it without
///           waiting for the next sync.
/// Either direction gives instant feedback; "ON" still needs network.
class IncludeDebitAccountsNotifier extends Notifier<bool> {
  @override
  bool build() {
    final auth = ref.watch(authProvider);
    if (auth.userId != null) {
      Future.microtask(() async {
        final loaded = await _settings.getIncludeDebitAccounts(auth.userId!);
        if (ref.mounted && state != loaded) state = loaded;
      });
    }
    return false;
  }

  Future<void> setEnabled(bool enabled) async {
    final userId = ref.read(authProvider).userId;
    if (userId == null) return;
    state = enabled;
    await _settings.setIncludeDebitAccounts(userId, enabled);
    if (!ref.mounted) return;
    if (enabled) {
      // Backfill via a normal sync. Provider invalidates consumers when
      // it finishes.
      // ignore: unawaited_futures
      ref.read(bankSyncProvider.notifier).runSync();
    } else {
      // Cheap local-only prune so deposit txs / accounts disappear
      // immediately. Future syncs already skip them because the engine
      // reads the setting at run start.
      await ref.read(dataRepositoryProvider).pruneDebitBankData(userId);
      if (ref.mounted) ref.read(walletGenerationProvider.notifier).bump();
    }
  }
}

final includeDebitAccountsProvider =
    NotifierProvider<IncludeDebitAccountsNotifier, bool>(
      IncludeDebitAccountsNotifier.new,
    );
