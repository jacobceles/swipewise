import 'dart:async';
import 'dart:io';

import 'package:firebase_crashlytics/firebase_crashlytics.dart';
import 'package:flutter/widgets.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:package_info_plus/package_info_plus.dart';

import '../api/settings_repository.dart';
import '../providers/auth_provider.dart';
import '../providers/data_providers.dart';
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

final offerConnectionsProvider =
    FutureProvider<Map<OfferBank, OfferConnection>>((ref) async {
      final userId = _watchOwner(ref);
      if (userId == null) return const {};
      final all = await ref.watch(offerRepositoryProvider).connections(userId);
      return {for (final c in all) c.bank: c};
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
  final connections = ref.watch(offerConnectionsProvider).value ?? const {};
  return [
    for (final bank in OfferBank.values)
      if ((connections[bank]?.isConnected ?? false) ||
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
  return await ref.watch(offerSettingsLoaderProvider)?.latest() ??
      OfferSettings.bundled;
});

/// A sync on screen: its [run] while it goes, then its [result].
class OfferSyncState {
  const OfferSyncState(this.bank, {this.run, this.result, this.changes = 0});

  final OfferBank bank;
  final OfferRun? run;
  final OfferRunResult? result;

  /// [run] changes in place; this says that it did.
  final int changes;
}

class OfferSync extends Notifier<OfferSyncState?> {
  OfferRun? _run;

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

  void _onHide() {
    final run = state?.run;
    if (run == null) return;
    run.pause();
    if (run.isAdding) {
      unawaited(
        OfferNotifications.instance.showPaused(
          state!.bank,
          added: run.added,
          total: run.total,
        ),
      );
    }
  }

  void _onShow() {
    unawaited(OfferNotifications.instance.clearPaused());
    state?.run?.resume();
  }

  Future<void> start(OfferBank bank) async {
    if (state != null && state!.result == null) return;
    state = OfferSyncState(bank);
    unawaited(OfferNotifications.instance.clearPaused());
    OfferRunResult result;
    try {
      result = await _sync(bank);
    } catch (e, st) {
      Log.e('offers', 'sync failed', e, st);
      result = const OfferRunResult(OfferSyncOutcome.unreadable);
    }
    if (!ref.mounted) return;
    ref.read(offerGenerationProvider.notifier).bump();
    state = OfferSyncState(bank, run: state?.run, result: result);
  }

  Future<OfferRunResult> _sync(OfferBank bank) async {
    final userId = ref.read(authProvider).userId;
    final loader = ref.read(offerSettingsLoaderProvider);
    if (userId == null || loader == null) {
      return const OfferRunResult(OfferSyncOutcome.signInNeeded);
    }
    final settings = (await loader.latest())[bank];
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
      repository: ref.read(offerRepositoryProvider),
      userId: userId,
      bank: bank,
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
        state = OfferSyncState(bank, run: now!.run, changes: now.changes + 1);
      },
    );
    state = OfferSyncState(bank, run: run);
    return run.run();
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
      StateError('offers: ${now!.bank.id} ${now.result!.outcome.name}'),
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

/// Erases a bank's sign-in and offers from this phone.
Future<void> disconnectOffers(
  ProviderContainer container,
  OfferBank bank,
) async {
  final userId = container.read(authProvider).userId;
  if (userId == null) return;
  final repository = container.read(offerRepositoryProvider);
  await repository.disconnect(userId, bank);
  await OfferBankView.eraseAllBut(await repository.profilesInUse());
  final left = await repository.connections(userId);
  if (!left.any((c) => c.isConnected)) {
    await OfferNotifications.instance.setWeekly(false);
  }
  container.read(offerGenerationProvider.notifier).bump();
}
