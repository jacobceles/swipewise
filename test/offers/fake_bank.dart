import 'dart:async';
import 'dart:convert';

import 'package:flutter/services.dart';
import 'package:swipewise/offers/offer_bank_view.dart';
import 'package:swipewise/offers/offer_models.dart';

/// A bank's page and script, as `OfferRun` sees them. Keeps offers like the
/// bank does: a press may or may not stick, and only `list` tells.
class FakeBank implements OfferBankView {
  FakeBank(this.bank, this.offers);

  final OfferBank bank;

  /// Card label → offer id → added.
  final Map<String, Map<String, bool>> offers;

  /// Offers that never stick.
  final stubborn = <String>{};

  /// Offers that stick, but that the list shows only at its third reading.
  final slow = <String>{};
  final _readings = <String, int>{};

  /// Card label → what its wallet lists as used.
  final used = <String, List<Map<String, Object?>>>{};

  bool signedIn = true;

  /// Chase's sign-in form over the dashboard, at the dashboard's address.
  bool signInOnTop = false;
  bool online = true;
  bool loads = true;

  /// Called before an op is answered. Return true to leave it unanswered.
  bool Function(String op, Map<String, Object?> args)? onAsk;

  final asked = <String>[];
  final groups = <int>[];
  Rect? placed;
  bool isAwake = false;
  bool closed = false;
  String? profile;
  int reloads = 0;

  final _events = StreamController<BankPageEvent>.broadcast(sync: true);

  @override
  Stream<BankPageEvent> get events => _events.stream;

  String get _host =>
      bank == OfferBank.chase ? 'secure.chase.com' : 'onlinebanking.usbank.com';

  void move(String place) =>
      _events.add(BankPageMoved(_host, place, loaded: true));

  /// What the script says by itself.
  void say(String json) => _events.add(BankPageMessage(json));

  /// The element names the app answered the script's `hello` with.
  Object? toldIds;

  void gone() => _events.add(const BankPageGone());

  void _load() => scheduleMicrotask(() {
    if (closed) return;
    if (!online || !loads) {
      _events.add(const BankPageFailed());
    } else if (!signedIn && signInOnTop) {
      move('/web/auth/dashboard#/dashboard/overview');
      _events.add(const BankPageMessage('{"signin":true}'));
    } else if (!signedIn) {
      move(
        bank == OfferBank.chase
            ? '/web/auth/dashboard#/logon/logon/chaseOnline'
            : '/auth/login/#',
      );
    } else if (bank == OfferBank.chase) {
      _atOffers('/web/auth/dashboard#/dashboard/overview');
    } else {
      move('/digital/servicing/customer-dashboard#');
    }
  });

  void _atOffers(String place) {
    move(place);
    _events.add(const BankPageMessage('{"ready":true}'));
  }

  void signIn() {
    signedIn = true;
    _load();
  }

  void signOut() {
    signedIn = false;
    _load();
  }

  /// Signing in without a new page: the script is still there and says nothing
  /// by itself.
  void signInOnSamePage() {
    signedIn = true;
    if (signInOnTop) {
      _events.add(const BankPageMessage('{"here":true}'));
      return;
    }
    move('/web/auth/dashboard#/dashboard/overview');
  }

  @override
  Future<bool> supported() async => true;
  @override
  Future<bool> isSigned(String payload, String signature) async =>
      signature == 'good';
  @override
  Future<void> open(OfferBank bank, String profile) async {
    this.profile = profile;
    _load();
  }

  @override
  Future<void> load(String path) async => scheduleMicrotask(() {
    if (signedIn) _atOffers('$path#');
  });
  @override
  Future<void> reload() async {
    reloads++;
    _load();
  }

  @override
  Future<void> place(Rect? at) async => placed = at;
  @override
  Future<void> awake(bool on) async => isAwake = on;

  /// What the notification says while the sync may go on without the app.
  OfferSyncNote? working;

  /// Whether Android lets it.
  bool letsWork = true;

  @override
  Future<void> work(OfferSyncNote note) async => working = note;
  @override
  Future<void> rest() async => working = null;
  @override
  Future<bool> isWorking() async => letsWork && working != null;
  @override
  Future<bool> back() async => false;
  @override
  Future<void> close() async {
    closed = true;
    working = null;
  }

  @override
  Future<bool> send(String json) async {
    final c = jsonDecode(json) as Map<String, Object?>;
    final op = c['op'] as String;
    if (op == 'hello') {
      toldIds = c['ids'];
      scheduleMicrotask(
        () => _events.add(
          BankPageMessage(
            signInOnTop && !signedIn ? '{"signin":true}' : '{"here":true}',
          ),
        ),
      );
      return true;
    }
    asked.add(op);
    if (!signedIn || (onAsk?.call(op, c) ?? false)) return true;
    final reply = _answer(op, c);
    scheduleMicrotask(
      () => _events.add(BankPageMessage(jsonEncode({'n': c['n'], ...reply}))),
    );
    return true;
  }

  Map<String, Object?> _answer(String op, Map<String, Object?> c) {
    final labels = offers.keys.toList();
    if (!online) return {'error': 'trouble'};
    switch (op) {
      case 'cards':
        return {
          'cards': [
            for (final (i, l) in labels.indexed)
              {
                'key': i,
                'label': l,
                if (l.isNotEmpty)
                  'last4': RegExp(r'(\d{4})\)$').firstMatch(l)?.group(1),
              },
          ],
        };
      case 'list':
        if (c['fresh'] == true &&
            (labels.length == 1 || bank == OfferBank.usBank)) {
          return {'reload': true};
        }
        final label = labels[c['key'] as int];
        return {
          'card': bank == OfferBank.usBank ? '*' : 'hash-$label',
          'complete': true,
          'offers': [
            for (final MapEntry(:key, :value) in offers[label]!.entries)
              {
                'id': key,
                'store': 'Store $key',
                'added': value && !_lags(key),
                'kind': 'percent',
                'amount': 10,
                'max': 5,
                'ends': '2099-01-01T04:59:59Z',
              },
          ],
        };
      case 'add':
        final ids = (c['offers'] as List).cast<String>();
        groups.add(ids.length);
        final card = _shown ?? labels.last;
        for (final id in ids) {
          if (!stubborn.contains(id)) offers[card]![id] = true;
        }
        return bank == OfferBank.usBank
            ? {
                'added': [
                  for (final id in ids)
                    if (!stubborn.contains(id)) id,
                ],
              }
            : {'pressed': ids.length};
      case 'used':
        return {'used': used[labels[c['key'] as int]] ?? const []};
    }
    return {'error': 'script'};
  }

  bool _lags(String id) =>
      slow.contains(id) && (_readings[id] = (_readings[id] ?? 0) + 1) < 3;

  String? _shown;
  void show(String label) => _shown = label;
}
