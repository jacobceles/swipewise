import 'package:material_ui/material_ui.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';

import '../providers/bank_sync_provider.dart';
import '../sync/sync_progress_event.dart';
import 'sync_progress_view.dart';

/// Shown on the Cards screen when the user just linked their first bank
/// and the data sync is running in the background while the local DB is
/// still empty. Replaces the misleading "No banks linked yet" empty state.
///
/// Real per-bank progress is driven by the `SyncProgressEvent` stream
/// from the bankSyncProvider. A short rotating tip carousel + a soft
/// "feel free to minimize" caption (paired with the link-progress
/// notification so the user has a path back if they walk away) make the
/// wait feel intentional, not stuck.
class FirstSyncBody extends ConsumerWidget {
  const FirstSyncBody({super.key});

  // Tip list - mix of educational ("what does this do?") and action
  // ("try this") so users learn the app while they wait.
  static const _tips = <String>[
    'Tap any card to see its full rewards by category',
    'Use the Advisor tab to find the best card at nearby stores',
    'Set quarterly bonus categories from the cards screen',
    'Tap a transaction to see everything you have spent at that merchant',
  ];

  @override
  Widget build(BuildContext context, WidgetRef ref) {
    final syncState = ref.watch(bankSyncProvider);
    final value = syncState.hasValue ? syncState.value! : null;
    final bankStatuses = value?.bankStatuses ?? const {};
    return SyncProgressView(
      padding: const EdgeInsets.fromLTRB(20, 0, 20, 16),
      title: 'Setting up your accounts…',
      progress: firstSyncProgress(
        finished: bankStatuses.length,
        total: value?.memberCount,
      ),
      steps: _steps(value?.lastProgress, bankStatuses),
      tips: _tips,
      footer:
          "Feel free to minimize - we'll notify you when it's ready. "
          'Usually under a minute.',
    );
  }

  /// Customer/members fetched, then one row per member started (with
  /// success/failure check or active spinner).
  static List<ProgressStep> _steps(
    SyncProgressEvent? lastProgress,
    Map<String, MemberCompleted> bankStatuses,
  ) {
    final steps = <ProgressStep>[];

    // Initial steps - only appear before the first MemberStarted, since
    // once members are flowing the bank-level rows convey the same info.
    if (lastProgress is SyncStarted ||
        lastProgress is CustomerResolved ||
        lastProgress is MembersListed) {
      steps.add(
        ProgressStep(
          label: lastProgress is SyncStarted
              ? 'Starting…'
              : lastProgress is CustomerResolved
              ? 'Connected to your account'
              : 'Found ${(lastProgress as MembersListed).count} bank(s)',
          state: ProgressStepState.active,
        ),
      );
    }

    // One row per bank we've seen progress for. `bankStatuses` only
    // contains completed banks; in-flight banks are inferred from the
    // current event when it's a Member* event.
    final activeMemberId = switch (lastProgress) {
      MemberStarted(:final memberId) => memberId,
      MemberAccountsLoaded(:final memberId) => memberId,
      MemberTransactionsLoaded(:final memberId) => memberId,
      _ => null,
    };
    final activeBankName = switch (lastProgress) {
      MemberStarted(:final bankName) => bankName,
      MemberAccountsLoaded(:final bankName) => bankName,
      MemberTransactionsLoaded(:final bankName) => bankName,
      _ => null,
    };

    bankStatuses.forEach((memberId, completed) {
      steps.add(
        ProgressStep(
          label: completed.success
              ? 'Loaded ${completed.bankName}'
              : "Couldn't load ${completed.bankName}",
          state: completed.success
              ? ProgressStepState.done
              : ProgressStepState.failed,
        ),
      );
    });

    if (activeMemberId != null && !bankStatuses.containsKey(activeMemberId)) {
      final label = switch (lastProgress) {
        MemberAccountsLoaded(:final accountCount) =>
          'Loading $activeBankName ($accountCount account${accountCount == 1 ? '' : 's'})…',
        MemberTransactionsLoaded(:final txCount) =>
          'Loading $activeBankName transactions ($txCount so far)…',
        _ => 'Loading $activeBankName…',
      };
      steps.add(ProgressStep(label: label, state: ProgressStepState.active));
    }

    if (steps.isEmpty) {
      steps.add(
        const ProgressStep(
          label: 'Setting up your accounts…',
          state: ProgressStepState.active,
        ),
      );
    }
    return steps;
  }
}

/// Fraction of banks finished, from the count the engine reported. Null (an
/// indeterminate bar) until that count arrives or when it is zero — nothing
/// real to divide by, so nothing is invented.
@visibleForTesting
double? firstSyncProgress({required int finished, required int? total}) {
  if (total == null || total <= 0) return null;
  return (finished / total).clamp(0.0, 1.0);
}
