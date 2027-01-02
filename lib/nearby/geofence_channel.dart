import 'dart:convert';

import 'package:flutter/services.dart';

import '../util/logger.dart';
import 'diagnostics_state.dart';

class GeofenceChannel {
  static const _channel = MethodChannel('com.appsoflife/geofence');

  static Future<DiagnosticsState> _diagnosticsState(
    String method, [
    Map<String, Object?>? arguments,
  ]) async {
    final map = await _channel.invokeMapMethod<Object?, Object?>(
      method,
      arguments,
    );
    if (map == null) throw const FormatException('Missing diagnostics state');
    return DiagnosticsState.fromMap(map);
  }

  static Future<DiagnosticsState> diagnosticsGetState() =>
      _diagnosticsState('diagnostics.getState');

  static Future<DiagnosticsState> diagnosticsConfigure({
    required int disclosureVersion,
    required String trustedR2Origin,
    DiagnosticsDisclosureAction disclosureAction =
        DiagnosticsDisclosureAction.none,
    bool? sharingPreference,
  }) {
    if (disclosureVersion < 1 || disclosureVersion > 65535) {
      throw ArgumentError.value(disclosureVersion, 'disclosureVersion');
    }
    return _diagnosticsState('diagnostics.configure', {
      'disclosureVersion': disclosureVersion,
      'trustedR2Origin': trustedR2Origin,
      'disclosureAction': switch (disclosureAction) {
        DiagnosticsDisclosureAction.none => 'none',
        DiagnosticsDisclosureAction.continueWith => 'continue_with',
        DiagnosticsDisclosureAction.continueWithout => 'continue_without',
      },
      'sharingPreference': ?sharingPreference,
    });
  }

  static Future<DiagnosticsState> diagnosticsSetSharing(bool enabled) =>
      _diagnosticsState('diagnostics.setSharing', {'enabled': enabled});

  static Future<DiagnosticsState> diagnosticsDeleteSent() =>
      _diagnosticsState('diagnostics.deleteSent');

  /// Queues the upload work; changes nothing natively and spends no budget.
  static Future<DiagnosticsState> diagnosticsSendNow() =>
      _diagnosticsState('diagnostics.sendNow');

  static Future<void> diagnosticsObserveHealth({
    required DiagnosticsDiscovery discovery,
    required DiagnosticsRegistration registration,
    required DiagnosticsCache cache,
    required bool incomplete,
    String? trigger,
    DiagnosticsRegistrationOutcome? outcome,
    DiagnosticsCoverage? coverage,
    DiagnosticsRegistrationFix? fix,
    DiagnosticsRefinement? refinement,
    DiagnosticsCoverageLimiter? limiter,
    DiagnosticsFenceCount? fences,
  }) => _channel.invokeMethod<void>('diagnostics.observeHealth', {
    'discovery': discovery.wireValue,
    'registration': registration.name,
    'cache': cache.name,
    'incomplete': incomplete,
    if (diagnosticsRegistrationTriggers.contains(trigger))
      'registrationTrigger': trigger,
    'registrationOutcome': ?outcome?.wireValue,
    'coverageBucket': ?coverage?.wireValue,
    'registrationFix': ?fix?.wireValue,
    'refinementUsed': ?refinement?.wireValue,
    'coverageLimiter': ?limiter?.wireValue,
    'fenceCountBucket': ?fences?.wireValue,
  });

  /// Each `zone` describes one registered geofence. The `options` list is the
  /// merchants we want to surface for that zone - usually one entry, but
  /// multiple when overlapping merchants were clustered together.
  static Future<int> registerSet({
    required String userId,
    required int accountEpoch,
    required List<Map<String, dynamic>> zones,
    Map<String, dynamic>? boundary,
    int recoveryGeneration = 0,
    bool needsRefresh = false,
    int optionRevision = 0,
  }) async {
    final count = await _channel.invokeMethod<int>('registerSet', {
      'user_id': userId,
      'account_epoch': accountEpoch,
      'zones': zones,
      'boundary': boundary,
      'recovery_generation': recoveryGeneration,
      // A partial search, stale fallback or rough fix: native keeps the search owed.
      'needs_refresh': needsRefresh,
      // Native keeps any mute or pick sent by [updateOption] after this read.
      'option_revision': optionRevision,
    });
    return count ?? 0;
  }

  /// The area the registered fences cover; null when none are registered.
  static Future<({double lat, double lng, double radiusM})?>
  registeredBoundary() async {
    final m = await _channel.invokeMapMethod<String, Object?>(
      'registeredBoundary',
    );
    return m == null
        ? null
        : (
            lat: (m['lat'] as num).toDouble(),
            lng: (m['lng'] as num).toDouble(),
            radiusM: (m['radius_m'] as num).toDouble(),
          );
  }

  /// The native count of [updateOption] calls. Read before the mutes and
  /// picks that go into a registration.
  static Future<int> optionRevision() async =>
      await _channel.invokeMethod<int>('optionRevision') ?? 0;

  /// Applies a mute or a pick to the registered fences at once, with no
  /// search or registration. Commit it to swipewise.db first. Native drops it
  /// once [userId] is no longer the phone's account.
  static Future<void> updateOption({
    required String userId,
    required String merchantId,
    bool? muted,
    int? pickedAt,
  }) => _channel.invokeMethod('updateOption', {
    'user_id': userId,
    'merchant_id': merchantId,
    'muted': ?muted,
    'picked_at': ?pickedAt,
  });

  /// The bank offers an alert may still name. A registered store keeps its
  /// offer's text until the next registration; without its key in here, native
  /// leaves that line out. Best-effort like the alerts themselves: sent again
  /// at every start.
  static Future<void> currentOffers({
    required String userId,
    required List<String> keys,
  }) async {
    try {
      await _channel.invokeMethod('currentOffers', {
        'user_id': userId,
        'keys': keys,
      });
    } catch (e) {
      Log.w('geofence', 'current offers not sent: ${e.runtimeType}');
    }
  }

  /// Sends [message] to the native walk-in logcat line (`SW.walkin`, see
  /// `WalkinLog`), so registration lines sit beside the fence and dwell lines
  /// they explain. Debug builds also keep them in `walkin-debug.log`.
  /// Best-effort: never fails a registration.
  static Future<void> walkinLog(String message) async {
    try {
      await _channel.invokeMethod('walkinLog', message);
    } catch (_) {}
  }

  static Future<void> unregisterAll({
    required String userId,
    required int accountEpoch,
  }) async {
    await _channel.invokeMethod('unregisterAll', {
      'user_id': userId,
      'account_epoch': accountEpoch,
    });
  }

  static Future<void> clearAccountState() =>
      _channel.invokeMethod('clearAccountState');

  /// The UI isolate's signed-in user (sign-in and app start), mirrored
  /// natively so native never reads swipewise.db. Queued behind any
  /// in-flight registration or sign-out cleanup.
  static Future<void> syncUser(String userId) =>
      _channel.invokeMethod('syncUser', {'user_id': userId});

  /// Background isolates only: fills the native mirror after an upgrade,
  /// unless it is already set, the user signed out, or the account changed
  /// since [accountEpoch] was read.
  static Future<void> seedUserIfUnset({
    required String userId,
    required int accountEpoch,
  }) => _channel.invokeMethod('seedUserIfUnset', {
    'user_id': userId,
    'account_epoch': accountEpoch,
  });

  /// Whether Android exempts SwipeWise from battery optimization
  /// ("Unrestricted"), read from PowerManager.
  static Future<bool> isIgnoringBatteryOptimizations() async {
    try {
      return await _channel.invokeMethod<bool>(
            'isIgnoringBatteryOptimizations',
          ) ??
          false;
    } on MissingPluginException {
      return false; // No Android walk-in plugin: nothing exempts the app.
    }
  }

  /// SwipeWise's battery page in Android Settings, or the nearest page the
  /// phone has.
  static Future<void> openBatterySettings() =>
      _channel.invokeMethod('openBatterySettings');

  /// Whether Battery Saver is on and keeps the location from apps that are not
  /// on screen, so no store is noticed (see `batterySaverStopsLocation`).
  static Future<bool> batterySaverStopsLocation() async {
    try {
      return await _channel.invokeMethod<bool>('batterySaverStopsLocation') ??
          false;
    } on MissingPluginException {
      return false;
    }
  }

  static Future<void> openBatterySaverSettings() =>
      _channel.invokeMethod('openBatterySaverSettings');

  /// ISO country of the mobile network the phone is on (or of a cell nearby),
  /// also while its data is off. Null when Android has none: airplane mode, no
  /// signal, no radio.
  static Future<String?> networkCountry() async {
    try {
      final iso = await _channel.invokeMethod<String>('networkCountry');
      return iso == null || iso.isEmpty ? null : iso.toUpperCase();
    } catch (_) {
      return null;
    }
  }

  static Future<int> accountEpoch() async =>
      await _channel.invokeMethod<int>('accountEpoch') ?? 0;

  static Future<int> recoveryGeneration() async =>
      await _channel.invokeMethod<int>('recoveryGeneration') ?? 0;

  /// [recoveryGeneration] is the one this run read at its start: native
  /// replaces that request's placeholder due with the 5/15/60 min backoff.
  static Future<void> requestRefresh({
    required String userId,
    required int accountEpoch,
    required int recoveryGeneration,
  }) => _channel.invokeMethod('requestRefresh', {
    'user_id': userId,
    'account_epoch': accountEpoch,
    'recovery_generation': recoveryGeneration,
  });

  static Future<void> startActivityUpdates() async {
    try {
      await _channel.invokeMethod('startActivityUpdates');
    } catch (e) {
      Log.w('geofence', 'Activity subscription dispatch failed', e);
    }
  }

  static Future<int> getRegisteredCount() async {
    final c = await _channel.invokeMethod<int>('getRegisteredCount');
    return c ?? 0;
  }

  /// Retains notification confidence for both single-store and cluster taps.
  /// Older option-only payloads remain usable with unknown confidence.
  static Future<PendingMerchantNotification?> consumePendingMerchant() async {
    final raw = await _channel.invokeMethod<String>('consumePendingMerchant');
    if (raw == null || raw.isEmpty) return null;
    try {
      return PendingMerchantNotification.fromJson(jsonDecode(raw));
    } catch (_) {
      return null;
    }
  }

  /// Debug-only: fires a fake dwell notification so we can test the deep
  /// link end-to-end without driving to a real merchant.
  static Future<void> fireTestNotification({
    List<PendingMerchantOption>? options,
    bool approximate = false,
  }) {
    return _channel.invokeMethod('fireTestNotification', {
      'approximate': approximate,
      if (options != null)
        'options': options.map((o) => o.toJson()).toList(growable: false),
    });
  }
}

enum PendingMerchantConfidence { resolved, approximate, unknown }

class PendingMerchantNotification {
  const PendingMerchantNotification({
    required this.options,
    required this.confidence,
  });

  final List<PendingMerchantOption> options;
  final PendingMerchantConfidence confidence;

  bool get isUncertain => confidence != PendingMerchantConfidence.resolved;

  factory PendingMerchantNotification.fromJson(dynamic json) {
    final List<dynamic> options;
    var confidence = PendingMerchantConfidence.unknown;
    if (json is List) {
      options = json;
    } else if (json is Map<String, dynamic> &&
        json['version'] == 1 &&
        json['options'] is List) {
      options = json['options'] as List;
      confidence = PendingMerchantConfidence.values.firstWhere(
        (value) => value.name == json['confidence'],
        orElse: () => PendingMerchantConfidence.unknown,
      );
    } else {
      throw const FormatException('Unsupported merchant notification');
    }
    return PendingMerchantNotification(
      options: options
          .map(
            (option) =>
                PendingMerchantOption.fromJson(option as Map<String, dynamic>),
          )
          .toList(growable: false),
      confidence: confidence,
    );
  }
}

class PendingMerchantOption {
  final String merchantId;
  final String name;
  final String? category;
  final String? bestCardName;
  final double? bestRate;

  /// 'USD' (any cash back, and alerts from older versions) | 'POINTS' |
  /// 'MILES': "5%" vs "5x".
  final String bestCurrency;

  /// Set when the card costs more than it earns there; 0 when it is named only
  /// for its missing foreign fee (`unratedLine`).
  final double? bestCost;

  /// Why no card is named there ("Costco takes Visa only").
  final String? noCardReason;

  const PendingMerchantOption({
    required this.merchantId,
    required this.name,
    this.category,
    this.bestCardName,
    this.bestRate,
    this.bestCurrency = 'USD',
    this.bestCost,
    this.noCardReason,
  });

  Map<String, dynamic> toJson() => {
    'merchant_id': merchantId,
    'name': name,
    if (category != null) 'category': category,
    if (bestCardName != null) 'best_card_name': bestCardName,
    if (bestRate != null) 'best_rate': bestRate,
    'best_currency': bestCurrency,
    if (bestCost != null) 'best_cost': bestCost,
    'no_card_reason': ?noCardReason,
  };

  static PendingMerchantOption fromJson(Map<String, dynamic> j) =>
      PendingMerchantOption(
        merchantId: j['merchant_id'] as String,
        name: j['name'] as String,
        category: j['category'] as String?,
        bestCardName: j['best_card_name'] as String?,
        bestRate: (j['best_rate'] as num?)?.toDouble(),
        bestCurrency: j['best_currency'] as String? ?? 'USD',
        bestCost: (j['best_cost'] as num?)?.toDouble(),
        noCardReason: j['no_card_reason'] as String?,
      );
}
