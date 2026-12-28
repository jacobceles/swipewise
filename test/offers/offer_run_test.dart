import 'package:flutter_test/flutter_test.dart';
import 'package:sqflite_common_ffi/sqflite_ffi.dart';
import 'package:swipewise/api/database_helper.dart';
import 'package:swipewise/offers/offer_models.dart';
import 'package:swipewise/offers/offer_repository.dart';
import 'package:swipewise/offers/offer_run.dart';
import 'package:swipewise/offers/offer_settings.dart';

import 'fake_bank.dart';

const _flex = 'Freedom Flex (...1234)';
const _sapphire = 'Sapphire Preferred (...5678)';
const _me = 'uid-owner';

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  sqfliteFfiInit();
  final repo = OfferRepository();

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
    await db.insert('users', {'id': _me, 'identifier': 'Owner'});
  });
  tearDown(() async {
    await (await DatabaseHelper().database).close();
    DatabaseHelper.setTestDatabaseFactory(null);
  });

  Map<String, bool> many(int n, {bool added = false, String prefix = 'o'}) => {
    for (var i = 0; i < n; i++) '$prefix$i': added,
  };

  FakeBank chase(Map<String, Map<String, bool>> offers) {
    final bank = FakeBank(OfferBank.chase, offers);
    // The page shows the card whose list was asked for last.
    bank.onAsk = (op, c) {
      if (op == 'list') bank.show(offers.keys.elementAt(c['key'] as int));
      return false;
    };
    return bank;
  }

  OfferRun runOf(
    FakeBank bank, {
    List<WalletCard> wallet = const [
      (id: 'w1', name: 'Freedom Flex', lastFour: '1234'),
      (id: 'w2', name: 'Sapphire Preferred', lastFour: '5678'),
    ],
    OfferBankSettings? settings,
    void Function(OfferRun)? onChange,
  }) {
    late final OfferRun run;
    return run = OfferRun(
      view: bank,
      repository: repo,
      userId: _me,
      bank: bank.bank,
      settings: settings ?? OfferSettings.bundled[bank.bank],
      walletCards: wallet,
      isOnline: () async => bank.online,
      onChange: () => onChange?.call(run),
      beat: Duration.zero,
    );
  }

  Future<OfferConnection> connection() async =>
      (await repo.connections(_me)).single;

  test('adds every offer on every card, the first one alone', () async {
    final bank = chase({_flex: many(25), _sapphire: many(3, prefix: 's')});
    final adding = <bool>{};
    final run = runOf(bank, onChange: (r) => adding.add(r.isAdding));
    final r = await run.run();
    expect(r.outcome, OfferSyncOutcome.done);
    expect((r.ready, r.cards, r.added, r.total), (28, 2, 28, 28));
    // Leaving the result page is not leaving in the middle.
    expect((adding.contains(true), run.isAdding), (true, false));
    expect(bank.groups, [1, 10, 10, 4, 3]);
    expect(bank.closed, isTrue);
    expect(run.cards.map((c) => c.walletCardId), ['w1', 'w2']);
    final c = await connection();
    expect((c.isConnected, c.lastOutcome), (true, OfferSyncOutcome.done));
    expect(c.lastSyncedAt, isNotNull);
  });

  test('says when they were already there, and when nothing is new', () async {
    final offers = {_flex: many(4, added: true)};
    var r = await runOf(chase(offers)).run();
    expect((r.outcome, r.total, r.ready), (OfferSyncOutcome.done, 0, 4));
    r = await runOf(chase(offers)).run();
    expect(r.outcome, OfferSyncOutcome.nothingNew);
  });

  test('no offers, and no cards', () async {
    var r = await runOf(chase({_flex: {}})).run();
    expect(r.outcome, OfferSyncOutcome.noOffers);
    r = await runOf(chase({})).run();
    expect(r.outcome, OfferSyncOutcome.noEligibleCards);
  });

  test('an offer that never sticks is tried twice, then left', () async {
    final bank = chase({_flex: many(12)})..stubborn.add('o5');
    final r = await runOf(bank).run();
    expect(r.outcome, OfferSyncOutcome.someFailed);
    expect((r.added, r.total), (11, 12));
    expect(r.failed.map((o) => o.id), ['o5']);
    expect(bank.groups, [1, 10, 2]);
    final o = (await repo.offers(_me)).firstWhere((o) => o.offer.id == 'o5');
    expect(o.cards.single.status.state, OfferState.failed);
  });

  test('stays at one offer until one works', () async {
    final bank = chase({_flex: many(12)})..stubborn.add('o0');
    await runOf(bank).run();
    expect(bank.groups, [1, 1, 1, 10]);
  });

  test('three failures in a row stop the run', () async {
    final bank = chase({_flex: many(12)})..stubborn.addAll(many(12).keys);
    final r = await runOf(bank).run();
    expect(r.outcome, OfferSyncOutcome.repeatedErrors);
    expect(bank.groups, [1, 1, 1]);
    expect((r.added, r.total), (0, 12));
  });

  test('Stop finishes the group under way and keeps it', () async {
    final bank = chase({_flex: many(30)});
    final r = await runOf(
      bank,
      onChange: (run) {
        if (run.added >= 11 && !run.stopping) run.stop();
      },
    ).run();
    expect(r.outcome, OfferSyncOutcome.stopped);
    expect((r.added, r.total), (11, 30));
    expect((await connection()).addedCount, 11);
  });

  test('a killed app leaves "didn\'t finish" with the count', () async {
    final bank = chase({_flex: many(30)});
    final run = runOf(bank);
    OfferConnection? during;
    bank.onAsk = (op, c) {
      if (op == 'list') bank.show(_flex);
      if (bank.groups.length == 2 && op == 'add') {
        connection().then((c) => during = c);
      }
      return false;
    };
    await run.run();
    expect(during!.lastOutcome, OfferSyncOutcome.interrupted);
    expect((during!.addedCount, during!.totalCount), (11, 30));
  });

  test('leaving the app holds the run, and it goes on after', () async {
    final bank = chase({_flex: many(30)});
    late final OfferRun run;
    int? asked;
    var left = false;
    run = runOf(
      bank,
      onChange: (r) {
        if (r.added == 11 && !left) {
          left = true;
          r.pause();
          Future<void>.delayed(const Duration(milliseconds: 30), () {
            asked = bank.asked.length;
          });
          Future<void>.delayed(const Duration(milliseconds: 60), () {
            expect(bank.asked.length, asked, reason: 'nothing while away');
            r.resume();
          });
        }
      },
    );
    final r = await run.run();
    expect(asked, isPositive);
    expect((r.outcome, r.added), (OfferSyncOutcome.done, 30));
  });

  test('offline waits, says so and goes on', () async {
    final bank = chase({_flex: many(5)});
    var sawOffline = false;
    final r = await runOf(
      bank,
      onChange: (run) {
        if (run.added == 1 && !sawOffline) bank.online = false;
        if (run.offline) {
          sawOffline = true;
          Future<void>.delayed(
            const Duration(milliseconds: 20),
            () => bank.online = true,
          );
        }
      },
    ).run();
    expect(sawOffline, isTrue);
    expect((r.outcome, r.added), (OfferSyncOutcome.done, 5));
  });

  test('offline from the start', () async {
    final bank = chase({_flex: many(2)})..online = false;
    final r = await runOf(
      bank,
      onChange: (run) {
        if (run.offline) bank.online = true;
      },
    ).run();
    expect(r.outcome, OfferSyncOutcome.done);
  });

  // 25 offers: one, ten, ten and four, each checked on a page loaded again.
  const usualReloads = 4;
  for (final (where, onTop) in [
    ('on its own page', false),
    ('over the dashboard', true),
  ]) {
    test(
      'the bank page comes to the front to sign in, also midway, $where',
      () async {
        final bank = chase({_flex: many(25)})
          ..signedIn = false
          ..signInOnTop = onTop;
        final steps = <OfferStep>[];
        var signedOut = false;
        final r = await runOf(
          bank,
          onChange: (run) {
            if (steps.isEmpty || steps.last != run.step) steps.add(run.step);
            if (run.step == OfferStep.signIn && !bank.signedIn) {
              Future<void>.delayed(Duration.zero, bank.signIn);
            }
            if (run.added == 11 && !signedOut) {
              signedOut = true;
              bank.signOut();
            }
          },
        ).run();
        expect(steps, [
          OfferStep.opening,
          OfferStep.signIn,
          OfferStep.reading,
          OfferStep.adding,
          OfferStep.signIn,
          OfferStep.adding,
        ]);
        expect((r.outcome, r.added), (OfferSyncOutcome.done, 25));
        expect(bank.reloads, usualReloads + 1);
      },
    );

    test('signed in again without a new page, $where', () async {
      final bank = chase({_flex: many(25)})..signInOnTop = onTop;
      var signedOut = false;
      final r = await runOf(
        bank,
        onChange: (run) {
          if (run.step == OfferStep.signIn && !bank.signedIn) {
            Future<void>.delayed(Duration.zero, bank.signInOnSamePage);
          }
          if (run.added == 11 && !signedOut) {
            signedOut = true;
            bank.signOut();
          }
        },
      ).run();
      expect((r.outcome, r.added), (OfferSyncOutcome.done, 25));
      // The check that the sign-in cut short, once more. Not after waiting for
      // an answer and loading the page again.
      expect(bank.reloads, usualReloads + 1);
    });
  }

  test('a code the bank asks for after the password stays in front', () async {
    final bank = chase({_flex: many(3)})
      ..signedIn = false
      ..signInOnTop = true;
    final steps = <OfferStep>[];
    var asked = false;
    final r = await runOf(
      bank,
      onChange: (run) {
        if (steps.isEmpty || steps.last != run.step) steps.add(run.step);
        if (run.step != OfferStep.signIn || asked) return;
        asked = true;
        // The form is gone, but the bank's next question is on another page.
        Future<void>(() async {
          bank.move('/web/auth/dashboard#/logon/challenge');
          bank.say('{"here":true}');
          await Future<void>.delayed(const Duration(milliseconds: 30));
          expect(run.step, OfferStep.signIn);
          expect((bank.asked.length, bank.reloads), (0, 0));
          bank.signInOnSamePage();
          bank.move('/web/auth/dashboard#/dashboard/overview');
        });
      },
    ).run();
    expect(steps, [
      OfferStep.opening,
      OfferStep.signIn,
      OfferStep.reading,
      OfferStep.adding,
    ]);
    expect((r.outcome, r.added), (OfferSyncOutcome.done, 3));
  });

  test("the script gets the page's names before it looks around", () async {
    final bank = chase({_flex: many(1)});
    final ids = {
      ...OfferSettings.bundled[OfferBank.chase].ids,
      'signIn': 'renamed',
    };
    final run = runOf(
      bank,
      settings: OfferBankSettings(group: 10, ids: ids),
    ).run();
    while (bank.profile == null) {
      await Future<void>.delayed(Duration.zero);
    }
    bank.toldIds = null;
    bank.say('{"hello":true}');
    expect(bank.toldIds, ids);
    await run;
  });

  test('a card without offers is not asked about', () async {
    final r = await runOf(
      chase({'Freedom (...4821)': {}}),
      wallet: const [(id: 'w1', name: 'Freedom Unlimited', lastFour: null)],
      onChange: (run) => expect(run.step, isNot(OfferStep.matching)),
    ).run();
    expect(r.outcome, OfferSyncOutcome.noOffers);
  });

  test('closing the sign-in changes nothing', () async {
    final bank = chase({_flex: many(2)})..signedIn = false;
    final r = await runOf(
      bank,
      onChange: (run) {
        if (run.step == OfferStep.signIn) run.stop();
      },
    ).run();
    expect(r.outcome, OfferSyncOutcome.signInNeeded);
    expect((await connection()).isConnected, isFalse);
  });

  test("a page that can't be read keeps the saved offers", () async {
    final offers = {_flex: many(3, added: true)};
    await runOf(chase(offers)).run();
    final bank = chase(offers);
    bank.onAsk = (op, _) => op == 'list'; // never answers
    final r = await runOf(bank).run();
    expect(r.outcome, OfferSyncOutcome.unreadable);
    expect(await repo.offers(_me), hasLength(3));
    expect((await connection()).isConnected, isTrue);
  });

  test("a page that doesn't load ends the run", () async {
    final r = await runOf(chase({_flex: {}})..loads = false).run();
    expect(r.outcome, OfferSyncOutcome.unreadable);
  });

  test('Android taking the page away is an interruption', () async {
    final bank = chase({_flex: many(30)});
    final r = await runOf(
      bank,
      onChange: (run) {
        if (run.added == 11) bank.gone();
      },
    ).run();
    expect((r.outcome, r.added), (OfferSyncOutcome.interrupted, 11));
  });

  test('with adding switched off, offers are only read', () async {
    final bank = chase({_flex: many(3)});
    final r = await runOf(
      bank,
      settings: OfferBankSettings(
        add: false,
        group: 10,
        ids: OfferSettings.bundled[OfferBank.chase].ids,
      ),
    ).run();
    expect(bank.groups, isEmpty);
    expect((r.outcome, r.ready), (OfferSyncOutcome.done, 0));
    expect(await repo.offers(_me), hasLength(3));
  });

  test('used offers come from the wallet and stay in the list', () async {
    await runOf(chase({_flex: many(2, added: true)})).run();
    final bank = chase({
      _flex: {'o1': true},
    });
    bank.used[_flex] = [
      {
        'id': 'o0',
        'exhausted': true,
        'uses': [
          {'redemptionTimestamp': '2027-01-04T10:00:00Z', 'rewardAmount': 4.1},
          {'redemptionTimestamp': '2027-01-08T10:00:00Z', 'rewardAmount': 5},
        ],
      },
    ];
    await runOf(bank).run();
    final used = (await repo.offers(_me)).firstWhere((o) => o.isUsed);
    expect(used.offer.id, 'o0');
    final s = used.cards.single.status;
    expect(
      (s.usesCount, s.lastUsedOn, s.lastUsedAmount),
      (2, '2027-01-08', 4.1),
    );
  });

  test(
    'U.S. Bank: one list, one offer at a time, checked at the end',
    () async {
      final bank = FakeBank(OfferBank.usBank, {'': many(4)})
        ..stubborn.add('o2');
      final r = await runOf(bank).run();
      expect(
        (r.outcome, r.added, r.total),
        (OfferSyncOutcome.someFailed, 3, 4),
      );
      expect(bank.groups, [1, 1, 1, 1, 1]);
      expect(bank.reloads, 1);
      final o = (await repo.offers(_me)).firstWhere((o) => o.offer.id == 'o0');
      expect(o.coversAllCards, isTrue);
    },
  );

  group('matching', () {
    OfferBankCard card(String id, String label, String four) => OfferBankCard(
      bank: OfferBank.chase,
      id: id,
      label: label,
      lastFour: four,
    );
    Map<String, String?> match(
      List<OfferBankCard> found,
      List<WalletCard> wallet, [
      Map<String, OfferBankCard> known = const {},
    ]) => {
      for (final c in OfferRun.matchCards(found, known, wallet))
        c.id: c.matchedBy == null ? '?' : c.walletCardId,
    };

    test('by the last four digits, else by the same name', () {
      expect(
        match(
          [
            card('a', 'Freedom Flex', '1234'),
            card('b', 'Sapphire Preferred', '5678'),
          ],
          [
            (id: 'w1', name: 'My card', lastFour: '1234'),
            (id: 'w2', name: 'Chase Sapphire Preferred® Card', lastFour: null),
          ],
        ),
        {'a': 'w1', 'b': 'w2'},
      );
    });

    test('is not guessed', () {
      expect(
        match(
          [card('a', 'Freedom', '4821')],
          [
            (id: 'w1', name: 'Freedom Unlimited', lastFour: null),
            (id: 'w2', name: 'Freedom Flex', lastFour: null),
          ],
        ),
        {'a': '?'},
      );
      // Same name twice, and other digits.
      expect(
        match(
          [
            card('a', 'Freedom Flex', '1111'),
            card('b', 'Freedom Flex', '2222'),
          ],
          [(id: 'w1', name: 'Freedom Flex', lastFour: null)],
        ),
        {'a': '?', 'b': '?'},
      );
      expect(
        match(
          [card('a', 'Freedom Flex', '1111')],
          [(id: 'w1', name: 'Freedom Flex', lastFour: '9999')],
        ),
        {'a': '?'},
      );
    });

    test("keeps the person's answer while the card exists", () {
      final known = {'a': card('a', 'Freedom', '4821').matched('w2', 'user')};
      final found = [card('a', 'Freedom', '4821')];
      expect(
        match(found, [(id: 'w2', name: 'Freedom Flex', lastFour: null)], known),
        {'a': 'w2'},
      );
      expect(match(found, [(id: 'w9', name: 'Other', lastFour: null)], known), {
        'a': '?',
      });
    });

    test('waits for an answer, then adds', () async {
      final bank = chase({'Freedom (...4821)': many(2)});
      final run = runOf(
        bank,
        wallet: const [
          (id: 'w1', name: 'Freedom Unlimited', lastFour: null),
          (id: 'w2', name: 'Freedom Flex', lastFour: null),
        ],
        onChange: (r) {
          if (r.step == OfferStep.matching && r.questions.isNotEmpty) {
            expect(bank.groups, isEmpty);
            r.answer('w2');
          }
        },
      );
      expect((await run.run()).outcome, OfferSyncOutcome.done);
      final c = (await repo.bankCards(_me, OfferBank.chase)).single;
      expect((c.label, c.walletCardId, c.matchedBy), ('Freedom', 'w2', 'user'));
    });
  });
}
