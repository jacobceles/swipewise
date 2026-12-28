import 'dart:convert';

import '../api/remote_asset_service.dart';
import '../util/logger.dart';
import 'offer_bank_view.dart';
import 'offer_models.dart';

/// How to read one bank's page. The bank can rename a button overnight, so
/// these few names can be corrected from our server, without an app update.
/// Sites, addresses and scripts can't: those are fixed in the app.
class OfferBankSettings {
  const OfferBankSettings({
    this.read = true,
    this.add = true,
    this.minBuild = 0,
    this.path,
    this.undo,
    required this.group,
    required this.ids,
  });

  /// False while a bank's page is broken for us.
  final bool read;
  final bool add;

  /// The app build this bank needs now.
  final int minBuild;

  /// The offers page, for a bank that doesn't open it by itself. The native
  /// side refuses a path outside the bank's offers area.
  final String? path;

  /// The app read the bank's page wrongly between these two times: what was
  /// synced then goes back to the list from before.
  final ({DateTime from, DateTime until})? undo;

  /// How many offers are added before the list is checked again.
  final int group;

  /// `data-testid` names in the bank's page.
  final Map<String, String> ids;
}

/// Settings for every bank: the app's own, or a newer signed set.
class OfferSettings {
  const OfferSettings(this.version, this._banks);

  final int version;
  final Map<OfferBank, OfferBankSettings> _banks;

  OfferBankSettings operator [](OfferBank bank) => _banks[bank]!;

  static const bundled = OfferSettings(1, {
    OfferBank.chase: OfferBankSettings(
      group: 10,
      ids: {
        // An element's id, not a `data-testid`: the frame with the sign-in.
        'signIn': 'logonbox',
        'tile': 'commerce-tile',
        'add': 'commerce-tile-button',
        'trigger': 'account-selector-trigger',
        'sheet': 'account-selector-sheet',
        'option': 'account-option-',
        'wallet': 'l2NavigationOffersWalletLink',
      },
    ),
    OfferBank.usBank: OfferBankSettings(
      path: '/digital/servicing/dominjection/cashback-deals',
      group: 1,
      ids: {'add': 'activate-offer'},
    ),
  });

  static final _id = RegExp(r'^[A-Za-z0-9-]{1,60}$');
  static final _path = RegExp(r'^/[A-Za-z0-9/_-]{1,120}$');

  /// Reads a checked payload. Null when any value is wrong: half a correction
  /// is worse than the settings the app came with.
  static OfferSettings? parse(String payload) {
    try {
      final json = jsonDecode(payload) as Map<String, Object?>;
      final version = json['version'] as int;
      final banks = json['banks'] as Map<String, Object?>;
      return OfferSettings(version, {
        for (final bank in OfferBank.values)
          bank: _bank(bundled[bank], banks[bank.id] as Map<String, Object?>?),
      });
    } catch (e) {
      Log.w('offers', 'settings not understood', e.runtimeType);
      return null;
    }
  }

  static DateTime _time(int ms) =>
      DateTime.fromMillisecondsSinceEpoch(ms, isUtc: true);

  static OfferBankSettings _bank(
    OfferBankSettings base,
    Map<String, Object?>? json,
  ) {
    if (json == null) return base;
    final group = json['group'] as int? ?? base.group;
    final path = json['path'] as String? ?? base.path;
    final ids = (json['ids'] as Map<String, Object?>? ?? const {}).map(
      (k, v) => MapEntry(k, v as String),
    );
    if (group < 1 || group > 10) throw const FormatException('group');
    if (path != null && !_path.hasMatch(path)) {
      throw const FormatException('path');
    }
    if (!ids.values.every(_id.hasMatch)) throw const FormatException('ids');
    final undo = json['undo'] as Map<String, Object?>?;
    final from = undo?['from'] as int?;
    final until = undo?['until'] as int?;
    if (undo != null && (from == null || until == null || from >= until)) {
      throw const FormatException('undo');
    }
    return OfferBankSettings(
      undo: undo == null ? null : (from: _time(from!), until: _time(until!)),
      read: json['read'] as bool? ?? base.read,
      add: json['add'] as bool? ?? base.add,
      minBuild: json['minBuild'] as int? ?? base.minBuild,
      path: path,
      group: group,
      ids: {
        for (final MapEntry(:key, :value) in base.ids.entries)
          key: ids[key] ?? value,
      },
    );
  }
}

/// Loads [OfferSettings]: the newest one with our signature that this phone has
/// seen, else the app's own. An older one is never taken back.
class OfferSettingsLoader {
  OfferSettingsLoader(
    this._view, {
    RemoteAssetService? remote,
    required this.readKept,
    required this.keep,
  }) : _remote = remote ?? RemoteAssetService();

  final OfferBankView _view;
  final RemoteAssetService _remote;
  final Future<String?> Function() readKept;
  final Future<void> Function(String) keep;

  static const _key = 'offers-config';

  /// What this phone has, without asking the server.
  Future<OfferSettings> kept() async =>
      await _checked(await readKept()) ?? OfferSettings.bundled;

  Future<OfferSettings> latest() async {
    final now = await kept();
    final body =
        await _remote
            .fetchIfUpdated(_key, RemoteAssetService.offersConfigUrl())
            .timeout(const Duration(seconds: 5), onTimeout: () => null) ??
        await _remote.readCached(_key);
    final next = await _checked(body);
    if (next == null || next.version <= now.version) return now;
    await keep(body!);
    return next;
  }

  /// `{"payload": "<json>", "signature": "<base64>"}`, signed over the payload
  /// as it is written.
  Future<OfferSettings?> _checked(String? body) async {
    if (body == null || body.length > 20000) return null;
    try {
      final json = jsonDecode(body) as Map<String, Object?>;
      final payload = json['payload'] as String;
      if (!await _view.isSigned(payload, json['signature'] as String)) {
        Log.w('offers', 'settings with a wrong signature ignored');
        return null;
      }
      final settings = OfferSettings.parse(payload);
      return settings == null ||
              settings.version <= OfferSettings.bundled.version
          ? null
          : settings;
    } catch (e) {
      Log.w('offers', 'settings not understood', e.runtimeType);
      return null;
    }
  }
}
