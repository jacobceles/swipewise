import 'dart:async';
import 'dart:io';

import 'package:firebase_crashlytics/firebase_crashlytics.dart';
import 'package:flutter/widgets.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:package_info_plus/package_info_plus.dart';

import '../api/settings_repository.dart';
import '../models/card.dart';
import '../providers/auth_provider.dart';
import '../providers/data_providers.dart';
import '../screens/offers/offer_texts.dart';
import '../util/logger.dart';
import 'offer_advice.dart';
import 'offer_bank_view.dart';
import 'offer_models.dart';
import 'offer_notifications.dart';
import 'offer_repository.dart';
import 'offer_run.dart';
import 'offer_settings.dart';

final offerBankViewProvider = Provider<OfferBankView>((_) => OfferBankView());

final offerRepositoryProvider = Provider<OfferRepository>(
  (_) => OfferRepository(),
);

/// Whether this phone can open a bank for offers. While it can't, nothing asks
/// anyone to connect one.
final offersSupportedProvider = FutureProvider<bool>(
  (ref) => ref.watch(offerBankViewProvider).supported(),
);

/// Bumped when the offers in the database change without a wallet change.
class OfferGeneration extends Notifier<int> {
  @override
  int build() => 0;
  void bump() => state++;
}

final offerGenerationProvider = NotifierProvider<OfferGeneration, int>(
  OfferGeneration.new,
);

String? _watchOwner(Ref ref) {
  ref.watch(offerGenerationProvider);
  // A restore brings offers with the wallet.
  ref.watch(walletGenerationProvider);
  return ref.watch(authProvider.select((s) => s.userId));
}

final offerConnectionsProvider = FutureProvider<List<OfferConnection>>((
  ref,
) async {
  final userId = _watchOwner(ref);
  if (userId == null) return const [];
  return ref.watch(offerRepositoryProvider).connections(userId);
});

/// The bank's cards of each connected login.
final offerLoginCardsProvider =
    FutureProvider<Map<OfferLogin, List<OfferBankCard>>>((ref) async {
      final userId = _watchOwner(ref);
      if (userId == null) return const {};
      return ref.watch(offerRepositoryProvider).cardsByLogin(userId);
    });

/// Wallet cards of a bank that none of its connected logins has. Empty until a
/// login said which cards it has: before that, nothing is known to be missing.
final offerCardsLeftOverProvider =
    Provider.family<List<CardSummary>, OfferBank>((ref, bank) {
      final logins = ref.watch(offerLoginCardsProvider).value ?? const {};
      final found = [
        for (final MapEntry(:key, :value) in logins.entries)
          if (key.bank == bank) ...value,
      ];
      if (found.isEmpty) return const [];
      return [
        for (final c in ref.watch(cardsProvider).value ?? const <CardSummary>[])
          if (c.isCreditCard &&
              OfferBank.forIssuer(c.provider) == bank &&
              !found.any((f) => f.walletCardId == c.cardId))
            c,
      ];
    });

/// Every current offer of the wallet, soonest end first.
final offersProvider = FutureProvider<List<OfferWithCards>>((ref) async {
  final userId = _watchOwner(ref);
  if (userId == null) return const [];
  return ref.watch(offerRepositoryProvider).offers(userId);
});

/// The same offers by store. Empty abroad: they work in the US only.
final offerIndexProvider = Provider<OfferIndex>((ref) {
  final offers = ref.watch(offersProvider).value ?? const [];
  if (offers.isEmpty) return OfferIndex.empty;
  final abroad = ref.watch(travelIsForeignProvider).value ?? false;
  return abroad ? OfferIndex.empty : OfferIndex(offers);
});

/// Whether Advisor and the card sheet have an Offers place at all.
final offersShownProvider = Provider<bool>(
  (ref) =>
      (ref.watch(offersSupportedProvider).value ?? false) ||
      (ref.watch(offersProvider).value?.isNotEmpty ?? false),
);

/// Advisor's views: Offers only where there can be any. A saved choice of it
/// falls back to Stores on a phone that can't.
final advisorViewsProvider = Provider<List<AdvisorView>>(
  (ref) => [
    for (final v in AdvisorView.values)
      if (v != AdvisorView.offers || ref.watch(offersShownProvider)) v,
  ],
);

/// The banks to show a row for: a credit card in the wallet, or connected.
final offerBanksProvider = Provider<List<OfferBank>>((ref) {
  final cards = ref.watch(cardsProvider).value ?? const [];
  final connections = ref.watch(offerConnectionsProvider).value ?? const [];
  return [
    for (final bank in OfferBank.values)
      if (connections.any((c) => c.bank == bank && c.isConnected) ||
          cards.any(
            (c) => c.isCreditCard && OfferBank.forIssuer(c.provider) == bank,
          ))
        bank,
  ];
});

final offerSettingsLoaderProvider = Provider<OfferSettingsLoader?>((ref) {
  final userId = ref.watch(authProvider.select((s) => s.userId));
  if (userId == null) return null;
  final settings = SettingsRepository(ref.watch(dataRepositoryProvider));
  return OfferSettingsLoader(
    ref.watch(offerBankViewProvider),
    readKept: () => settings.getOffersConfig(userId),
    keep: (json) => settings.setOffersConfig(userId, json),
  );
});

/// What this phone knows now, for "Syncing is paused" on the Cards screen.
final offerSettingsProvider = FutureProvider<OfferSettings>((ref) async {
  ref.watch(offerGenerationProvider);
  final loader = ref.watch(offerSettingsLoaderProvider);
  final userId = ref.watch(authProvider.select((s) => s.userId));
  if (loader == null || userId == null) return OfferSettings.bundled;
  final repository = ref.watch(offerRepositoryProvider);
  final settings = await loader.latest();
  if (!ref.mounted) return settings;
  // A sync under way looked for itself, and must not lose its list meanwhile.
  // This is asked again when it ends.
  if (ref.read(offerSyncProvider)?.isRunning ?? false) return settings;
  final undone = await _undoSyncs(repository, userId, settings);
  if (undone && ref.mounted) {
    ref.read(offerGenerationProvider.notifier).bump();
  }
  return settings;
});

/// Takes back syncs that our server says went wrong.
Future<bool> _undoSyncs(
  OfferRepository repository,
  String userId,
  OfferSettings settings,
) async {
  var undone = false;
  for (final bank in OfferBank.values) {
    if (settings[bank].undo case (:final from, :final until)) {
      if (await repository.undoSyncs(userId, bank, from: from, until: until)) {
        undone = true;
      }
    }
  }
  return undone;
}

/// A sync on screen: its [run] while it goes, then its [result].
class OfferSyncState {
  const OfferSyncState(this.login, {this.run, this.result, this.changes = 0});

  final OfferLogin login;
  final OfferRun? run;
  final OfferRunResult? result;

  /// [run] changes in place; this says that it did.
  final int changes;

  bool get isRunning => result == null;
}

class OfferSync extends Notifier<OfferSyncState?> {
  OfferRun? _run;

  /// The app is not on screen.
  bool _away = false;

  @override
  OfferSyncState? build() {
    final lifecycle = AppLifecycleListener(onHide: _onHide, onShow: _onShow);
    ref.onDispose(lifecycle.dispose);
    ref.onDispose(() => _run?.abandon());
    // The account left the phone, and the bank's page goes with it.
    ref.listen(
      authProvider.select((s) => s.userId),
      (_, _) => state?.run?.abandon(),
    );
    return null;
  }

  Future<void> _onHide() async {
    _away = true;
    final run = state?.run;
    if (run == null || !run.isRunning) return;
    if (run.isWorking && await ref.read(offerBankViewProvider).isWorking()) {
      return;
    }
    // Back already, or over, while Android was asked.
    if (!_away || !run.isRunning) return;
    run.pause();
    // It may still be about to start.
    unawaited(ref.read(offerBankViewProvider).rest());
    if (run.isAdding) {
      final note = pausedNote(run);
      unawaited(
        OfferNotifications.instance.showSync(
          note.title,
          note.body,
          goOn: run.login,
        ),
      );
    }
  }

  void _onShow() {
    _away = false;
    unawaited(OfferNotifications.instance.clearSync());
    final run = state?.run;
    if (run == null || !run.isRunning) return;
    run.resume();
    _workOn(run);
  }

  /// Keeps the run going without the app on screen for as long as it can do
  /// without the person, and calls them when it can't.
  void _workOn(OfferRun run) {
    final view = ref.read(offerBankViewProvider);
    if (run.isWorking) {
      unawaited(view.work(syncNote(run)));
      return;
    }
    unawaited(view.rest());
    if (!_away || !run.isRunning || run.isPaused) return;
    run.pause();
    unawaited(
      OfferNotifications.instance.showSync(
        '${run.bank.label} needs you',
        run.step == OfferStep.signIn
            ? 'Tap to sign in and go on.'
            : 'Tap to answer a question and go on.',
        goOn: run.login,
      ),
    );
  }

  Future<void> start(OfferLogin login) async {
    if (state?.isRunning ?? false) return;
    state = OfferSyncState(login);
    unawaited(OfferNotifications.instance.clearSync());
    OfferRunResult result;
    try {
      result = await _sync(login);
    } catch (e, st) {
      Log.e('offers', 'sync failed', e, st);
      result = const OfferRunResult(OfferSyncOutcome.unreadable);
    }
    if (!ref.mounted) return;
    ref.read(offerGenerationProvider.notifier).bump();
    state = OfferSyncState(login, run: state?.run, result: result);
    // Interrupted: the app's screen is gone, and the native side said so.
    if (_away && result.outcome != OfferSyncOutcome.interrupted) {
      final said = syncMessage(login.bank, result);
      unawaited(OfferNotifications.instance.showSync(said.title, said.body));
    }
  }

  Future<OfferRunResult> _sync(OfferLogin login) async {
    final bank = login.bank;
    final userId = ref.read(authProvider).userId;
    final loader = ref.read(offerSettingsLoaderProvider);
    if (userId == null || loader == null) {
      return const OfferRunResult(OfferSyncOutcome.signInNeeded);
    }
    final repository = ref.read(offerRepositoryProvider);
    final latest = await loader.latest();
    await _undoSyncs(repository, userId, latest);
    final settings = latest[bank];
    if (!settings.read) {
      return const OfferRunResult(OfferSyncOutcome.turnedOff);
    }
    if (settings.minBuild > 0) {
      final build = int.tryParse(
        (await PackageInfo.fromPlatform()).buildNumber,
      );
      if (build != null && build < settings.minBuild) {
        return const OfferRunResult(OfferSyncOutcome.needsUpdate);
      }
    }
    final cards = await ref.read(cardsProvider.future);
    final run = _run = OfferRun(
      view: ref.read(offerBankViewProvider),
      repository: repository,
      userId: userId,
      login: login,
      settings: settings,
      walletCards: [
        for (final c in cards)
          if (c.isCreditCard && OfferBank.forIssuer(c.provider) == bank)
            (id: c.cardId, name: c.displayName, lastFour: c.lastFour),
      ],
      isOnline: () => _isOnline(bank),
      onChange: () {
        final now = state;
        if (now?.run == null || now?.result != null) return;
        state = OfferSyncState(login, run: now!.run, changes: now.changes + 1);
        _workOn(now.run!);
      },
    );
    state = OfferSyncState(login, run: run);
    final result = await run.run();
    if (result.outcome == OfferSyncOutcome.kept) {
      await OfferBankView.eraseAllBut(await repository.profilesInUse());
    }
    return result;
  }

  static Future<bool> _isOnline(OfferBank bank) async {
    try {
      final found = await InternetAddress.lookup(bank.host)
          .timeout(const Duration(seconds: 4));
      return found.isNotEmpty;
    } catch (_) {
      return false;
    }
  }

  /// "Send report": what the page wouldn't do, never what was on it.
  Future<void> sendReport() async {
    final now = state;
    if (now?.result == null) return;
    await FirebaseCrashlytics.instance.recordError(
      StateError('offers: ${now!.login.bank.id} ${now.result!.outcome.name}'),
      StackTrace.current,
      reason: 'offers_unreadable',
      information: [
        'step ${now.run?.step.name}',
        'problem ${now.run?.problem}',
      ],
      fatal: false,
    );
  }
}

/// Lives as long as the sync's screen.
final offerSyncProvider =
    NotifierProvider.autoDispose<OfferSync, OfferSyncState?>(OfferSync.new);

/// Erases a login's sign-in and offers from this phone.
Future<void> disconnectOffers(
  ProviderContainer container,
  OfferLogin login,
) async {
  final userId = container.read(authProvider).userId;
  if (userId == null) return;
  final repository = container.read(offerRepositoryProvider);
  await repository.disconnect(userId, login);
  await OfferBankView.eraseAllBut(await repository.profilesInUse());
  final left = await repository.connections(userId);
  if (!left.any((c) => c.isConnected)) {
    await OfferNotifications.instance.setWeekly(false);
  }
  container.read(offerGenerationProvider.notifier).bump();
}
