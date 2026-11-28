import 'dart:async';

import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:lucide_icons_flutter/lucide_icons.dart';
import 'package:material_ui/material_ui.dart';

import '../../api/settings_repository.dart';
import '../../nearby/diagnostics_state.dart';
import '../../nearby/geofence_channel.dart';
import '../../providers/auth_provider.dart';
import '../../providers/data_providers.dart';
import '../../theme/app_theme.dart';
import 'profile_ui.dart';

/// 2 added each attempt's rough timing (startedOffsetSeconds). A bump makes
/// users who confirmed an older version confirm once again.
const diagnosticsDisclosureVersion = 2;
const diagnosticsOrigin = String.fromEnvironment('R2_BASE_URL');
const diagnosticsRetention =
    'Reports wait on your phone up to 48 hours until sent. We delete them 90 '
    'days after we receive them.';

Future<DiagnosticsState> configureDiagnostics({
  DiagnosticsDisclosureAction action = DiagnosticsDisclosureAction.none,
}) => GeofenceChannel.diagnosticsConfigure(
  disclosureVersion: diagnosticsDisclosureVersion,
  trustedR2Origin: diagnosticsOrigin,
  disclosureAction: action,
);

/// The Profile row's On/Off. No retry: a missing recorder just shows no value.
final diagnosticsSharingProvider = FutureProvider<bool>(
  (ref) async => (await configureDiagnostics()).sharingPreference,
  retry: (_, _) => null,
);

/// Profile's way in: "Improve store alerts", with sharing On or Off (no value
/// while loading or when the recorder is unavailable).
class ImproveStoreAlertsRow extends ConsumerWidget {
  const ImproveStoreAlertsRow({super.key});

  @override
  Widget build(BuildContext context, WidgetRef ref) {
    return SettingsRow(
      icon: LucideIcons.shieldCheck,
      title: 'Improve store alerts',
      value: switch (ref.watch(diagnosticsSharingProvider)) {
        AsyncData(:final value) => value ? 'On' : 'Off',
        _ => null,
      },
      chevron: true,
      onTap: () async {
        await pushSettingsPage(context, const DiagnosticsPage());
        if (context.mounted) ref.invalidate(diagnosticsSharingProvider);
      },
    );
  }
}

/// Every app start and page open. A stored explicit off is applied natively
/// first (native may have lost it, or never got it), so an explicit no can
/// never become on. Then an on preference is confirmed natively without a
/// prompt (internal-test build decision, Nov 26 2026). A new install still
/// owed the setup question is only configured.
Future<DiagnosticsState> startDiagnostics(
  SettingsRepository settings,
  String? userId,
) async {
  final pending = await diagnosticsChoicePending(settings, userId);
  final state = await configureDiagnostics();
  if (pending) return state;
  if (state.sharingPreference &&
      userId != null &&
      await settings.getDiagnosticsSharing(userId) == false) {
    return GeofenceChannel.diagnosticsSetSharing(false);
  }
  // Confirmed an older disclosure: [askDiagnosticsUpdate] asks; never silently.
  if (!state.sharingPreference ||
      !state.disclosureRequired ||
      state.reconfirmRequired) {
    return state;
  }
  return configureDiagnostics(action: DiagnosticsDisclosureAction.continueWith);
}

/// What the Settings switch does natively: off is an explicit off, on is
/// confirmed at once. Also how a restored backup's choice is applied; a
/// restore is not [explicit], so it never answers a pending update prompt.
Future<DiagnosticsState> applyDiagnosticsSharing(
  bool on, {
  bool explicit = false,
}) async {
  final state = await GeofenceChannel.diagnosticsSetSharing(on);
  if (!on || !state.disclosureRequired) return state;
  if (state.reconfirmRequired && !explicit) return state;
  return configureDiagnostics(action: DiagnosticsDisclosureAction.continueWith);
}

const diagnosticsUpdateTitle = 'Store alert reports changed';

/// The one-time prompt after a disclosure update, for someone who had sharing
/// on: true keeps sharing, false turns it off, null (dismissed) asks again on
/// the next start. Pass the answer to [chooseDiagnostics].
Future<bool?> askDiagnosticsUpdate(BuildContext context) => showDialog<bool>(
  context: context,
  builder: (context) => AlertDialog(
    title: const Text(diagnosticsUpdateTitle),
    content: const Text(
      'Reports now also include rough timing of each alert check, in '
      'minutes, never dates. Still no location, store names or IDs. Keep '
      'sharing?',
    ),
    actions: [
      TextButton(
        onPressed: () => Navigator.pop(context, false),
        child: const Text('Turn off'),
      ),
      TextButton(
        onPressed: () => Navigator.pop(context, true),
        child: const Text('Keep sharing'),
      ),
    ],
  ),
);

/// An explicit choice (the setup question or the switch). Applied natively
/// first and kept for the wallet backup only once native has it, so a failed
/// "on" is never remembered. A failed "off" is still kept: [startDiagnostics]
/// applies a stored off on the next start.
Future<DiagnosticsState> chooseDiagnostics(
  SettingsRepository settings,
  String? userId,
  bool on,
) async {
  final DiagnosticsState state;
  try {
    state = await applyDiagnosticsSharing(on, explicit: true);
  } catch (_) {
    if (!on && userId != null) {
      await settings.setDiagnosticsSharing(userId, false);
    }
    rethrow;
  }
  if (userId != null) await settings.setDiagnosticsSharing(userId, on);
  return state;
}

/// A new install still owed the setup question: nothing may switch sharing on
/// for it until it answers.
Future<bool> diagnosticsChoicePending(
  SettingsRepository settings,
  String? userId,
) async =>
    userId != null &&
    await settings.getSetupPending(userId) &&
    await settings.getDiagnosticsSharing(userId) == null;

/// Why sharing is on but nothing is being recorded, from the native
/// `blockedReason` (DiagnosticsController.state).
String diagnosticsBlockedLabel(String reason) => switch (reason) {
  'signed_out' => 'Paused while signed out',
  'disclosure' => 'Waiting to be confirmed',
  'configuration' => 'Not available in this version of the app',
  _ => 'Paused for now',
};

String _feedbackLabel(DiagnosticsFeedback f) => switch (f) {
  DiagnosticsFeedback.missed => 'Missed an alert',
  DiagnosticsFeedback.late => 'Arrived late',
  DiagnosticsFeedback.wrongPlace => 'Wrong place',
  DiagnosticsFeedback.duplicate => 'Duplicate',
  DiagnosticsFeedback.helpfulCorrect => 'Worked well',
  DiagnosticsFeedback.unknown => 'Something else',
};

const _feedbackOrder = [
  DiagnosticsFeedback.missed,
  DiagnosticsFeedback.late,
  DiagnosticsFeedback.wrongPlace,
  DiagnosticsFeedback.duplicate,
  DiagnosticsFeedback.helpfulCorrect,
  DiagnosticsFeedback.unknown,
];

String _offsetLabel(DiagnosticsArrivalOffset o) => switch (o) {
  DiagnosticsArrivalOffset.under1m => 'Under 1 min',
  DiagnosticsArrivalOffset.m1_5 => '1–5 min',
  DiagnosticsArrivalOffset.m5_15 => '5–15 min',
  DiagnosticsArrivalOffset.over15m => 'Over 15 min',
  DiagnosticsArrivalOffset.unknown => 'Not sure',
};

/// Wireframe "Improve store alerts — sharing on/off".
class DiagnosticsPage extends ConsumerStatefulWidget {
  const DiagnosticsPage({super.key});
  @override
  ConsumerState<DiagnosticsPage> createState() => _DiagnosticsPageState();
}

class _DiagnosticsPageState extends ConsumerState<DiagnosticsPage>
    with WidgetsBindingObserver {
  DiagnosticsState? _state;
  bool _busy = false;
  String? _message;
  Timer? _poll;

  SettingsRepository get _settings =>
      SettingsRepository(ref.read(dataRepositoryProvider));

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    _perform(_load).then((_) {
      if (mounted && _state?.reconfirmRequired == true) _askUpdate();
    });
  }

  Future<void> _askUpdate() async {
    final keep = await askDiagnosticsUpdate(context);
    if (keep == null || !mounted) return;
    await _setSharing(keep);
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    _poll?.cancel();
    super.dispose();
  }

  /// The upload runs natively in the background: read its result again on
  /// return to the app, and every 2 seconds while it is sending.
  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state == AppLifecycleState.resumed && !_busy) _refresh();
  }

  void _show(DiagnosticsState state) {
    _state = state;
    _poll?.cancel();
    if (state.lastUploadState == 'sending') {
      _poll = Timer(const Duration(seconds: 2), _refresh);
    }
  }

  Future<void> _refresh() async {
    try {
      final state = await GeofenceChannel.diagnosticsGetState();
      if (mounted) setState(() => _show(state));
    } catch (_) {
      // The next action or resume shows any failure.
    }
  }

  Future<DiagnosticsState> _load() =>
      startDiagnostics(_settings, ref.read(authProvider).userId);

  /// True when the native call succeeded.
  Future<bool> _perform(Future<DiagnosticsState> Function() action) async {
    setState(() {
      _busy = true;
      _message = null;
    });
    try {
      final state = await action();
      if (mounted) setState(() => _show(state));
      return true;
    } catch (_) {
      if (mounted) {
        setState(() {
          _state = null;
          _message =
              'Alert reports unavailable. No change or delivery has been '
              'confirmed.';
        });
      }
      return false;
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  Future<void> _setSharing(bool enabled) async {
    await _perform(
      () =>
          chooseDiagnostics(_settings, ref.read(authProvider).userId, enabled),
    );
    if (mounted) ref.invalidate(diagnosticsSharingProvider);
  }

  Future<void> _report(
    DiagnosticsFeedback feedback,
    DiagnosticsArrivalOffset offset,
  ) async {
    final sent = await _perform(
      () => GeofenceChannel.diagnosticsReportIssue(
        label: feedback,
        arrivalOffsetBucket: offset,
        authorizeOneShot: true,
      ),
    );
    if (!mounted) return;
    ScaffoldMessenger.of(
      context,
    ).showSnackBar(SnackBar(content: Text(sent ? 'Report sent' : _message!)));
  }

  Future<void> _sendNow() async {
    final sent = await _perform(GeofenceChannel.diagnosticsSendNow);
    if (!mounted) return;
    ScaffoldMessenger.of(context).showSnackBar(
      SnackBar(
        content: Text(
          sent ? "Sending reports. They go out once you're online." : _message!,
        ),
      ),
    );
  }

  Future<void> _deleteSent() async {
    final confirmed = await showDialog<bool>(
      context: context,
      builder: (context) => AlertDialog(
        title: const Text('Delete sent reports?'),
        content: const Text(
          'Asks our server to delete the reports this phone already sent.',
        ),
        actions: [
          TextButton(
            onPressed: () => Navigator.pop(context, false),
            child: const Text('Cancel'),
          ),
          TextButton(
            onPressed: () => Navigator.pop(context, true),
            child: const Text('Delete'),
          ),
        ],
      ),
    );
    if (confirmed != true || !mounted) return;
    await _perform(GeofenceChannel.diagnosticsDeleteSent);
  }

  @override
  Widget build(BuildContext context) {
    final state = _state;
    final palette = AppPalette.of(context);
    return SettingsPage(
      title: 'Improve store alerts',
      children: [
        SettingsGroup(
          children: [
            if (state != null) _sharingRow(state, palette),
            Padding(
              padding: const EdgeInsets.fromLTRB(
                kTextColumn,
                12,
                kRowInset,
                14,
              ),
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Text(
                    'When an alert is missed, late or at the wrong place, a '
                    'short report helps us find out why. Reports aren\'t '
                    'linked to you and are used only to fix store alerts.',
                    style: rowSubtitleStyle(palette),
                  ),
                  if (state != null && state.sharingPreference) ...[
                    const SizedBox(height: 12),
                    _statusLine(state, palette),
                  ],
                ],
              ),
            ),
          ],
        ),
        if (_message != null)
          Padding(
            padding: const EdgeInsets.fromLTRB(kRowInset, 10, kRowInset, 0),
            child: Text(_message!, style: AppText.bodySm(color: palette.red)),
          ),
        if (_busy)
          const Padding(
            padding: EdgeInsets.only(top: 10),
            child: LinearProgressIndicator(),
          ),
        const SizedBox(height: kGroupGap),
        SettingsGroup(
          children: [
            SettingsRow(
              icon: LucideIcons.listChecks,
              title: "What's in a report",
              subtitle: "What's shared, and what never is",
              chevron: true,
              onTap: () =>
                  showProfileSheet(context, const _ReportContentsSheet()),
            ),
            SettingsRow(
              icon: LucideIcons.messageSquareWarning,
              title: 'Report a problem',
              subtitle: 'Missed, late or wrong alert',
              chevron: true,
              enabled: !_busy,
              onTap: () => showProfileSheet(
                context,
                _ReportProblemSheet(
                  onSend: _report,
                  withHistory: state?.effectiveCollection ?? false,
                ),
              ),
            ),
            if (state != null && state.sharingPreference)
              SettingsRow(
                icon: LucideIcons.send,
                title: 'Send reports now',
                subtitle: "Don't wait for the automatic send",
                enabled: !_busy,
                onTap: _sendNow,
              ),
            SettingsRow(
              iconTile: IconTile(
                LucideIcons.trash2,
                color: palette.red,
                background: palette.redBg,
              ),
              title: 'Delete sent reports',
              titleColor: palette.red,
              enabled: !_busy,
              onTap: _deleteSent,
            ),
          ],
        ),
        const GroupCaption(diagnosticsRetention),
      ],
    );
  }

  Widget _sharingRow(DiagnosticsState state, AppPalette palette) {
    final on = state.sharingPreference;
    return SettingsRow(
      iconTile: on
          ? IconTile(
              LucideIcons.shieldCheck,
              color: palette.green,
              background: palette.greenBg,
            )
          : IconTile(LucideIcons.shieldOff, color: palette.muted),
      title: 'Share alert reports',
      subtitle: on ? 'On · sent automatically' : 'Off · nothing is recorded',
      trailing: Switch.adaptive(
        value: on,
        onChanged: _busy ? null : _setSharing,
      ),
    );
  }

  Widget _statusLine(DiagnosticsState state, AppPalette palette) {
    final (color, text) = !state.effectiveCollection
        ? (palette.amber, diagnosticsBlockedLabel(state.blockedReason))
        : state.lastUploadState == 'sending'
        ? (palette.green, 'Sending now')
        : state.pendingAttempts > 0
        ? (
            palette.green,
            '${countOf(state.pendingAttempts, 'visit')} waiting · they send '
                'on their own',
          )
        : state.pendingReports > 0
        ? (
            palette.green,
            '${countOf(state.pendingReports, 'report')} waiting · they send '
                'on their own',
          )
        : (palette.green, 'Nothing waiting to send');
    return Row(
      children: [
        Container(
          width: 8,
          height: 8,
          decoration: BoxDecoration(color: color, shape: BoxShape.circle),
        ),
        const SizedBox(width: 8),
        Expanded(
          child: Text(text, style: AppText.bodySm(color: AppColors.foreground)),
        ),
      ],
    );
  }
}

/// A sheet's title and one-line subtitle, with a round close button.
class _SheetHeader extends StatelessWidget {
  const _SheetHeader({required this.title, required this.subtitle});

  final String title;
  final String subtitle;

  @override
  Widget build(BuildContext context) {
    final palette = AppPalette.of(context);
    return Row(
      children: [
        Expanded(
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Text(
                title,
                style: AppText.titleLg().copyWith(fontWeight: FontWeight.w700),
              ),
              const SizedBox(height: 2),
              Text(subtitle, style: rowSubtitleStyle(palette)),
            ],
          ),
        ),
        Semantics(
          label: 'Close',
          button: true,
          child: GestureDetector(
            onTap: () => Navigator.of(context).pop(),
            child: Container(
              width: 36,
              height: 36,
              alignment: Alignment.center,
              decoration: BoxDecoration(
                color: palette.secondary,
                shape: BoxShape.circle,
              ),
              child: const Icon(LucideIcons.x, size: 18),
            ),
          ),
        ),
      ],
    );
  }
}

/// Wireframe "Sheet — What's in a report".
class _ReportContentsSheet extends StatelessWidget {
  const _ReportContentsSheet();

  static const _included = [
    'When alerts fired, and whether one was held back (for example, you '
        'seemed to be driving)',
    "How accurate the phone's location was, as a rough range",
    'Phone settings that affect alerts (notifications, location permission, '
        'battery)',
    'App version, phone maker and Android version',
    'Rough timing of each alert check (minutes, not dates)',
  ];

  static const _never = [
    'Your location, routes or the stores you visit',
    'Account, device or advertising IDs',
    'Your cards or rewards',
  ];

  @override
  Widget build(BuildContext context) {
    final palette = AppPalette.of(context);
    Widget item(IconData icon, Color color, String text) => Padding(
      padding: const EdgeInsets.only(bottom: 12),
      child: Row(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Icon(icon, size: 18, color: color),
          const SizedBox(width: 12),
          Expanded(child: Text(text, style: AppText.bodyMd())),
        ],
      ),
    );
    return SafeArea(
      child: SingleChildScrollView(
        padding: const EdgeInsets.fromLTRB(kGutter, 4, kGutter, 24),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.stretch,
          mainAxisSize: MainAxisSize.min,
          children: [
            const _SheetHeader(
              title: "What's in a report",
              subtitle: 'Used only to fix store alerts. Not linked to you.',
            ),
            const SizedBox(height: 20),
            for (final t in _included)
              item(LucideIcons.check, palette.green, t),
            Divider(height: 24, color: palette.border),
            Padding(
              padding: const EdgeInsets.only(bottom: 12),
              child: Text(
                'Never included',
                style: AppText.bodyMd(
                  color: palette.muted,
                ).copyWith(fontWeight: FontWeight.w500, fontSize: 12),
              ),
            ),
            for (final t in _never) item(LucideIcons.x, palette.red, t),
            const SizedBox(height: 4),
            Text(diagnosticsRetention, style: rowSubtitleStyle(palette)),
          ],
        ),
      ),
    );
  }
}

/// Wireframe "Sheet — Report a problem". Its caption discloses what is sent,
/// so sending needs no second confirmation.
class _ReportProblemSheet extends StatefulWidget {
  const _ReportProblemSheet({required this.onSend, required this.withHistory});

  final void Function(DiagnosticsFeedback, DiagnosticsArrivalOffset) onSend;

  /// Sharing is on, so native sends the pending alert history with it.
  final bool withHistory;

  @override
  State<_ReportProblemSheet> createState() => _ReportProblemSheetState();
}

class _ReportProblemSheetState extends State<_ReportProblemSheet> {
  DiagnosticsFeedback _feedback = DiagnosticsFeedback.missed;
  DiagnosticsArrivalOffset _offset = DiagnosticsArrivalOffset.unknown;

  Widget _chips<T>(
    List<T> options,
    T selected,
    String Function(T) labelOf,
    ValueChanged<T> onSelected,
  ) => Wrap(
    spacing: 8,
    runSpacing: 8,
    children: [
      for (final o in options)
        ChoiceChip(
          label: Text(labelOf(o)),
          selected: o == selected,
          labelStyle: AppText.bodySm(
            color: o == selected ? AppColors.onPrimary : null,
          ),
          onSelected: (_) => onSelected(o),
        ),
    ],
  );

  @override
  Widget build(BuildContext context) {
    final palette = AppPalette.of(context);
    final label = AppText.labelSm(color: palette.muted);
    return SafeArea(
      child: SingleChildScrollView(
        padding: const EdgeInsets.fromLTRB(kGutter, 4, kGutter, 24),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.stretch,
          mainAxisSize: MainAxisSize.min,
          children: [
            const _SheetHeader(
              title: 'Report a problem',
              subtitle: 'Tell us what went wrong with a store alert.',
            ),
            const SizedBox(height: 20),
            Text('What happened?', style: label),
            const SizedBox(height: 8),
            _chips(
              _feedbackOrder,
              _feedback,
              _feedbackLabel,
              (f) => setState(() => _feedback = f),
            ),
            const SizedBox(height: 20),
            Text('How long had you been there?', style: label),
            const SizedBox(height: 8),
            _chips(
              DiagnosticsArrivalOffset.values,
              _offset,
              _offsetLabel,
              (o) => setState(() => _offset = o),
            ),
            const SizedBox(height: 24),
            FilledButton(
              style: FilledButton.styleFrom(
                minimumSize: const Size.fromHeight(48),
              ),
              onPressed: () {
                Navigator.of(context).pop();
                widget.onSend(_feedback, _offset);
              },
              child: const Text('Send report'),
            ),
            const SizedBox(height: 8),
            Text(
              widget.withHistory
                  ? 'Sent with your recent alert history.'
                  : 'Sharing is off, so only this report is sent, without '
                        'your alert history.',
              style: rowSubtitleStyle(palette),
              textAlign: TextAlign.center,
            ),
          ],
        ),
      ),
    );
  }
}
