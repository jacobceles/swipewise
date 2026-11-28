/// Device-local native state, never persisted in the wallet or its backups.
/// Only the user's explicit on/off choice is backed up
/// (`SettingsRepository.diagnosticsSharingKey`), and a restore re-applies it.
/// The map shape is tool/diagnostics_protocol/v2/README.md's State.
class DiagnosticsState {
  const DiagnosticsState({
    required this.sharingPreference,
    required this.disclosureRequired,
    required this.effectiveCollection,
    required this.blockedReason,
    required this.pendingAttempts,
    required this.pendingReports,
    required this.deletionReceipts,
    required this.deletionStatus,
    required this.budgetRemaining,
    required this.nextAvailableAt,
    required this.lastUploadState,
    required this.lastUploadAt,
    required this.lastUploadFailure,
    required this.reconfirmRequired,
  });

  final bool sharingPreference;
  final bool disclosureRequired;
  final bool effectiveCollection;

  /// 'none', 'off', 'disclosure', 'configuration' or 'signed_out'.
  final String blockedReason;

  /// Attempts not yet packaged plus those in packaged reports not yet sent.
  final int pendingAttempts;
  final int pendingReports;
  final int deletionReceipts;

  /// 'idle' or 'queued'.
  final String deletionStatus;

  /// Reports that may still be sent in the trailing 24 hours (0–8).
  final int budgetRemaining;

  /// When the next send is allowed; set only when [budgetRemaining] is 0.
  final DateTime? nextAvailableAt;

  /// The last upload run that tried to send: 'idle', 'sending', 'sent' or
  /// 'failed'. 'sending' only while a run is transmitting.
  final String lastUploadState;
  final DateTime? lastUploadAt;

  /// Set only when [lastUploadState] is 'failed': 'offline', 'server',
  /// 'limit', 'paused' or 'unavailable'.
  final String? lastUploadFailure;

  /// Sharing is on and was confirmed under an older disclosure: ask once.
  final bool reconfirmRequired;

  factory DiagnosticsState.fromMap(Map<Object?, Object?> map) {
    void exactKeys(Map<Object?, Object?> value, Set<String> keys) {
      if (value.length != keys.length || !keys.every(value.containsKey)) {
        throw const FormatException('Invalid diagnostics state');
      }
    }

    exactKeys(map, const {
      'sharingPreference',
      'disclosureRequired',
      'effectiveCollection',
      'blockedReason',
      'pendingAttempts',
      'pendingReports',
      'deletionReceipts',
      'deletionStatus',
      'budgetRemaining',
      'nextAvailableAt',
      'lastUpload',
      'reconfirmRequired',
    });
    bool flag(String key) {
      final value = map[key];
      if (value is! bool) {
        throw const FormatException('Invalid diagnostics flag');
      }
      return value;
    }

    int count(String key, [int max = 65535]) {
      final value = map[key];
      if (value is! int || value < 0 || value > max) {
        throw const FormatException('Invalid diagnostics count');
      }
      return value;
    }

    String category(Object? value, Set<String> allowed) {
      if (value is! String || !allowed.contains(value)) {
        throw const FormatException('Invalid diagnostics status');
      }
      return value;
    }

    DateTime? time(Object? value) {
      if (value == null) return null;
      if (value is! int || value <= 0) {
        throw const FormatException('Invalid diagnostics time');
      }
      return DateTime.fromMillisecondsSinceEpoch(value);
    }

    final upload = map['lastUpload'];
    if (upload is! Map<Object?, Object?>) {
      throw const FormatException('Invalid diagnostics upload');
    }
    exactKeys(upload, const {'state', 'finishedAt', 'failureReason'});
    final uploadState = category(upload['state'], const {
      'idle',
      'sending',
      'sent',
      'failed',
    });
    final failure = upload['failureReason'] == null
        ? null
        : category(upload['failureReason'], const {
            'offline',
            'server',
            'limit',
            'paused',
            'unavailable',
          });
    if ((uploadState == 'failed') != (failure != null)) {
      throw const FormatException('Invalid diagnostics upload');
    }
    final budget = count('budgetRemaining', 8);
    final next = time(map['nextAvailableAt']);
    if ((budget == 0) != (next != null)) {
      throw const FormatException('Invalid diagnostics budget');
    }
    return DiagnosticsState(
      sharingPreference: flag('sharingPreference'),
      disclosureRequired: flag('disclosureRequired'),
      effectiveCollection: flag('effectiveCollection'),
      blockedReason: category(map['blockedReason'], const {
        'none',
        'off',
        'disclosure',
        'configuration',
        'signed_out',
      }),
      pendingAttempts: count('pendingAttempts'),
      pendingReports: count('pendingReports'),
      deletionReceipts: count('deletionReceipts'),
      deletionStatus: category(map['deletionStatus'], const {'idle', 'queued'}),
      budgetRemaining: budget,
      nextAvailableAt: next,
      lastUploadState: uploadState,
      lastUploadAt: time(upload['finishedAt']),
      lastUploadFailure: failure,
      reconfirmRequired: flag('reconfirmRequired'),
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
  helpfulCorrect('helpful_correct'),
  late('late'),
  missed('missed'),
  wrongPlace('unwanted_wrong_place'),
  duplicate('duplicate'),
  unknown('unknown');

  const DiagnosticsFeedback(this.wireValue);
  final String wireValue;
}

enum DiagnosticsArrivalOffset {
  under1m('under1m'),
  m1_5('m1_5'),
  m5_15('m5_15'),
  over15m('over15m'),
  unknown('unknown');

  const DiagnosticsArrivalOffset(this.wireValue);
  final String wireValue;
}
