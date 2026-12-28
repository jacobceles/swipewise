import 'dart:convert';

import 'package:flutter_test/flutter_test.dart';
import 'package:swipewise/api/remote_asset_service.dart';
import 'package:swipewise/offers/offer_models.dart';
import 'package:swipewise/offers/offer_settings.dart';

import 'fake_bank.dart';

/// Signed settings: a wrong one changes nothing, an older one is never taken.
void main() {
  String signed(Map<String, Object?> payload, {String signature = 'good'}) =>
      jsonEncode({'payload': jsonEncode(payload), 'signature': signature});
  Map<String, Object?> version(
    int n, [
    Map<String, Object?> chase = const {},
  ]) => {
    'version': n,
    'banks': {'chase': chase},
  };

  late String? kept;
  setUp(() => kept = null);

  OfferSettingsLoader loader({String? served, String? cached}) =>
      OfferSettingsLoader(
        FakeBank(OfferBank.chase, {}),
        remote: _Remote(served, cached),
        readKept: () async => kept,
        keep: (json) async => kept = json,
      );

  test('a newer signed set is used and kept', () async {
    final body = signed(version(2, {'group': 3}));
    final s = await loader(served: body).latest();
    expect((s.version, s[OfferBank.chase].group), (2, 3));
    expect(kept, body);
    // Later, with no network.
    expect((await loader().latest())[OfferBank.chase].group, 3);
  });

  test('one that was downloaded but not kept yet is found again', () async {
    final s = await loader(cached: signed(version(2, {'add': false}))).latest();
    expect(s[OfferBank.chase].add, isFalse);
  });

  test('a wrong signature, an old version or nonsense: as before', () async {
    kept = signed(version(5, {'group': 2}));
    for (final body in [
      signed(version(6, {'group': 9}), signature: 'bad'),
      signed(version(4, {'group': 9})),
      signed(version(6, {'group': 11})),
      'not json',
      '{}',
    ]) {
      final s = await loader(served: body).latest();
      expect((s.version, s[OfferBank.chase].group), (5, 2), reason: body);
    }
  });

  test('never below what the app came with', () async {
    kept = signed(version(1, {'group': 2}));
    expect((await loader().latest())[OfferBank.chase].group, 10);
  });

  test('only names, never code, an address or a bank we do not know', () {
    OfferSettings? parse(Map<String, Object?> chase) =>
        OfferSettings.parse(jsonEncode(version(2, chase)));
    for (final bad in [
      {
        'ids': {'add': 'a"] , script'},
      },
      {
        'ids': {'add': ''},
      },
      {'path': 'https://example.com/'},
      {'path': '/a?b=c'},
      {'group': 0},
      {'read': 'no'},
    ]) {
      expect(parse(bad), isNull, reason: '$bad');
    }
    final s = parse({
      'ids': {'add': 'new-button', 'extra': 'x'},
    })!;
    final ids = s[OfferBank.chase].ids;
    expect(ids['add'], 'new-button');
    expect(ids['tile'], 'commerce-tile');
    expect(ids.containsKey('extra'), isFalse);
    expect(s[OfferBank.usBank].group, 1);
  });
}

class _Remote extends RemoteAssetService {
  _Remote(this.served, this.cached);
  final String? served;
  final String? cached;
  @override
  Future<String?> fetchIfUpdated(String key, String url) async => served;
  @override
  Future<String?> readCached(String key) async => cached;
}
