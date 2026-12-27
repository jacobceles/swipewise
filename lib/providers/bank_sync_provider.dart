import 'package:firebase_crashlytics/firebase_crashlytics.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';

import 'entitlement_provider.dart';
import 'auth_provider.dart';
import 'data_providers.dart';
import '../api/account_api.dart';
import '../api/bank_client.dart';
import '../api/card_link_service.dart';
import '../api/catalog_loader.dart';
import '../api/data_repository.dart';
import '../api/settings_repository.dart';
import '../api/sophtron_auth_service.dart';
import '../sync/bank_sync_engine.dart';
import '../sync/sync_progress_event.dart';
import '../util/async_mutex.dart';
import '../util/link_progress_notifier.dart';
import '../util/logger.dart';

/// Combined state exposed to the UI: latest result + the most recent
/// progress event. Screens (first-sync loading, sticky sync banner,
/// broken-bank chip, etc.) watch this for both end-of-run summaries and
/// per-step updates.
class BankSyncState {
  const BankSyncState({
    this.result,
    this.lastProgress,
    this.bankStatuses = const {},
    this.memberCount,
  });

  /// Latest completed sync result, or null if no sync has finished yet.
  final BankSyncResult? result;

  /// Most recent progress event emitted by the running sync (or the last
  /// one from a finished sync). null when no sync has started.
  final SyncProgressEvent? lastProgress;

  /// Live per-member status map, keyed by MemberID. Each value is the
  /// last `MemberCompleted` event for that member. The first-sync UI
  /// reads this for step-by-step "Loaded N accounts" rendering.
  final Map<String, MemberCompleted> bankStatuses;

  /// Number of banks the engine reported it's about to sync, derived
  /// from the `MembersListed` progress event. Null until that event
  /// arrives (very early in the run). Drives the
  /// "Syncing X of Y banks…" copy on the sticky progress banner —
  /// without it, the denominator would be unknown until the first
  /// `MemberCompleted` event lands.
  final int? memberCount;

  /// True when the engine has emitted `MembersListed` but `SyncCompleted`
  /// hasn't fired yet — i.e. we're in the per-member fan-out window
  /// and progress is meaningful. The sticky banner uses this to decide
  /// whether to render at all.
  bool get isPerMemberSyncing {
    final lp = lastProgress;
    if (lp == null) return false;
    if (lp is SyncCompleted) return false;
    return memberCount != null;
  }

  BankSyncState copyWith({
    BankSyncResult? result,
    SyncProgressEvent? lastProgress,
    Map<String, MemberCompleted>? bankStatuses,
    int? memberCount,
  }) => BankSyncState(
    result: result ?? this.result,
    lastProgress: lastProgress ?? this.lastProgress,
    bankStatuses: bankStatuses ?? this.bankStatuses,
    memberCount: memberCount ?? this.memberCount,
  );
}

class BankSyncNotifier extends Notifier<AsyncValue<BankSyncState>> {
  Future<void>? _inFlight;

  /// Forgets the running sync, which stops at its next request
  /// ([AccountApi.endedSessions]) and shows nothing any more. Done when it is.
  Future<void> clearForLogout() async {
    final running = _inFlight;
    _inFlight = null;
    state = const AsyncValue.data(BankSyncState());
    await running?.catchError((_) {});
  }

  late final DataRepository _repo;
  // Catalog layer: hydrate the bundled catalog and (re)bind synced cards to
  // catalog products so each card gets its rewards/perks/recommendations.
  final _catalogLoader = CatalogLoader();
  final _cardLinks = CardLinkService();
  late final SettingsRepository _settings;
  late final BankSyncEngine _engine;

  @override
  AsyncValue<BankSyncState> build() {
    _repo = ref.read(dataRepositoryProvider);
    _settings = SettingsRepository(_repo);
    _engine = ref.read(bankSyncEngineProvider);
    return const AsyncValue.data(BankSyncState());
  }

  /// [waitForMemberId] is forwarded to [BankSyncEngine.run]: when
  /// set, the engine waits for that MemberID to surface in
  /// `getMembersV2` before proceeding. Callers should set this only
  /// when they're triggering a sync *because* of a `createMember` they
  /// just completed (add-bank / reconnect), so the first post-link sync
  /// doesn't miss its own freshly-added bank or older sibling Members
  /// that the v2 index hasn't re-listed yet.
  ///
  /// [forceRefresh] bypasses the engine's per-bank re-scrape throttle. True for
  /// user gestures (pull-to-refresh, retry, add-bank, debit toggle); the
  /// automatic sync on app open passes false.
  Future<void> runSync({String? waitForMemberId, bool forceRefresh = true}) {
    if (_inFlight != null) return _inFlight!;
    final run = _runSync(
      waitForMemberId: waitForMemberId,
      forceRefresh: forceRefresh,
    );
    _inFlight = run;
    run.whenComplete(() {
      if (identical(_inFlight, run)) _inFlight = null;
    }).ignore();
    return run;
  }

  Future<void> _runSync({
    String? waitForMemberId,
    bool forceRefresh = true,
  }) async {
    final auth = ref.read(authProvider);
    if (!auth.isLoggedIn || auth.userId == null) {
      Log.w('bank-sync', 'runSync called without auth; skipping');
      return;
    }
    // Bank sync is tied to a Google account: the account service resolves
    // the aggregator Customer from its token. A local identity has none.
    if (!auth.hasSession) {
      Log.w(
        'bank-sync',
        'runSync called without a signed-in account; skipping',
      );
      return;
    }
    // Entitlement first, credentials second. Without Pro there is nothing to
    // sync; without credentials the request would fail at the aggregator. The
    // published build satisfies neither, which is what makes the bank-sync
    // code that ships alongside it inert.
    if (!ref.read(proEntitlementProvider) || !SophtronConfig.isConfigured) {
      Log.w('bank-sync', 'bank sync unavailable in this build; skipping');
      return;
    }
    // Coalesce double-taps. The first runSync flips `state.isLoading`
    // before its first await, so the second pull-to-refresh bails here
    // and waits for the first to finish.
    if (state.isLoading) {
      Log.i('bank-sync', 'runSync already in flight; ignoring re-entry');
      return;
    }
    final userId = auth.userId!;
    final session = AccountApi.endedSessions;
    void show(AsyncValue<BankSyncState> next) {
      if (ref.mounted && session == AccountApi.endedSessions) state = next;
    }

    // Flip to loading BEFORE the first await so the Cards-screen first-sync
    // UI appears immediately on the frame after the AddBank screen pops.
    show(const AsyncValue.loading());

    // Everything after `loading` is inside the try: any throw below (the lock,
    // a settings read, starting the run record) must end in an error state and
    // release the lock, never leave the UI spinning behind a held lock.
    void Function()? release;
    String? runId;
    final ownsLinkNotification = waitForMemberId != null;
    Future<void> finishEarly(String outcome, {int errors = 0}) async {
      final id = runId;
      if (id == null) return;
      try {
        await _repo.finishSyncRun(
          runId: id,
          memberCount: 0,
          cardCount: 0,
          txCount: 0,
          errorCount: errors,
          outcome: outcome,
        );
      } catch (e) {
        // Bookkeeping about a failure must not turn it into a second one.
        Log.w('bank-sync', 'could not record the $outcome run', e);
      }
    }

    try {
      // Serializes this run against a reconnect's wipe of the same bank's
      // rows (see AddBankV2Screen). Another sync can't be holding it: runSync
      // coalesces concurrent calls through `_inFlight`.
      release = await ref.read(bankDataLockProvider).acquire();

      final includeDebit = await _settings.getIncludeDebitAccounts(userId);
      final t0 = DateTime.now();
      final bankStatuses = <String, MemberCompleted>{};
      int? memberCount;
      final id = await _repo.startSyncRun(
        userId: userId,
        trigger: 'foreground',
      );
      runId = id;

      // Post-link sync: the Add Bank screen hands the link-progress
      // notification (and its backing Android foreground service) to us
      // here. Refresh it to a "syncing your cards" message so the
      // service stays foreground through this run — without that the
      // OS would put the Dart isolate to sleep mid-sync when the user
      // backgrounds the app, and the per-account fetches would all hit
      // `Failed host lookup`. Dismissed in `finally` regardless of
      // outcome so we always release the service hold.
      if (ownsLinkNotification) {
        // ignore: unawaited_futures
        LinkProgressNotifier.show(
          title: 'Setting up your cards',
          body: 'Loading accounts and recent transactions…',
          alert: false,
        );
      }

      // Was this user's first-ever successful sync done? Drives whether
      // the engine's orphan-cleanup pass is allowed to run — see the
      // comment block on that pass for why the gate exists. Read here
      // (not inside the engine) so the engine stays free of DB concerns.
      final firstSyncCompleted = await _repo.isFirstSyncCompleted(userId);

      // The account may have left while this waited for the lock. The engine
      // takes the session as it starts.
      AccountApi.checkSession(session);
      final result = await _engine.run(
        userId: userId,
        firstSyncCompleted: firstSyncCompleted,
        includeDebitAccounts: includeDebit,
        forceRefresh: forceRefresh,
        waitForMemberId: waitForMemberId,
        onProgress: (event) {
          if (event is MemberCompleted) {
            bankStatuses[event.memberId] = event;
          }
          if (event is MembersListed) {
            // Cache the denominator early so the sticky banner can show
            // "Syncing X of Y banks…" from the moment fan-out begins
            // rather than waiting for the first MemberCompleted.
            memberCount = event.count;
          }
          final prev = state.hasValue ? state.value : null;
          show(
            AsyncValue.data(
              BankSyncState(
                result: prev?.result,
                lastProgress: event,
                bankStatuses: Map.unmodifiable(bankStatuses),
                memberCount: memberCount,
              ),
            ),
          );
        },
      );

      // Catalog layer: hydrate the bundled catalog, then (re)bind synced cards
      // to catalog products + canonicalize their names/art. This is what gives
      // each card its rewards, perks, and recommendations. Failures here must
      // not fail the sync.
      var catalogChanged = false;
      try {
        final hydrate = await _catalogLoader.hydrateIfNeeded();
        catalogChanged = hydrate == CatalogLoadResult.loaded;
        await _cardLinks.seedLinks(userId);
      } catch (e) {
        Log.w('bank-sync', 'catalog link seeding failed (non-fatal)', e);
      }

      await _settings.setLastSyncAt(userId, DateTime.now().toUtc());
      await _repo.finishSyncRun(
        runId: id,
        memberCount: bankStatuses.length,
        cardCount: result.cardCount,
        txCount: result.txCount,
        errorCount: result.errors.length,
        outcome: result.errors.isEmpty ? 'ok' : 'partial',
      );

      // Flip `users.first_sync_completed_at` once. From the next sync
      // onward the engine's orphan-cleanup pass is allowed to run; on
      // this run it was skipped if `firstSyncCompleted == false` so
      // the local empty-DB doesn't get misread as "the user has no
      // banks." Stamp it even on partial outcomes — at least one
      // Member made it through, the user is past the recovery window.
      if (!firstSyncCompleted) {
        await _repo.markFirstSyncCompleted(
          userId: userId,
          at: DateTime.now().toUtc(),
        );
      }

      // Re-fire data providers - they read tables we just wrote.
      ref.read(walletGenerationProvider.notifier).bump();
      // The catalog snapshot doesn't watch that (it's the global catalog,
      // not user sync data), but this sync just re-hydrated it. When the bundle
      // actually changed, refresh the in-memory snapshot so the engine ranks
      // off the new catalog instead of the boot-time copy — otherwise catalog
      // fixes only reach rankings on a full app restart.
      if (catalogChanged) {
        ref.invalidate(catalogSnapshotProvider);
      }

      show(
        AsyncValue.data(
          BankSyncState(
            result: result,
            lastProgress: SyncCompleted(result),
            bankStatuses: Map.unmodifiable(bankStatuses),
            memberCount: memberCount,
          ),
        ),
      );
      final ms = DateTime.now().difference(t0).inMilliseconds;
      Log.i(
        'bank-sync',
        'completed in ${ms}ms: cards=${result.cardCount} '
            'txs=${result.txCount} errors=${result.errors.length}',
      );
    } on SessionEnded {
      Log.i('bank-sync', 'stopped: the account is leaving');
      await finishEarly('cancelled');
    } catch (e, st) {
      Log.e('bank-sync', 'sync failed', e, st);
      // A protocol exception means Sophtron's response no longer matches what
      // BankClient parses — an aggregator-side API change, not the usual
      // network/auth failure. It needs its own Crashlytics reason so it isn't
      // buried in the `sync_failed` bucket: one is "a sync didn't work", the
      // other is "our integration is broken for everyone".
      final reason = e is SophtronProtocolException
          ? 'sophtron_protocol_drift'
          : 'sync_failed';
      show(AsyncValue.error(e, st));
      try {
        // ignore: unawaited_futures
        FirebaseCrashlytics.instance.recordError(
          e,
          st,
          reason: reason,
          fatal: false,
        );
      } catch (reportError) {
        Log.w('bank-sync', 'could not report the failed run', reportError);
      }
      await finishEarly('failed', errors: 1);
    } finally {
      release?.call();
      if (ownsLinkNotification) {
        // ignore: unawaited_futures
        LinkProgressNotifier.dismiss();
      }
    }
  }
}

/// True on the transition that means a sync really finished: the engine's
/// completion event. Progress events and a logout reset are not completions,
/// and an error never is.
bool bankSyncJustSucceeded(
  AsyncValue<BankSyncState>? prev,
  AsyncValue<BankSyncState> next,
) {
  if (next is! AsyncData<BankSyncState>) return false;
  return next.value.lastProgress is SyncCompleted &&
      prev?.value?.lastProgress is! SyncCompleted;
}

/// The engine [BankSyncNotifier] runs; a seam for tests.
final bankSyncEngineProvider = Provider<BankSyncEngine>(
  (ref) => BankSyncEngine(ref.read(dataRepositoryProvider)),
);

/// Held by a bank sync and by a reconnect's wipe of the replaced login's
/// rows, so the two never interleave writes to the same bank's rows. Both run
/// on the UI isolate (there is no background bank sync), so an in-process
/// lock is enough.
final bankDataLockProvider = Provider<AsyncMutex>((_) => AsyncMutex());

final bankSyncProvider =
    NotifierProvider<BankSyncNotifier, AsyncValue<BankSyncState>>(
      BankSyncNotifier.new,
    );
