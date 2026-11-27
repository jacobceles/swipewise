/// Device-local native state, never persisted in the wallet or its backups.
/// Only the user's explicit on/off choice is backed up
/// (`SettingsRepository.diagnosticsSharingKey`), and a restore re-applies it.
class DiagnosticsState {
  const DiagnosticsState({
    required this.sharingPreference,
    required this.disclosureRequired,
    required this.effectiveCollection,
    required this.blockedReason,
    required this.pendingReports,
    required this.deletionReceipts,
    required this.uploadStatus,
    required this.deletionStatus,
  });

  final bool sharingPreference;
  final bool disclosureRequired;
  final bool effectiveCollection;
  final String blockedReason;
  final int pendingReports;
  final int deletionReceipts;
  final String uploadStatus;
  final String deletionStatus;

  factory DiagnosticsState.fromMap(Map<Object?, Object?> map) {
    const keys = {
      'sharingPreference',
      'disclosureRequired',
      'effectiveCollection',
      'blockedReason',
      'pendingReports',
      'deletionReceipts',
      'uploadStatus',
      'deletionStatus',
    };
    if (map.length != keys.length || !keys.every(map.containsKey)) {
      throw const FormatException('Invalid diagnostics state');
    }
    bool flag(String key) {
      final value = map[key];
      if (value is! bool) {
        throw const FormatException('Invalid diagnostics flag');
      }
      return value;
    }

    int count(String key) {
      final value = map[key];
      if (value is! int || value < 0 || value > 65535) {
        throw const FormatException('Invalid diagnostics count');
      }
      return value;
    }

    String category(String key, Set<String> allowed) {
      final value = map[key];
      if (value is! String || !allowed.contains(value)) {
        throw const FormatException('Invalid diagnostics status');
      }
      return value;
    }

    return DiagnosticsState(
      sharingPreference: flag('sharingPreference'),
      disclosureRequired: flag('disclosureRequired'),
      effectiveCollection: flag('effectiveCollection'),
      blockedReason: category('blockedReason', {
        'none',
        'off',
        'disclosure',
        'configuration',
        'signed_out',
        'storage',
      }),
      pendingReports: count('pendingReports'),
      deletionReceipts: count('deletionReceipts'),
      uploadStatus: category('uploadStatus', {
        'idle',
        'queued',
        'sending',
        'budget_exhausted',
        'unavailable',
      }),
      deletionStatus: category('deletionStatus', {
        'idle',
        'queued',
        'sending',
        'unavailable',
      }),
    );
  }
}

enum DiagnosticsDisclosureAction { none, continueWith, continueWithout }

enum DiagnosticsDiscovery {
  available('available'),
  cacheOnly('cache_only'),
  unavailable('unavailable'),
  unknown('unknown');

  const DiagnosticsDiscovery(this.wireValue);
  final String wireValue;
}

enum DiagnosticsRegistration { registered, partial, unavailable, unknown }

enum DiagnosticsCache { hit, miss, expired, unknown }

enum DiagnosticsFeedback {
  helpfulCorrect('helpful_correct', 'Helpful and correct'),
  late('late', 'Alert arrived late'),
  missed('missed', 'Missed an alert'),
  wrongPlace('unwanted_wrong_place', 'Unwanted or wrong place'),
  duplicate('duplicate', 'Duplicate alert'),
  unknown('unknown', 'Something else');

  const DiagnosticsFeedback(this.wireValue, this.label);
  final String wireValue;
  final String label;
}

enum DiagnosticsArrivalOffset {
  under1m('under1m', 'Less than a minute'),
  m1_5('m1_5', '1–5 minutes'),
  m5_15('m5_15', '5–15 minutes'),
  over15m('over15m', 'Over 15 minutes'),
  unknown('unknown', 'Not sure');

  const DiagnosticsArrivalOffset(this.wireValue, this.label);
  final String wireValue;
  final String label;
}
