import 'dart:convert';

import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:swipewise/api/remote_asset_service.dart';
import 'package:swipewise/offers/offer_models.dart';
import 'package:swipewise/offers/offer_providers.dart';
import 'package:swipewise/offers/offer_repository.dart';
import 'package:swipewise/offers/offer_settings.dart';
import 'package:swipewise/providers/auth_provider.dart';

import 'fake_bank.dart';

/// Signed settings: a wrong one changes nothing, an older one is never taken.
void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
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
      {
        'undo': {'from': 5},
      },
      {
        'undo': {'from': 9, 'until': 5},
      },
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
    expect(s[OfferBank.chase].undo, isNull);
    final undo = parse({
      'undo': {'from': 5, 'until': 9},
    })![OfferBank.chase].undo!;
    expect(undo.until.difference(undo.from).inMilliseconds, 4);
  });

  test('a signed undo takes back the syncs of that bank, once', () async {
    final body = signed(
      version(2, {
        'undo': {'from': 5, 'until': 9},
      }),
    );
    final repository = _Repository();
    final c = ProviderContainer(
      overrides: [
        authProvider.overrideWith(_User.new),
        offerRepositoryProvider.overrideWithValue(repository),
        offerSettingsLoaderProvider.overrideWithValue(loader(served: body)),
      ],
    );
    addTearDown(c.dispose);
    c.listen(offerSettingsProvider, (_, _) {});
    final before = c.read(offerGenerationProvider);
    await c.read(offerSettingsProvider.future);
    // The saved lists are shown again, which looks once more for an undo.
    expect(c.read(offerGenerationProvider), before + 1);
    await c.read(offerSettingsProvider.future);
    expect(c.read(offerGenerationProvider), before + 1);
    expect(repository.undone, ['chase 5 9', 'chase 5 9']);
  });

  test('an undo leaves a sync that is running alone', () async {
    final body = signed(
      version(2, {
        'undo': {'from': 5, 'until': 9},
      }),
    );
    final repository = _Repository();
    final c = ProviderContainer(
      overrides: [
        authProvider.overrideWith(_User.new),
        offerRepositoryProvider.overrideWithValue(repository),
        offerSettingsLoaderProvider.overrideWithValue(loader(served: body)),
        offerSyncProvider.overrideWith(_Running.new),
      ],
    );
    addTearDown(c.dispose);
    c
      ..listen(offerSyncProvider, (_, _) {})
      ..listen(offerSettingsProvider, (_, _) {});
    await c.read(offerSettingsProvider.future);
    expect(repository.undone, isEmpty);
  });
}

class _Running extends OfferSync {
  @override
  OfferSyncState? build() => OfferSyncState(OfferLogin.first(OfferBank.chase));
}

class _User extends AuthNotifier {
  @override
  AuthState build() => AuthState(isLoggedIn: true, userId: 'u1');
}

class _Repository extends OfferRepository {
  final undone = <String>[];
  @override
  Future<bool> undoSyncs(
    String userId,
    OfferBank bank, {
    required DateTime from,
    required DateTime until,
  }) async {
    undone.add(
      '${bank.id} ${from.millisecondsSinceEpoch} '
      '${until.millisecondsSinceEpoch}',
    );
    return undone.length == 1;
  }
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
