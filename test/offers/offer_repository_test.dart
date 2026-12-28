import 'dart:convert';

import 'package:flutter_test/flutter_test.dart';
import 'package:sqflite_common_ffi/sqflite_ffi.dart';
import 'package:swipewise/api/database_helper.dart';
import 'package:swipewise/offers/offer_models.dart';
import 'package:swipewise/offers/offer_repository.dart';
import 'package:swipewise/sync/wallet_snapshot.dart';

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  sqfliteFfiInit();

  const me = 'uid-owner';
  final chase = OfferLogin.first(OfferBank.chase);
  final usBank = OfferLogin.first(OfferBank.usBank);
  final now = DateTime.utc(2027, 1, 10);
  final repo = OfferRepository();
  final backup = WalletBackupRepository();

  BankOffer offer(
    String id, {
    OfferBank bank = OfferBank.chase,
    DateTime? ends,
    String terms = 'Offer valid in-store only.',
  }) => BankOffer(
    bank: bank,
    id: id,
    store: 'Store $id',
    isPercent: true,
    value: 10,
    maxBack: 5,
    endsAt: ends ?? DateTime.utc(2027, 2, 1, 4, 59, 59),
    endsOn: '2027-01-31',
    channel: OfferChannel.inStore,
    terms: terms,
  );

  Future<void> save(
    String card,
    Map<String, OfferState> states, {
    OfferLogin? login,
    bool complete = true,
  }) => repo.saveOffers(me, login ?? chase, card, [
    for (final MapEntry(:key, :value) in states.entries)
      (offer: offer(key, bank: (login ?? chase).bank), state: value),
  ], complete: complete);

  Future<Map<String, List<String>>> seen() async => {
    for (final o in await repo.offers(me, now: now))
      o.offer.id: [
        for (final c in o.cards)
          '${c.status.bankCardId}:${c.status.state.name}',
      ],
  };

  Future<void> connect([OfferLogin? login]) async {
    await repo.profileFor(me, login ?? chase);
    await repo.finish(
      me,
      login ?? chase,
      OfferSyncOutcome.done,
      readAll: true,
      now: now,
    );
  }

  setUp(() async {
    DatabaseHelper.setTestDatabaseFactory(
      () => databaseFactoryFfi.openDatabase(
        inMemoryDatabasePath,
        options: OpenDatabaseOptions(
          version: 1,
          onConfigure: (db) => db.execute('PRAGMA foreign_keys = ON'),
          onCreate: (db, _) => DatabaseHelper.bootstrapSchema(db),
        ),
      ),
    );
    final db = await DatabaseHelper().database;
    await db.insert('users', {'id': me, 'identifier': 'Owner'});
  });

  tearDown(() async {
    await (await DatabaseHelper().database).close();
    DatabaseHelper.setTestDatabaseFactory(null);
  });

  test('one offer on two cards is one offer with two statuses', () async {
    await save('a', {'1': OfferState.added});
    await save('b', {'1': OfferState.available});
    expect(await seen(), {
      '1': ['a:added', 'b:available'],
    });
  });

  test(
    'only a complete read removes offers, and only from that card',
    () async {
      await save('a', {'1': OfferState.added, '2': OfferState.added});
      await save('b', {'2': OfferState.added});
      await save('a', {'1': OfferState.added}, complete: false);
      expect((await seen()).keys, {'1', '2'});
      await save('a', {'1': OfferState.added});
      expect(await seen(), {
        '1': ['a:added'],
        '2': ['b:added'],
      });
      await save('b', {});
      expect((await seen()).keys, {'1'});
      final db = await DatabaseHelper().database;
      expect(await db.query('bank_offers'), hasLength(1), reason: 'no orphans');
    },
  );

  test('ended offers are not shown', () async {
    await repo.saveOffers(me, chase, 'a', [
      (
        offer: offer('old', ends: DateTime.utc(2027, 1, 9)),
        state: OfferState.added,
      ),
      (offer: offer('new'), state: OfferState.added),
    ], complete: true);
    expect((await seen()).keys, {'new'});
  });

  test('used stays used while the list still says added', () async {
    await save('a', {'1': OfferState.added});
    await repo.saveUse(me, chase, 'a', '1', exhausted: true, count: 1);
    await save('a', {'1': OfferState.added});
    expect(await seen(), {
      '1': ['a:used'],
    });
  });

  test(
    "a partly used offer stays usable, and the bank's word replaces a tap",
    () async {
      await save('a', {'1': OfferState.added});
      final o = (await repo.offers(me, now: now)).single;
      await repo.setUsedByUser(me, o.offer, used: true);
      await save('a', {'1': OfferState.added});
      var after = (await repo.offers(me, now: now)).single;
      expect(after.isUsed, isTrue, reason: 'a sync keeps what the user said');
      await repo.saveUse(me, chase, 'a', '1', exhausted: false, count: 1);
      after = (await repo.offers(me, now: now)).single;
      expect(after.isUsed, isFalse);
      expect(after.usable.single.status.usesCount, 1);
    },
  );

  test('the profile name is kept, random and says nothing', () async {
    final name = await repo.profileFor(me, chase);
    expect(await repo.profileFor(me, chase), name);
    expect(await repo.profileFor(me, usBank), isNot(name));
    expect(name, matches(RegExp(r'^offers_[0-9a-f]{16}$')));
  });

  test(
    'a run that read nothing keeps the last sync time and does not connect',
    () async {
      await repo.profileFor(me, chase);
      await repo.finish(me, chase, OfferSyncOutcome.signInNeeded, now: now);
      var c = (await repo.connections(me)).single;
      expect(c.isConnected, isFalse);
      expect(c.lastSyncedAt, isNull);
      await connect();
      await repo.finish(
        me,
        chase,
        OfferSyncOutcome.offline,
        now: now.add(const Duration(days: 3)),
      );
      c = (await repo.connections(me)).single;
      expect(c.isConnected, isTrue);
      expect(c.lastSyncedAt, now);
      expect(c.lastOutcome, OfferSyncOutcome.offline);
    },
  );

  test('disconnecting one bank leaves the other', () async {
    await connect();
    await connect(usBank);
    await save('a', {'1': OfferState.added});
    await save(kAllBankCards, {'9': OfferState.added}, login: usBank);
    final profile = await repo.profileFor(me, chase);
    expect(await repo.disconnect(me, chase, now: now), profile);
    expect((await seen()).keys, {'9'});
    final c = (await repo.connections(me)).firstWhere((c) => c.login == chase);
    expect(c.isConnected, isFalse);
    expect(c.profile, isNull);
    await connect();
    expect(
      (await repo.connections(me))
          .firstWhere((c) => c.login == chase)
          .isConnected,
      isTrue,
    );
  });

  group('two logins at one bank', () {
    final business = OfferLogin.other(OfferBank.usBank, 'abc');
    Future<void> on(OfferLogin login, String card) =>
        repo.saveBankCards(me, login, [
          OfferBankCard(
            bank: OfferBank.usBank,
            id: '*$card',
            label: card,
            walletCardId: card,
            matchedBy: 'user',
          ),
        ]);
    Future<List<String?>> cardsOf(String id) async => [
      for (final c in (await repo.offers(
        me,
        now: now,
      )).firstWhere((o) => o.offer.id == id).cards)
        c.card?.walletCardId,
    ];

    test('each keeps its own list and cards', () async {
      await connect(usBank);
      await save('*', {
        '1': OfferState.added,
        'both': OfferState.added,
      }, login: usBank);
      await on(usBank, 'altitude');
      await connect(business);
      await save('*', {
        '2': OfferState.added,
        'both': OfferState.added,
      }, login: business);
      await on(business, 'triple');

      expect((await seen()).keys, unorderedEquals(['1', '2', 'both']));
      expect(await cardsOf('1'), ['altitude']);
      expect(await cardsOf('2'), ['triple']);
      expect(await cardsOf('both'), ['altitude', 'triple']);
      final both = (await repo.offers(
        me,
        now: now,
      )).firstWhere((o) => o.offer.id == 'both');
      expect(both.on('triple')!.cards, hasLength(1));
      // One card on each login: it is sure which ones.
      expect(both.eligibleUnclear, isFalse);

      await repo.setUsedByUser(me, both.offer, used: true);
      expect(
        (await repo.offers(
          me,
          now: now,
        )).where((o) => o.isUsed).single.offer.id,
        'both',
      );

      await repo.disconnect(me, business, now: now);
      expect((await seen()).keys, unorderedEquals(['1', 'both']));
    });

    test('a new one gets an id of its own, an unused one is taken', () async {
      expect(await repo.freeLogin(me, OfferBank.usBank), usBank);
      await connect(usBank);
      final other = await repo.freeLogin(me, OfferBank.usBank);
      expect(other, isNot(usBank));
      expect(OfferLogin.byId(other.id)!.bank, OfferBank.usBank);
      expect(await repo.freeLogin(me, OfferBank.chase), chase);
      // Opened and given up: not one more each time.
      await repo.profileFor(me, other);
      expect(await repo.freeLogin(me, OfferBank.usBank), other);
      await connect(other);
      expect(await repo.freeLogin(me, OfferBank.usBank), isNot(other));
      expect(
        await repo.profileFor(me, usBank),
        isNot(await repo.profileFor(me, other)),
      );
    });

    test('a list for cards that are not in the wallet names none', () async {
      await connect(usBank);
      await save('*', {'1': OfferState.added}, login: usBank);
      var o = (await repo.offers(me, now: now)).single;
      expect((o.coversAllCards, o.on('any') != null), (true, true));
      await repo.saveBankCards(me, usBank, [
        const OfferBankCard(
          bank: OfferBank.usBank,
          id: '*altitude',
          label: 'Altitude',
          matchedBy: 'user',
        ),
      ]);
      o = (await repo.offers(me, now: now)).single;
      expect((o.coversAllCards, o.on('altitude')), (false, null));
      // Still a card the bank doesn't name.
      expect(o.eligibleUnclear, isTrue);
    });
  });

  group('going back', () {
    DateTime day(int n) => DateTime.utc(2027, 1, n);
    Future<void> sync(int n, Map<String, OfferState> states) async {
      await repo.profileFor(me, chase);
      await repo.keepCopy(me, chase);
      await save('a', states);
      await repo.finish(
        me,
        chase,
        OfferSyncOutcome.done,
        readAll: true,
        now: day(n),
      );
    }

    Future<bool> undo(int from, int until, [OfferBank? bank]) => repo.undoSyncs(
      me,
      bank ?? OfferBank.chase,
      from: day(from),
      until: day(until),
    );

    test('the last list from before a bad sync comes back', () async {
      await sync(1, {'1': OfferState.added, '2': OfferState.added});
      await sync(8, {'1': OfferState.added, 'wrong': OfferState.added});
      await repo.setUsedByUser(me, offer('1'), used: true);
      await sync(9, {'worse': OfferState.added});
      expect((await seen()).keys, {'worse'});

      expect(await undo(8, 10, OfferBank.usBank), isFalse);
      expect(await undo(10, 12), isFalse);
      expect(await undo(8, 10), isTrue);
      expect((await seen()).keys, unorderedEquals(['1', '2']));
      final c = (await repo.connections(me)).single;
      expect(c.lastSyncedAt, day(1));
      expect(
        (c.isConnected, c.lastOutcome),
        (true, OfferSyncOutcome.unreadable),
      );
      expect(await undo(8, 10), isFalse);
    });

    test('two at the same time go back once', () async {
      await sync(1, {'1': OfferState.added});
      await sync(8, {'wrong': OfferState.added});
      expect(await Future.wait([undo(8, 9), undo(8, 9)]), [true, false]);
      expect((await seen()).keys, {'1'});
      expect((await repo.connections(me)).single.lastSyncedAt, day(1));
    });

    test('what was marked as used stays marked', () async {
      await sync(1, {'1': OfferState.added, '2': OfferState.added});
      await sync(8, {'1': OfferState.added});
      await repo.setUsedByUser(me, offer('1'), used: true);
      await undo(8, 9);
      expect(
        [
          for (final o in await repo.offers(me, now: now))
            if (o.isUsed) o.offer.id,
        ],
        ['1'],
      );
    });

    test('with nothing from before, the wrong list still goes', () async {
      await sync(8, {'wrong': OfferState.added});
      expect(await undo(8, 9), isTrue);
      expect(await seen(), isEmpty);
      expect((await repo.connections(me)).single.lastSyncedAt, isNull);
    });

    test('one copy a day, five in all, none after disconnecting', () async {
      final db = await DatabaseHelper().database;
      Future<int> copies() async => (await db.query('offer_copies')).length;
      await sync(1, {'1': OfferState.added});
      await sync(2, {'1': OfferState.added});
      expect(await copies(), 1);
      await repo.keepCopy(me, chase);
      await repo.keepCopy(me, chase);
      expect(await copies(), 2);
      for (var n = 3; n < 12; n++) {
        await sync(n, {'1': OfferState.added});
      }
      expect(await copies(), 5);
      await repo.disconnect(me, chase, now: now);
      expect(await copies(), 0);
    });
  });

  test('a guest who signs in keeps the offers', () async {
    await connect();
    await repo.saveBankCards(me, chase, [
      const OfferBankCard(bank: OfferBank.chase, id: 'a', label: 'Freedom'),
    ]);
    await save('a', {'1': OfferState.added});
    await DatabaseHelper().reassignUserId(from: me, to: 'uid-2');
    expect(await repo.offers(me, now: now), isEmpty);
    final mine = (await repo.offers('uid-2', now: now)).single;
    expect(mine.cards.single.card!.label, 'Freedom');
    expect((await repo.connections('uid-2')).single.isConnected, isTrue);
  });

  group('backup', () {
    Future<WalletSnapshot> captured() async => WalletSnapshot.fromJson(
      jsonDecode(jsonEncode((await backup.capture(me)).toJson()))
          as Map<String, Object?>,
    );

    test(
      'carries offers, never the sign-in, terms or what was spent',
      () async {
        await connect();
        final profile = await repo.profileFor(me, chase);
        await save('a', {'1': OfferState.added});
        await repo.saveUse(
          me,
          chase,
          'a',
          '1',
          exhausted: true,
          count: 1,
          lastOn: '2027-01-08',
          lastAmount: 41.37,
        );
        final json = jsonEncode((await backup.capture(me)).toJson());
        expect(json, contains('Store 1'));
        expect(json, contains('"state":"used"'));
        for (final secret in [
          profile,
          'Offer valid in-store',
          '2027-01-08',
          '41.37',
          'uses_count',
        ]) {
          expect(json, isNot(contains(secret)), reason: secret);
        }
      },
    );

    test('a restored phone has the offers and needs a sign-in', () async {
      await connect();
      await save('a', {'1': OfferState.added});
      final snapshot = await captured();
      await DatabaseHelper().wipeAccount();
      final db = await DatabaseHelper().database;
      await db.insert('users', {'id': me, 'identifier': 'Owner'});
      await backup.apply(snapshot, userId: me);
      final o = (await repo.offers(me, now: now)).single;
      expect(o.offer.terms, isNull);
      expect(o.usable, hasLength(1));
      expect((await repo.connections(me)).single.needsSignIn, isTrue);
    });

    test("restoring keeps this phone's own sign-in", () async {
      await connect();
      final snapshot = await captured();
      final profile = await repo.profileFor(me, chase);
      await backup.apply(snapshot, userId: me);
      expect((await repo.connections(me)).single.profile, profile);
    });

    test('restoring a disconnected bank lets go of its sign-in', () async {
      await connect();
      await repo.disconnect(me, chase, now: now);
      final snapshot = await captured();
      await repo.profileFor(me, chase);
      await backup.apply(snapshot, userId: me);
      final c = (await repo.connections(me)).single;
      expect((c.profile, c.disconnectedAt == null), (null, false));
      expect(await repo.profilesInUse(), isEmpty);
    });

    test('an old backup without offers leaves them alone', () async {
      await connect();
      await save('a', {'1': OfferState.added});
      final old = (await captured()).toJson()..remove('bankOffers');
      await backup.apply(WalletSnapshot.fromJson(old), userId: me);
      expect((await seen()).keys, {'1'});
    });

    test(
      "a phone without offers keeps the other phone's in the backup",
      () async {
        await connect();
        await save('a', {'1': OfferState.added});
        final other = await captured();
        await DatabaseHelper().wipeAccount();
        final db = await DatabaseHelper().database;
        await db.insert('users', {'id': me, 'identifier': 'Owner'});

        final merged = (await captured()).keepingOffersOf(other);
        expect(merged.offers!['bank_offers'], hasLength(1));
        expect(merged.offers!['offer_connections'], hasLength(1));

        // Only opening the sign-in page is not an opinion about the bank.
        await repo.profileFor(me, chase);
        expect(
          (await captured()).keepingOffersOf(other).offers!['bank_offers'],
          hasLength(1),
        );
        // Disconnecting is.
        await repo.disconnect(me, chase, now: now);
        expect(
          (await captured()).keepingOffersOf(other).offers!['bank_offers'],
          isEmpty,
        );
      },
    );

    test('2,000 offers stay well under the server limit of 2 MiB', () async {
      await connect();
      await save('0123456789abcdef', {
        for (var i = 0; i < 2000; i++)
          'offer-id-0123456789-$i': OfferState.added,
      });
      final json = jsonEncode((await backup.capture(me)).toJson());
      expect(utf8.encode(json).length, lessThan(1024 * 1024 + 512 * 1024));
      printOnFailure('${utf8.encode(json).length}');
    });
  });
}
