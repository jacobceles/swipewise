import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:lucide_icons_flutter/lucide_icons.dart';
import 'package:material_ui/material_ui.dart';

import '../../api/settings_repository.dart';
import '../../nearby/diagnostics_state.dart';
import '../../nearby/geofence_channel.dart';
import '../../providers/auth_provider.dart';
import '../../providers/data_providers.dart';
import '../../theme/app_theme.dart';
import 'about_page.dart';
import 'profile_ui.dart';

const diagnosticsDisclosureVersion = 1;
const diagnosticsOrigin = String.fromEnvironment('R2_BASE_URL');
const diagnosticsDescription =
    'Sends short reports on alert timing and reliability, used only to fix and '
    'improve store alerts. No location, store names, account or device IDs. '
    'Not linked to you.';
const diagnosticsShared =
    'Shared: alert timing, rough location-accuracy bands (never the location '
    'itself), whether an alert was held back (for example because you seemed '
    'to be driving), Android settings that affect alerts (notifications, '
    'permissions, battery), app version, phone maker and Android version, and '
    'feedback you choose to send.';
const diagnosticsNeverShared =
    'Never shared: location or coordinates, store or place names, routes, '
    'account, device or advertising IDs, cards or rewards.';
const diagnosticsRetention =
    'Kept on the phone up to 48 hours until sent; sent reports are deleted 90 '
    'days after we receive them.';

Future<DiagnosticsState> configureDiagnostics({
  DiagnosticsDisclosureAction action = DiagnosticsDisclosureAction.none,
}) => GeofenceChannel.diagnosticsConfigure(
  disclosureVersion: diagnosticsDisclosureVersion,
  trustedR2Origin: diagnosticsOrigin,
  disclosureAction: action,
);

/// On means automatic: an on preference is confirmed natively without a prompt
/// (internal-test build decision, Nov 26 2026). Explicit off always wins.
Future<DiagnosticsState> enableDiagnosticsIfOn() async {
  final state = await configureDiagnostics();
  if (!state.sharingPreference || !state.disclosureRequired) return state;
  return configureDiagnostics(action: DiagnosticsDisclosureAction.continueWith);
}

/// What the Settings switch does natively: off is an explicit off, on is
/// confirmed at once. Also how a restored backup's choice is applied.
Future<DiagnosticsState> applyDiagnosticsSharing(bool on) async {
  final state = await GeofenceChannel.diagnosticsSetSharing(on);
  if (!on || !state.disclosureRequired) return state;
  return configureDiagnostics(action: DiagnosticsDisclosureAction.continueWith);
}

/// An explicit choice (the setup question or the switch): kept for the wallet
/// backup, then applied natively.
Future<DiagnosticsState> chooseDiagnostics(
  SettingsRepository settings,
  String? userId,
  bool on,
) async {
  if (userId != null) await settings.setDiagnosticsSharing(userId, on);
  return applyDiagnosticsSharing(on);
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

class DiagnosticsPage extends ConsumerStatefulWidget {
  const DiagnosticsPage({super.key});
  @override
  ConsumerState<DiagnosticsPage> createState() => _DiagnosticsPageState();
}

class _DiagnosticsPageState extends ConsumerState<DiagnosticsPage> {
  DiagnosticsState? _state;
  bool _busy = false;
  String? _message;
  DiagnosticsFeedback _feedback = DiagnosticsFeedback.missed;
  DiagnosticsArrivalOffset _offset = DiagnosticsArrivalOffset.unknown;
  bool _showShared = false;

  SettingsRepository get _settings =>
      SettingsRepository(ref.read(dataRepositoryProvider));

  @override
  void initState() {
    super.initState();
    _perform(_load);
  }

  Future<DiagnosticsState> _load() async =>
      await diagnosticsChoicePending(_settings, ref.read(authProvider).userId)
      ? configureDiagnostics()
      : enableDiagnosticsIfOn();

  Future<void> _perform(Future<DiagnosticsState> Function() action) async {
    setState(() {
      _busy = true;
      _message = null;
    });
    try {
      final state = await action();
      if (mounted) setState(() => _state = state);
    } catch (_) {
      if (mounted) {
        setState(() {
          _state = null;
          _message =
              'Diagnostics unavailable. No change or delivery has been confirmed.';
        });
      }
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  Future<void> _setSharing(bool enabled) => _perform(
    () => chooseDiagnostics(_settings, ref.read(authProvider).userId, enabled),
  );

  Future<void> _report() async {
    final allowed = await showDialog<bool>(
      context: context,
      builder: (context) => AlertDialog(
        title: const Text('Send this issue report?'),
        content: const SingleChildScrollView(
          child: Text(
            'This sends your selected feedback and the Android settings that '
            'affect alerts. If sharing is off, it sends only this one report, '
            'without earlier alert history, and leaves sharing off.',
          ),
        ),
        actions: [
          TextButton(
            onPressed: () => Navigator.pop(context, false),
            child: const Text('Cancel'),
          ),
          TextButton(
            onPressed: () => Navigator.pop(context, true),
            child: const Text('Send issue report'),
          ),
        ],
      ),
    );
    if (allowed != true || !mounted) return;
    await _perform(
      () => GeofenceChannel.diagnosticsReportIssue(
        label: _feedback,
        arrivalOffsetBucket: _offset,
        authorizeOneShot: true,
      ),
    );
  }

  @override
  Widget build(BuildContext context) {
    final state = _state;
    final palette = AppPalette.of(context);
    return SettingsPage(
      title: 'Store-alert diagnostics',
      children: [
        if (state != null)
          SwitchListTile(
            title: const Text('Share store-alert diagnostics'),
            value: state.sharingPreference,
            onChanged: _busy ? null : _setSharing,
          ),
        const GroupCaption(diagnosticsDescription),
        const SizedBox(height: 12),
        SettingsGroup(
          children: [
            SettingsRow(
              icon: LucideIcons.info,
              title: "What's shared",
              trailing: Icon(
                _showShared ? LucideIcons.chevronUp : LucideIcons.chevronDown,
                size: 18,
                color: palette.muted,
              ),
              onTap: () => setState(() => _showShared = !_showShared),
            ),
            SettingsRow(
              icon: LucideIcons.shieldCheck,
              title: 'Privacy policy',
              trailing: Icon(
                LucideIcons.externalLink,
                size: 18,
                color: palette.muted,
              ),
              onTap: () => AboutPage.openLink(
                context,
                AboutPage.privacyPolicy,
                'the privacy policy',
              ),
            ),
          ],
        ),
        if (_showShared) ...const [
          GroupCaption(diagnosticsShared),
          GroupCaption(diagnosticsNeverShared),
          GroupCaption(diagnosticsRetention),
        ],
        if (state != null) ...[
          Text(
            state.effectiveCollection
                ? 'Automatic recording enabled.'
                : 'Automatic recording disabled: ${state.blockedReason}.',
          ),
          Text(
            'Pending reports: ${state.pendingReports}. Upload: ${state.uploadStatus}.',
          ),
          Text(
            'Deletion receipts: ${state.deletionReceipts}. Deletion: ${state.deletionStatus}.',
          ),
          TextButton(
            onPressed: _busy
                ? null
                : () => _perform(GeofenceChannel.diagnosticsSendNow),
            child: const Text('Queue pending reports'),
          ),
          TextButton(
            onPressed: _busy
                ? null
                : () => _perform(GeofenceChannel.diagnosticsDeleteSent),
            child: const Text('Delete sent diagnostics'),
          ),
        ],
        if (_message != null) Text(_message!),
        if (_busy) const LinearProgressIndicator(),
        TextButton(
          onPressed: _busy ? null : () => _perform(enableDiagnosticsIfOn),
          child: const Text('Refresh status'),
        ),
        const Text('Report a store-alert issue'),
        DropdownButton<DiagnosticsFeedback>(
          value: _feedback,
          isExpanded: true,
          items: [
            for (final value in DiagnosticsFeedback.values)
              DropdownMenuItem(value: value, child: Text(value.label)),
          ],
          onChanged: _busy
              ? null
              : (value) {
                  if (value != null) setState(() => _feedback = value);
                },
        ),
        const Text('How long before the alert/report did you arrive?'),
        DropdownButton<DiagnosticsArrivalOffset>(
          value: _offset,
          isExpanded: true,
          items: [
            for (final value in DiagnosticsArrivalOffset.values)
              DropdownMenuItem(value: value, child: Text(value.label)),
          ],
          onChanged: _busy
              ? null
              : (value) {
                  if (value != null) setState(() => _offset = value);
                },
        ),
        TextButton(
          onPressed: _busy ? null : _report,
          child: const Text('Report issue'),
        ),
      ],
    );
  }
}
