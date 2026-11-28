import 'package:material_ui/material_ui.dart';

import '../sync/bank_connection_flow.dart';
import 'sync_progress_view.dart';

/// Tips rotated while a bank connects.
@visibleForTesting
const bankConnectTips = <String>[
  'Your password is sent directly to the aggregator and is never '
      'stored on this device',
  "Some banks take 30+ seconds to respond - feel free to minimize, "
      "we'll notify you when it's ready",
  'We only read your transactions - SwipeWise can never move money',
  'You can disconnect any bank anytime from the Cards screen',
  'After the first sync we recommend the best card for every purchase',
];

/// Rich "connecting…" view shown while the Sophtron v2 flow is in any of
/// its non-interactive busy states (SubmittingCredentials, Polling,
/// SubmittingChallenge). Modeled on `FirstSyncBody` - synthesized step
/// checklist + rotating tip carousel ([SyncProgressView]) - because Polling can hang for tens
/// of seconds and a single spinner makes users think the app is stuck.
///
/// Steps are derived from the connection state; Sophtron doesn't expose
/// any finer-grained sub-progress during Polling, so step 2 sits active
/// for the bulk of the wait. The tip carousel keeps the screen visibly
/// alive.
class BankConnectBody extends StatelessWidget {
  const BankConnectBody({
    super.key,
    required this.state,
    required this.bankName,
  });

  final SophtronV2ConnectionState state;
  final String bankName;

  @override
  Widget build(BuildContext context) {
    return SyncProgressView(
      title: 'Connecting to $bankName…',
      // Indeterminate: the bank's response time is unknowable, so a
      // fraction here would be invented.
      progress: null,
      steps: _stepsFor(state),
      tips: bankConnectTips,
      footer:
          "Some banks are slower than others - feel free to minimize, "
          "we'll notify you when it's ready.",
    );
  }

  List<ProgressStep> _stepsFor(SophtronV2ConnectionState s) {
    // Map the 3 non-interactive busy states to a 2-step checklist. Step 1
    // ticks done as soon as we move past SubmittingCredentials; step 2
    // stays active for Polling + SubmittingChallenge (the long bit).
    final submittingCreds = s is SubmittingCredentialsState;
    return [
      ProgressStep(
        label: 'Submitting credentials securely',
        state: submittingCreds
            ? ProgressStepState.active
            : ProgressStepState.done,
      ),
      ProgressStep(
        label: s is SubmittingChallengeState
            ? 'Verifying your response'
            : 'Talking to your bank',
        state: submittingCreds
            ? ProgressStepState.pending
            : ProgressStepState.active,
      ),
    ];
  }
}
