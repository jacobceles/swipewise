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
    required this.lastUploadState,
    required this.lastUploadAt,
    required this.lastUploadFailure,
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

  /// The last upload run that tried to send: 'idle', 'sending', 'sent' or
  /// 'failed'. 'sending' only while a run is transmitting.
  final String lastUploadState;
  final DateTime? lastUploadAt;

  /// Set only when [lastUploadState] is 'failed': 'offline', 'server',
  /// 'paused' or 'unavailable'.
  final String? lastUploadFailure;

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
      'lastUpload',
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
            'paused',
            'unavailable',
          });
    if ((uploadState == 'failed') != (failure != null)) {
      throw const FormatException('Invalid diagnostics upload');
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
      lastUploadState: uploadState,
      lastUploadAt: time(upload['finishedAt']),
      lastUploadFailure: failure,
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

/// What started a store-area registration (v2 README, `registrationTrigger`).
/// Background triggers are named natively; the app's own run is `app`.
const diagnosticsRegistrationTriggers = {
  'boundary',
  'ar_settle',
  'vehicle_exit',
  'fallback',
  'periodic',
  'app',
  'boot',
  'update',
  'os_recovery',
};

/// How a registration ended. `deferred_driving` is recorded natively: the
/// background run never starts Dart while driving.
enum DiagnosticsRegistrationOutcome {
  okCache('ok_cache'),
  okSearch('ok_search'),
  partial('partial'),
  failedLocation('failed_location'),
  failedPlaces('failed_places'),
  failedGms('failed_gms'),
  failedOther('failed_other');

  const DiagnosticsRegistrationOutcome(this.wireValue);
  final String wireValue;
}

/// How far the registered area reaches from the user; never the radius.
enum DiagnosticsCoverage {
  m0_75('m0_75'),
  m75_150('m75_150'),
  m150_300('m150_300'),
  over300('over300');

  const DiagnosticsCoverage(this.wireValue);
  final String wireValue;

  static DiagnosticsCoverage of(double metres) => metres <= 75
      ? m0_75
      : metres <= 150
      ? m75_150
      : metres <= 300
      ? m150_300
      : over300;
}

/// Extra Places requests a search spent splitting crowded categories; the
/// budget is six.
enum DiagnosticsRefinement {
  none('none'),
  r2('r2'),
  r4('r4'),
  r6Exhausted('r6_exhausted');

  const DiagnosticsRefinement(this.wireValue);
  final String wireValue;

  static DiagnosticsRefinement of(int requests) => requests <= 0
      ? none
      : requests <= 2
      ? r2
      : requests <= 4
      ? r4
      : r6Exhausted;
}

/// What bounded the registered area, in this precedence.
enum DiagnosticsCoverageLimiter {
  partialError('partial_error'),
  merchantCap('merchant_cap'),
  placesCap('places_cap'),
  none('none');

  const DiagnosticsCoverageLimiter(this.wireValue);
  final String wireValue;

  static DiagnosticsCoverageLimiter of({
    required bool partial,
    required bool merchantCapped,
    required bool placesCapped,
  }) => partial
      ? partialError
      : merchantCapped
      ? merchantCap
      : placesCapped
      ? placesCap
      : none;
}

/// How many store areas a registration set up; never the count.
enum DiagnosticsFenceCount {
  zero('zero'),
  c1_10('c1_10'),
  c11_30('c11_30'),
  c31_49('c31_49'),
  c50Capped('c50_capped');

  const DiagnosticsFenceCount(this.wireValue);
  final String wireValue;

  static DiagnosticsFenceCount of(int count) => count <= 0
      ? zero
      : count <= 10
      ? c1_10
      : count <= 30
      ? c11_30
      : count <= 49
      ? c31_49
      : c50Capped;
}

/// How [LocationService.getOneShot] got its fix; never the fix or its age.
enum DiagnosticsRegistrationFix {
  fresh('fresh'),
  lastKnownUnder60s('last_known_under_60s'),
  retry('retry'),
  failed('failed');

  const DiagnosticsRegistrationFix(this.wireValue);
  final String wireValue;
}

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
