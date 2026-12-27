import 'dart:async';

import 'package:flutter/scheduler.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'auth_provider.dart';
import 'settings_provider.dart';
import '../models/transaction.dart';
import '../models/card.dart';
import '../models/insights.dart';
import '../models/reward_category.dart';
import '../api/bank_client.dart';
import '../api/card_link_service.dart';
import '../api/catalog_loader.dart';
import '../api/catalog_repository.dart';
import '../api/data_repository.dart';
import '../api/engine_ranker.dart';
import '../api/reward_category_mapper.dart';
import '../api/reward_engine.dart';
import '../api/settings_repository.dart';
import '../api/types.dart';
import '../api/travel.dart';
import '../api/offline_country.dart';
import '../nearby/location_service.dart';
import '../nearby/merchant_search_provider.dart' show distanceMeters;
import '../util/logger.dart';

final dataRepositoryProvider = Provider((ref) => DataRepository());

/// The aggregator client screens call for one-off requests (disconnect,
/// reconnect cleanup). Stateless apart from its HTTP client; a seam for tests.
final bankClientProvider = Provider<BankClient>((ref) => BankClient());

/// Bumped whenever the wallet's tables change underneath the UI: a bank sync,
/// a restore, or a local edit that rewrites synced rows (disconnect, removing
/// a bank's cards, attaching history, pruning debit data). Every provider that
/// reads those tables watches it, so one bump re-reads them all.
class WalletGenerationNotifier extends Notifier<int> {
  @override
  int build() => 0;

  void bump() => state++;
}

final walletGenerationProvider =
    NotifierProvider<WalletGenerationNotifier, int>(
      WalletGenerationNotifier.new,
    );

/// Filter passed to `pagedTransactionsProvider.family`. Implemented as a
/// concrete class with `==`/`hashCode` based on element-equal lists so
/// two filters built from the same inputs in different widget rebuilds
/// compare equal — the prior record-of-`List<String>?` shape compared
/// the lists by identity and produced a fresh provider instance (and a
/// page-1 reset) every time the consuming widget rebuilt.
class TxFilter {
  TxFilter({
    this.q = '',
    List<String>? cardNames,
    List<String>? categories,
    this.startDate,
    this.endDate,
    this.spendOnly = false,
    this.merchantExact,
  }) : cardNames = cardNames == null
           ? null
           : List<String>.unmodifiable(_sortedCopy(cardNames)),
       categories = categories == null
           ? null
           : List<String>.unmodifiable(_sortedCopy(categories));

  final String q;
  final List<String>? cardNames;
  final List<String>? categories;
  final DateTime? startDate;
  final DateTime? endDate;

  /// When true, restrict to debits (spend). Used by the spend
  /// drilldown so its list matches the spend-only category totals;
  /// the main history leaves it false to show all activity.
  final bool spendOnly;

  /// Exact merchant name for the merchant-detail drilldown. When set, the
  /// query matches `merchant = ?` (falling back to `name`) instead of the
  /// fuzzy `q` LIKE, so the history agrees with the merchant's stat tiles.
  final String? merchantExact;

  static List<String> _sortedCopy(List<String> xs) {
    final out = List<String>.of(xs);
    out.sort();
    return out;
  }

  @override
  bool operator ==(Object other) {
    if (identical(this, other)) return true;
    if (other is! TxFilter) return false;
    return q == other.q &&
        startDate == other.startDate &&
        endDate == other.endDate &&
        spendOnly == other.spendOnly &&
        merchantExact == other.merchantExact &&
        _listEq(cardNames, other.cardNames) &&
        _listEq(categories, other.categories);
  }

  @override
  int get hashCode => Object.hash(
    q,
    startDate,
    endDate,
    spendOnly,
    merchantExact,
    cardNames == null ? null : Object.hashAll(cardNames!),
    categories == null ? null : Object.hashAll(categories!),
  );

  static bool _listEq(List<String>? a, List<String>? b) {
    if (identical(a, b)) return true;
    if (a == null || b == null) return false;
    if (a.length != b.length) return false;
    for (var i = 0; i < a.length; i++) {
      if (a[i] != b[i]) return false;
    }
    return true;
  }
}

class PagedTxState {
  final List<Transaction> items;
  final int page;
  final int pages;
  final int total;
  final bool loadingMore;

  const PagedTxState({
    required this.items,
    required this.page,
    required this.pages,
    required this.total,
    required this.loadingMore,
  });

  bool get hasMore => page < pages;

  PagedTxState copyWith({
    List<Transaction>? items,
    int? page,
    int? pages,
    int? total,
    bool? loadingMore,
  }) => PagedTxState(
    items: items ?? this.items,
    page: page ?? this.page,
    pages: pages ?? this.pages,
    total: total ?? this.total,
    loadingMore: loadingMore ?? this.loadingMore,
  );
}

class PagedTxNotifier extends AsyncNotifier<PagedTxState> {
  PagedTxNotifier(this.filter);
  final TxFilter filter;
  static const _pageSize = 30;

  Future<TransactionResponse> _fetch(int page) async {
    final auth = ref.read(authProvider);
    if (!auth.isLoggedIn) throw Exception('Not logged in');
    final repo = ref.read(dataRepositoryProvider);
    return repo.queryTransactions(
      auth.userId!,
      q: filter.q,
      page: page,
      pageSize: _pageSize,
      cardNames: filter.cardNames,
      categories: filter.categories,
      startDate: filter.startDate,
      endDate: filter.endDate,
      spendOnly: filter.spendOnly,
      merchantExact: filter.merchantExact,
    );
  }

  @override
  Future<PagedTxState> build() async {
    ref.watch(walletGenerationProvider);
    final res = await _fetch(1);
    return PagedTxState(
      items: res.transactions,
      page: res.page,
      pages: res.pages,
      total: res.total,
      loadingMore: false,
    );
  }

  Future<void> loadMore() async {
    final s = state.value;
    if (s == null || s.loadingMore || !s.hasMore) return;
    // Flip `loadingMore` BEFORE the first await so two scroll callbacks
    // arriving in the same frame can't both pass the guard above.
    final marked = s.copyWith(loadingMore: true);
    state = AsyncData(marked);
    try {
      final res = await _fetch(s.page + 1);
      if (!ref.mounted) return;
      state = AsyncData(
        PagedTxState(
          items: [...s.items, ...res.transactions],
          page: res.page,
          pages: res.pages,
          total: res.total,
          loadingMore: false,
        ),
      );
    } catch (_) {
      if (ref.mounted) state = AsyncData(s.copyWith(loadingMore: false));
      rethrow;
    }
  }
}

final pagedTransactionsProvider =
    AsyncNotifierProvider.family<PagedTxNotifier, PagedTxState, TxFilter>(
      PagedTxNotifier.new,
    );

final cardsProvider = FutureProvider<List<CardSummary>>((ref) async {
  ref.watch(walletGenerationProvider);
  final auth = ref.watch(sessionProvider);
  if (!auth.isLoggedIn) throw Exception("Not logged in");

  final repo = ref.watch(dataRepositoryProvider);
  return await repo.queryAllCards(auth.userId!);
});

/// Sophtron connection rows grouped by stable `institution_id`, oldest
/// connection first. One institution can hold several logins (each its own
/// `bank_connections` row and its own cards); the Cards screen shows one
/// section per login and looks each up here.
///
/// Each row holds all columns of `bank_connections` - most importantly
/// `last_sync_status` ('ok' | 'stale' | 'failed' | null) and
/// `institution_logo` (link-time URL preferred over the v1 lookup).
final bankConnectionsByInstitutionIdProvider =
    FutureProvider<Map<String, List<BankConnectionRow>>>((ref) async {
      ref.watch(walletGenerationProvider);
      final auth = ref.watch(sessionProvider);
      if (!auth.isLoggedIn) return const {};
      final repo = ref.watch(dataRepositoryProvider);
      final rows = await repo.queryBankConnections(auth.userId!);
      final byInstitution = <String, List<BankConnectionRow>>{};
      for (final r in rows) {
        if (r.institutionId != null) {
          byInstitution.putIfAbsent(r.institutionId!, () => []).add(r);
        }
      }
      for (final list in byInstitution.values) {
        list.sort((a, b) {
          final byAge = (a.createdAt ?? '').compareTo(b.createdAt ?? '');
          return byAge != 0
              ? byAge
              : a.userInstitutionId.compareTo(b.userInstitutionId);
        });
      }
      return byInstitution;
    });

final categoriesProvider = FutureProvider<List<String>>((ref) async {
  ref.watch(walletGenerationProvider);
  final auth = ref.watch(sessionProvider);
  if (!auth.isLoggedIn) throw Exception("Not logged in");
  final repo = ref.watch(dataRepositoryProvider);
  return await repo.distinctCategories(auth.userId!);
});

final lastSyncProvider = FutureProvider<DateTime?>((ref) async {
  ref.watch(walletGenerationProvider);
  final auth = ref.watch(sessionProvider);
  if (!auth.isLoggedIn) return null;
  final repo = ref.watch(dataRepositoryProvider);
  return SettingsRepository(repo).getLastSyncAt(auth.userId!);
});

/// Oldest stored transaction date — floors the date pickers, since there is no
/// on-demand remote backfill (the local DB is the entire showable range).
final earliestTransactionDateProvider = FutureProvider<DateTime?>((ref) async {
  ref.watch(walletGenerationProvider);
  final auth = ref.watch(sessionProvider);
  if (!auth.isLoggedIn) return null;
  final repo = ref.watch(dataRepositoryProvider);
  return repo.getEarliestTransactionDate(auth.userId!);
});

/// Issuers the user can pick from when building a wallet by hand.
///
/// Not session-scoped — the catalog is global, and this list is the *entry*
/// to owning a card rather than something derived from what is owned. It does
/// wait on `catalogReadyProvider`, because on a first launch the tables are
/// still being filled and an unguarded read returns an empty picker.
// Doesn't watch walletGenerationProvider: derived from the global catalog tables, not user sync data;
// a bank sync cannot add or remove an issuer.
final catalogIssuersProvider = FutureProvider<List<CatalogIssuer>>((ref) async {
  final repo = ref.watch(dataRepositoryProvider);
  await _catalogReady(ref);
  // Every country: the picker narrows by [CatalogIssuer.countries] in memory,
  // so flipping its country filter never reloads the grid.
  return repo.catalog.issuers();
});

/// How many cards the wallet already holds per issuer. Watched by the issuer
/// picker so the counts update the moment the user comes back from adding
/// some — `cardsProvider` is invalidated on every add, which re-runs this.
///
/// Listed in the sync-invalidation registry at the foot of this file as well:
/// a bank sync creates `card_links` for cards it matched to the catalog, so
/// the counts go stale without it. (Naming that list here in brackets would
/// break the coverage test — its parser takes the first textual occurrence of
/// the name as the list itself.)
final walletCountsByIssuerProvider = FutureProvider<Map<String, int>>((
  ref,
) async {
  ref.watch(walletGenerationProvider);
  final auth = ref.watch(sessionProvider);
  if (!auth.isLoggedIn) return const {};
  ref.watch(cardsProvider);
  final repo = ref.watch(dataRepositoryProvider);
  await _catalogReady(ref);
  return repo.catalog.linkedCountsByIssuer(auth.userId!);
});

final cardPerksProvider = FutureProvider.family<List<CardPerk>, String>((
  ref,
  cardId,
) async {
  ref.watch(walletGenerationProvider);
  final auth = ref.watch(sessionProvider);
  if (!auth.isLoggedIn) return const [];
  final repo = ref.watch(dataRepositoryProvider);
  await _catalogReady(ref);
  return repo.catalog.perksForCard(auth.userId!, cardId);
});

final cardRewardsByCardProvider =
    FutureProvider.family<List<WalletRewardRow>, String>((ref, cardId) async {
      ref.watch(walletGenerationProvider);
      final auth = ref.watch(sessionProvider);
      if (!auth.isLoggedIn) return const [];
      final repo = ref.watch(dataRepositoryProvider);
      await _catalogReady(ref);
      return repo.catalog.rewardsForCard(auth.userId!, cardId);
    });

/// See [CatalogRepository.productForCard].
final cardProductProvider = FutureProvider.family<CardProduct?, String>((
  ref,
  cardId,
) async {
  ref.watch(walletGenerationProvider);
  final auth = ref.watch(sessionProvider);
  if (!auth.isLoggedIn) return null;
  final repo = ref.watch(dataRepositoryProvider);
  await _catalogReady(ref);
  return repo.catalog.productForCard(auth.userId!, cardId);
});

final cardRotatingScheduleProvider =
    FutureProvider.family<RotatingSchedule?, String>((ref, cardId) async {
      ref.watch(walletGenerationProvider);
      final auth = ref.watch(sessionProvider);
      if (!auth.isLoggedIn) return null;
      final repo = ref.watch(dataRepositoryProvider);
      await _catalogReady(ref);
      return repo.catalog.rotatingScheduleForCard(auth.userId!, cardId);
    });

final recurringPaymentsProvider = FutureProvider<RecurringPaymentsSummary>((
  ref,
) async {
  ref.watch(walletGenerationProvider);
  final auth = ref.watch(sessionProvider);
  if (!auth.isLoggedIn) {
    return const RecurringPaymentsSummary(
      items: [],
      monthlyTotal: 0,
      paidThisMonth: 0,
    );
  }
  final repo = ref.watch(dataRepositoryProvider);
  return repo.queryRecurringPayments(auth.userId!);
});

/// A live "switch card" nudge for a recurring charge: the card it's billed to
/// earns less than a card the user owns, for the charge's category. Never
/// persisted — recomputed each build so it self-updates as cards / spend change.
class RecurringSwitchTip {
  const RecurringSwitchTip({required this.cardName, required this.deltaLabel});
  final String cardName;
  final String deltaLabel;
}

/// Best-card nudges keyed by recurring-payment id. A payment appears only when
/// a card the user owns earns strictly more than the card it's charged to.
/// The dismissed set is applied by the UI, not here — this is the live signal.
// Doesn't watch walletGenerationProvider: cascades via
// recurringPaymentsProvider + engineRankerProvider, which both do.
final recurringSwitchTipsProvider =
    FutureProvider<Map<String, RecurringSwitchTip>>((ref) async {
      final summary = await ref.watch(recurringPaymentsProvider.future);
      // A subscription is billed at home, also during a trip.
      final ranker = (await ref.watch(engineRankerProvider.future))?.atHome;
      if (ranker == null) return const {};
      final tips = <String, RecurringSwitchTip>{};
      for (final p in summary.items) {
        final charged = p.chargedCardId;
        if (charged == null) continue;
        // Resolve the charge to a category via the same classifier the sync /
        // advisor use: merchant first (may also name a brand's category), then
        // the transaction category label as a fallback.
        final merchant = classifyLabel(p.merchant ?? '');
        var category = merchant.category;
        if (category == RewardCategory.other && p.category != null) {
          category = classifyLooseLabel(p.category!);
        }
        // Only cards this store takes, for a reward of known value. Not one listed
        // for its missing foreign fee: that isn't a reward.
        final ranking = [
          for (final r
              in ranker
                  .rewardRanking(category, brandFilter: merchant.brandId)
                  .general)
            if (r.notAcceptedReason == null &&
                r.kind != RewardKind.other &&
                !r.noForeignFee)
              r,
        ];
        if (ranking.isEmpty) continue;
        final best = ranking.first;
        if (best.cardId == charged) continue;
        CategoryRewardRanking? chargedRow;
        for (final r in ranking) {
          if (r.cardId == charged) {
            chargedRow = r;
            break;
          }
        }
        if (chargedRow == null || best.currency != chargedRow.currency) {
          continue;
        }
        final delta = best.rate - chargedRow.rate;
        if (delta <= 0) continue;
        tips[p.id] = RecurringSwitchTip(
          cardName: best.cardName ?? 'another card',
          deltaLabel: _formatRateDelta(delta, best.currency),
        );
      }
      return tips;
    });

/// Formats a rate delta the way the reward-ranking sheet formats a rate:
/// `+2%` for cash, `+1x` for a points/miles multiplier.
String _formatRateDelta(double delta, String? currency) {
  final cur = (currency ?? '').toUpperCase();
  if (cur == 'POINTS' || cur == 'MILES') {
    final s = delta % 1 == 0
        ? delta.toInt().toString()
        : delta.toStringAsFixed(1);
    return '+${s}x';
  }
  return '+${delta.toStringAsFixed(delta % 1 == 0 ? 0 : 1)}%';
}

/// Recurring-payment ids the user dismissed the switch nudge for, persisted via
/// [SettingsRepository]. `dismiss` writes through and updates state so the row
/// hides immediately.
class DismissedRecurringTipsNotifier extends Notifier<Set<String>> {
  @override
  Set<String> build() {
    final auth = ref.watch(sessionProvider);
    if (auth.isLoggedIn) {
      Future.microtask(() async {
        final repo = ref.read(dataRepositoryProvider);
        final loaded = await SettingsRepository(
          repo,
        ).getDismissedRecurringTips(auth.userId!);
        if (!ref.mounted) return;
        if (state.length != loaded.length || !state.containsAll(loaded)) {
          state = loaded;
        }
      });
    }
    return const {};
  }

  Future<void> dismiss(String paymentId) async {
    final auth = ref.read(sessionProvider);
    if (!auth.isLoggedIn) return;
    final next = {...state, paymentId};
    state = next;
    await SettingsRepository(
      ref.read(dataRepositoryProvider),
    ).setDismissedRecurringTips(auth.userId!, next);
  }
}

// Doesn't watch walletGenerationProvider: user-set dismissals (a settings KV), not sync data.
final dismissedRecurringTipsProvider =
    NotifierProvider<DismissedRecurringTipsNotifier, Set<String>>(
      DismissedRecurringTipsNotifier.new,
    );

final merchantSummaryProvider =
    FutureProvider.family<
      MerchantSummary?,
      ({String merchant, DateTime? startDate, DateTime? endDate})
    >((ref, arg) async {
      ref.watch(walletGenerationProvider);
      final auth = ref.watch(sessionProvider);
      if (!auth.isLoggedIn) return null;
      final repo = ref.watch(dataRepositoryProvider);
      return repo.queryMerchantSummary(
        auth.userId!,
        arg.merchant,
        startDate: arg.startDate,
        endDate: arg.endDate,
      );
    });

// ─────────────── Catalog RewardEngine (Track B) ───────────────
//
// These feed the pure engine. `catalogReadyProvider` hydrates the bundled
// catalog once at boot; `catalogSnapshotProvider` reads it into the immutable
// engine input; `cardLinksProvider` is the user's card→product bindings; and
// `engineRankerProvider` assembles a ready-to-rank EngineRanker. The ranking
// providers below are fully driven by the catalog RewardEngine.

/// The loader [catalogReadyProvider] hydrates through; a seam for tests.
final catalogLoaderProvider = Provider<CatalogLoader>((_) => CatalogLoader());

/// Bumped when a catalog lands after boot (the background refresh), so every
/// provider that reads the catalog tables ([_catalogReady]) re-reads them. A
/// counter rather than `ref.invalidate`: they depend on [catalogReadyProvider],
/// and a provider may not invalidate its own dependent.
class CatalogGenerationNotifier extends Notifier<int> {
  @override
  int build() => 0;

  void bump() => state++;

  /// A catalog landed: binds the cards on this phone to it and has everything
  /// read it. The fetch takes a while, so for whoever owns the phone by now: a
  /// guest may have signed in meanwhile.
  Future<void> landed() async {
    if (!ref.mounted) return;
    final userId = ref.read(sessionProvider).userId;
    try {
      if (userId != null) await CardLinkService().seedLinks(userId);
    } catch (e) {
      Log.w('catalog', 'binding cards to the refreshed catalog failed', e);
    }
    if (!ref.mounted) return;
    ref.invalidate(cardsProvider);
    bump();
  }
}

// Doesn't watch walletGenerationProvider: the global catalog, not user sync data.
final catalogGenerationProvider =
    NotifierProvider<CatalogGenerationNotifier, int>(
      CatalogGenerationNotifier.new,
    );

// Doesn't watch walletGenerationProvider: global catalog, hydrated at boot; changes only on a bundle
// dataVersion bump, never on a bank sync.
final catalogReadyProvider = FutureProvider<CatalogLoadResult>((ref) async {
  final auth = ref.watch(sessionProvider);
  if (!auth.isLoggedIn) return CatalogLoadResult.upToDate;
  // A new install: let the intro paint first. Its first launch imports ~10k
  // rows through the main isolate, and starting that while the launch gate
  // was still reading the onboarding flag kept the blank launch screen up
  // until the import finished: the intro appeared after 7.4 s instead of
  // ~3 s (debug build, emulator, 2026-10-20). Onboarded users don't wait —
  // the Advisor's snapshot cascades off this provider. Read, not watch:
  // answering the welcome screen must not restart the import.
  final onboarded = await ref
      .read(onboardingSeenProvider.future)
      .catchError((_) => true);
  if (!onboarded) {
    await SchedulerBinding.instance.endOfFrame;
    await Future<void>.delayed(const Duration(milliseconds: 600));
  }
  final loader = ref.read(catalogLoaderProvider);
  final result = await loader.hydrateIfNeeded();
  // Bind the user's existing cards now so the engine has data on app open,
  // not only after the next sync. Idempotent; never downgrades a confirmed link.
  await CardLinkService().seedLinks(auth.userId!);
  if (loader.remoteRefreshDue) {
    // The bundled floor or the saved copy was loaded; fetch the live catalog
    // behind it. When that lands, bind the cards to it and re-read them and the
    // snapshot, so the Cards page and rankings use it now rather than after a
    // restart. Started after the binding above, so the two never overlap.
    final generation = ref.read(catalogGenerationProvider.notifier);
    unawaited(
      loader.refreshFromRemote().then(
        (applied) => applied ? generation.landed() : null,
      ),
    );
  }
  // The import and the binding may have changed names, art and versions of
  // cards the Cards page read before them.
  if (ref.mounted) ref.invalidate(cardsProvider);
  return result;
});

/// What a provider awaits before it reads the catalog tables: the boot import,
/// and again each catalog that lands after it.
Future<void> _catalogReady(Ref ref) {
  ref.watch(catalogGenerationProvider);
  return ref.watch(catalogReadyProvider.future);
}

// Doesn't watch walletGenerationProvider: derived from the global catalog tables, not user sync data;
// cascades off catalogReadyProvider when the bundle changes.
final catalogSnapshotProvider = FutureProvider<CatalogSnapshot>((ref) async {
  final auth = ref.watch(sessionProvider);
  if (!auth.isLoggedIn) return CatalogSnapshot.empty;
  await _catalogReady(ref);
  final repo = ref.watch(dataRepositoryProvider);
  return repo.catalog.loadSnapshot();
});

final cardLinksProvider = FutureProvider<List<LinkedCard>>((ref) async {
  ref.watch(walletGenerationProvider);
  final auth = ref.watch(sessionProvider);
  if (!auth.isLoggedIn) return const [];
  final repo = ref.watch(dataRepositoryProvider);
  // Structural dep on the wallet: a sync that re-binds cards refreshes links.
  await ref.watch(cardsProvider.future);
  return repo.catalog.linkedCards(auth.userId!);
});

/// The newest position the open app measured itself: for the Stores list, for
/// registering store alerts, or on a pull. Fed by `locationServiceProvider`.
class OwnFixNotifier extends Notifier<PhonePosition?> {
  @override
  PhonePosition? build() => null;

  void report(PhonePosition fix) {
    final known = state;
    if (known == null || LocationService.newer(fix, known)) state = fix;
  }
}

// Doesn't watch walletGenerationProvider: a device position, not bank sync data.
final ownFixProvider = NotifierProvider<OwnFixNotifier, PhonePosition?>(
  OwnFixNotifier.new,
);

/// A country is the same minutes later: travel ranking accepts an older
/// last-known fix than store-alert registration
/// ([LocationService.maxLastKnownAge], 60 s).
const _travelMaxLastKnownAge = Duration(minutes: 5);

/// Where the phone was last: at the app's own newest fix (no age limit), or at
/// Android's last-known position, whichever is newer. Null when only an old
/// last-known position is known. It alone decides both the country and whether
/// a store list still counts, so that the two don't disagree.
// Not wallet data, but a sync is a moment to look again where the phone is.
final hereProvider = FutureProvider<PhonePosition?>((ref) async {
  ref.watch(walletGenerationProvider);
  final own = ref.watch(ownFixProvider);
  final last = await LocationService().lastKnown().catchError((_) => null);
  if (own == null) {
    final age = last == null ? null : LocationService.fixAge(last.at);
    return age != null && age <= _travelMaxLastKnownAge ? last : null;
  }
  return last != null && LocationService.newer(last, own) ? last : own;
});

/// The last country that was known, and where. While a new place is looked up,
/// or no answer comes, it still counts: "not known yet" is not "home". It ends
/// when a new one is known, or [OfflineCountry.uncertaintyKm] from where it was
/// known, the distance at which a border is no longer near.
class _KnownCountry {
  ({String country, double lat, double lng})? _last;

  String? at(double lat, double lng, {required String? answer}) {
    if (answer != null) _last = (country: answer, lat: lat, lng: lng);
    final last = _last;
    return last != null &&
            distanceMeters(last.lat, last.lng, lat, lng) <=
                OfflineCountry.uncertaintyKm * 1000
        ? last.country
        : null;
  }
}

// Doesn't watch walletGenerationProvider: where the phone was, not bank sync data.
final _knownCountryProvider = Provider((_) => _KnownCountry());

/// The country the user is in, or null when unknown ([hereProvider]).
/// Decides which cards pay a foreign-transaction fee here (N7). Rechecked on app
/// resume (HomeScreen) and with every new fix. Polygon interiors are offline;
/// uncertain points refresh via the OS in the background. Never holds local
/// recommendations behind a geocoder.
final currentCountryProvider = FutureProvider<String?>((ref) async {
  // A sync looks again where the phone is ([hereProvider]).
  ref.watch(walletGenerationProvider);
  if (!ref.watch(sessionProvider).isLoggedIn) return null;
  try {
    final here = await ref.watch(hereProvider.future);
    if (here == null || !ref.mounted) return null;
    final (:lat, :lng, accuracyM: _, at: _) = here;
    final offline = await OfflineCountry.countryAt(lat, lng);
    if (!ref.mounted) return null;
    // Watching the value, not the future: local recommendations never wait
    // for a network-backed OS geocoder. Its completion rebuilds the ranker.
    final answer =
        offline ?? ref.watch(_lookedUpCountryProvider((lat, lng))).value;
    return ref.read(_knownCountryProvider).at(lat, lng, answer: answer);
  } catch (_) {
    return null;
  }
});

/// Whether the user is abroad ([currentCountryProvider] ≠
/// [DataRepository.homeCountry]), for the Advisor's travel banner. Any unknown
/// → false.
final travelIsForeignProvider = FutureProvider<bool>((ref) async {
  ref.watch(walletGenerationProvider);
  // Home can come from the cards' countries.
  ref.watch(cardsProvider);
  ref.watch(catalogGenerationProvider);
  final auth = ref.watch(sessionProvider);
  if (!auth.isLoggedIn) return false;
  final repo = ref.watch(dataRepositoryProvider);
  final current = await ref.watch(currentCountryProvider.future);
  if (current == null) return false;
  try {
    return isForeignTravel(
      home: await repo.homeCountry(auth.userId!),
      current: current,
    );
  } catch (_) {
    return false;
  }
});

/// Asks Android again at each moment [currentCountryProvider] looks again, also
/// at the same place: the answer may have come from the mobile network, or not
/// at all, for want of data.
final _lookedUpCountryProvider = FutureProvider.autoDispose
    .family<String?, (double, double)>((ref, point) {
      ref.watch(walletGenerationProvider);
      ref.watch(ownFixProvider);
      return lookUpCountry(point.$1, point.$2);
    });

/// Looks again where the user is, from Android's last-known position.
void recheckCountry(WidgetRef ref) {
  ref.invalidate(_lookedUpCountryProvider);
  ref.invalidate(hereProvider);
}

/// The categories the user picked for each selectable-bonus group (N17),
/// keyed by group id. Feeds [engineRankerProvider]: a "choose 1 of 9" bonus is
/// only credited to a recommendation on the category they actually chose.
///
/// Invalidate this after writing a selection — the ranker rebuilds off it.
// Doesn't watch walletGenerationProvider: the user's own picks, in a table no bank sync writes.
final bonusSelectionsProvider =
    FutureProvider<Map<String, Set<RewardCategory>>>((ref) async {
      final repo = ref.watch(dataRepositoryProvider);
      return repo.catalog.bonusSelections();
    });

/// The selectable-bonus groups a card product carries (N17), in catalog
/// order. Almost always empty — see [BonusSelectionGroup]. Drives the Cards
/// screen's Rewards-tab bonus row and the category picker it opens.
// Doesn't watch walletGenerationProvider: derived from the global catalog tables, not user sync data.
final bonusSelectionGroupsProvider =
    FutureProvider.family<List<BonusSelectionGroup>, String>((
      ref,
      cardProductId,
    ) async {
      final repo = ref.watch(dataRepositoryProvider);
      await _catalogReady(ref);
      return repo.catalog.selectionGroupsForProduct(cardProductId);
    });

/// A fully-assembled [EngineRanker], or null when not logged in / the catalog
/// isn't hydrated / the user has no linked cards (nothing for the engine to
/// rank). Built from the snapshot, links, activations, and preference order.
final engineRankerProvider = FutureProvider<EngineRanker?>((ref) async {
  ref.watch(walletGenerationProvider);
  final auth = ref.watch(sessionProvider);
  if (!auth.isLoggedIn) return null;
  final repo = ref.watch(dataRepositoryProvider);
  final snapshot = await ref.watch(catalogSnapshotProvider.future);
  if (snapshot.isEmpty) return null;
  final links = await ref.watch(cardLinksProvider.future);
  if (links.isEmpty) return null;
  final activations = await repo.catalog.activations(auth.userId!);
  final prefOrder = await ref.watch(cardPreferenceOrderProvider.future);
  final currentCountry = await ref.watch(currentCountryProvider.future);
  final bonusSelections = await ref.watch(bonusSelectionsProvider.future);
  final homeCountry = await repo.homeCountry(auth.userId!);
  return EngineRanker(
    snapshot: snapshot,
    linkedCards: links,
    when: DateTime.now(),
    activationsByCard: activations,
    cardPreferenceOrder: prefOrder,
    currentCountry: currentCountry,
    selectedBonusCategories: bonusSelections,
    homeCountry: homeCountry,
  );
});

/// The user's cards that charge no foreign-transaction fee where the user is —
/// the "use these here" list for foreign-travel mode (N7).
// Doesn't watch walletGenerationProvider: cascades via cardLinksProvider + the global catalog snapshot.
final noForeignFeeCardsProvider = FutureProvider<List<LinkedCard>>((ref) async {
  final links = await ref.watch(cardLinksProvider.future);
  final snapshot = await ref.watch(catalogSnapshotProvider.future);
  final here = await ref.watch(currentCountryProvider.future);
  return [
    for (final c in links)
      // `== 0`, not `?? 0 == 0`. The fee is null when it was never captured,
      // and `?? 0` used to fold that into "charges nothing" — so this banner
      // named cards as fee-free on no evidence, to a user standing in another
      // country deciding which card to hand over. Null is now excluded: the
      // banner claims only what the catalog actually knows.
      // A card billed in the currency used here pays no foreign fee.
      if (snapshot.products[c.cardProductId] case final p?
          when foreignFeeAt(p, here) == 0)
        c,
  ];
});

/// Categories-tab tile data: best general rate per category + count of brand
/// bonuses inside that category. Both come from the engine ranker, which
/// already depends on the wallet via `cardLinksProvider`, so the tiles
/// auto-refresh when a sync or preference-order change lands.
final categoryTilesProvider = FutureProvider<List<CategoryTileData>>((
  ref,
) async {
  ref.watch(walletGenerationProvider);
  final auth = ref.watch(sessionProvider);
  if (!auth.isLoggedIn) return const [];
  final ranker = await ref.watch(engineRankerProvider.future);
  // Every category, bonus or not — see `bestCardByCategoryAll`. Categories the
  // wallet cannot price at all are absent from the picks and keep null
  // rate/name, which the grid renders as "no card offers this".
  final picks = {
    for (final p in ranker?.bestCardByCategoryAll() ?? const <CategoryPick>[])
      p.category: p,
  };
  final brandCounts =
      ranker?.brandBonusCountsByCategory() ?? const <RewardCategory, int>{};
  return [
    for (final c in RewardCategory.values)
      CategoryTileData(
        category: c,
        bestRate: picks[c]?.rate,
        bestCardName: picks[c]?.cardName,
        isBonus: picks[c]?.isBonus ?? false,
        brandBonusCount: brandCounts[c] ?? 0,
        currency: picks[c]?.currency ?? 'USD',
        bestCost: picks[c]?.cost,
      ),
  ];
});

class CategoryTileData {
  final RewardCategory category;
  final double? bestRate;
  final String? bestCardName;

  /// True when [bestRate] beats the wallet's everyday rate. False means the
  /// tile is showing a baseline fallback — still worth displaying, but it must
  /// not be dressed up as a bonus.
  final bool isBonus;
  final int brandBonusCount;

  /// 'USD' (any cash back) | 'POINTS' | 'MILES': "5%" vs "5x".
  final String currency;

  /// Set when the best card costs more than it earns here; 0 when it is named
  /// only for its missing foreign fee ([unratedLine]).
  final double? bestCost;

  /// No linked card earns anything here, so [bestRate] is 0 and there is no
  /// winning card to name. Not "unknown" — a secured / balance-transfer /
  /// credit-builder card genuinely pays nothing.
  bool get earnsNothing => (bestCardName ?? '').isEmpty;

  /// Whether the card earns extra here: a bonus of known value, not a losing one.
  bool get wins => isBonus && bestRate != null && bestCost == null;

  const CategoryTileData({
    required this.category,
    required this.bestRate,
    required this.bestCardName,
    required this.isBonus,
    required this.brandBonusCount,
    this.currency = 'USD',
    this.bestCost,
  });
}

/// Brands-tab rows: best card per registered merchant, resolved against the
/// wallet and sorted wins-first. Like `categoryTilesProvider`, it rides
/// `engineRankerProvider`, so it auto-refreshes on sync / preference changes.
final brandTilesProvider = FutureProvider<List<BrandPick>>((ref) async {
  ref.watch(walletGenerationProvider);
  final auth = ref.watch(sessionProvider);
  if (!auth.isLoggedIn) return const [];
  final ranker = await ref.watch(engineRankerProvider.future);
  return ranker?.bestCardByBrand() ?? const [];
});

typedef RewardRankingKey = ({
  RewardCategory category,
  String? merchantName,
  String? brandId,
});

final rewardRankingProvider =
    FutureProvider.family<RewardRankingResult, RewardRankingKey>((
      ref,
      key,
    ) async {
      ref.watch(walletGenerationProvider);
      final auth = ref.watch(sessionProvider);
      if (!auth.isLoggedIn) return RewardRankingResult.empty;
      final repo = ref.watch(dataRepositoryProvider);
      final ranker = await ref.watch(engineRankerProvider.future);
      if (ranker == null) return RewardRankingResult.empty;
      // Prefer an explicit brand_id (the Brands tab passes one directly); else
      // resolve the merchant *name* via the same BrandResolver the sync/geofence
      // use, so the brand-bonus row matches and the highlighted card agrees with
      // the Stores listing.
      final merchant = key.merchantName;
      final brandId =
          key.brandId ??
          ((merchant != null && merchant.isNotEmpty)
              ? repo.loadBrandResolver().resolve(merchant)
              : null);
      final effectiveCategory = brandId != null
          ? storeCategory(key.category, brandId)
          : key.category;
      return ranker.rewardRanking(effectiveCategory, brandFilter: brandId);
    });

/// Set of `institution_id`s the user just linked or reconnected via
/// addbank in this session. The `HomeScreen` sync-completion listener
/// drains this set: for each entry it looks up the resolved card's
/// `last_four`, queries orphan transactions with matching last_four
/// (the previous link via a different Sophtron catalog entry), and
/// shows the reconciliation sheet if matches exist. Set is cleared as
/// each entry is handled.
class PendingReconciliationNotifier extends Notifier<Set<String>> {
  @override
  Set<String> build() => const <String>{};

  void enqueue(String institutionId) {
    state = {...state, institutionId};
  }

  void dequeue(String institutionId) {
    state = state.where((id) => id != institutionId).toSet();
  }
}

// Doesn't watch walletGenerationProvider: in-memory reconciliation queue, not database-derived.
final pendingReconciliationProvider =
    NotifierProvider<PendingReconciliationNotifier, Set<String>>(
      PendingReconciliationNotifier.new,
    );
