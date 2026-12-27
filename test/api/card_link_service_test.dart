import 'dart:convert';
import 'dart:io';

import 'package:flutter_test/flutter_test.dart';
import 'package:sqflite_common_ffi/sqflite_ffi.dart';
import 'package:swipewise/api/card_link_service.dart';
import 'package:swipewise/api/card_repository.dart';
import 'package:swipewise/api/catalog_repository.dart';
import 'package:swipewise/api/database_helper.dart';

/// Pins card_links seeding (B2.5): explicit precedence, heuristic name match,
/// no-downgrade of a user_confirmed link, and unmatched → no row.
void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  sqfliteFfiInit();

  late CatalogRepository catalog;

  setUp(() async {
    DatabaseHelper.setTestDatabaseFactory(() async {
      return databaseFactoryFfi.openDatabase(
        inMemoryDatabasePath,
        options: OpenDatabaseOptions(
          version: 1,
          onConfigure: (db) => db.execute('PRAGMA foreign_keys = ON'),
          onCreate: (db, _) => DatabaseHelper.bootstrapSchema(db),
        ),
      );
    });
    catalog = CatalogRepository(DatabaseHelper());
    final db = await DatabaseHelper().database;
    await db.insert('users', {'id': 'u1', 'identifier': 'u1@test'});

    // A two-product synthetic catalog with controlled display names.
    Map<String, Object?> product(String id, String issuer, String name) => {
      'card_product_id': id,
      'issuer': issuer,
      'display_name': name,
      'network': null,
      'annual_fee_usd': null,
      'foreign_tx_fee_pct': 0.0,
      'image_url': null,
      'catalog_version': 't',
      'retired_at': null,
    };
    await catalog.replaceCatalog(
      pointSystems: const [],
      cardProducts: [
        product('chase.freedom-flex', 'Chase', 'Chase Freedom Flex'),
        product('amex.gold', 'Amex', 'American Express Gold Card'),
        product('capitalone.venture', 'Capitalone', 'Venture Rewards'),
        product('capitalone.venture-x', 'Capitalone', 'Venture X Rewards'),
        product(
          'usbank.altitude-go',
          'Usbank',
          'US Bank Altitude Go Visa Signature Card',
        ),
        product(
          'capitalone.discover-it-cash-back',
          'Capitalone',
          'Discover it Cash Back',
        ),
        product(
          'discover.cash-back',
          'Capitalone',
          'Discover it Cash Back Credit Card',
        ),
      ],
      rewardRules: const [],
      exclusions: const [],
    );
  });

  tearDown(() async {
    final db = await DatabaseHelper().database;
    await db.close();
    DatabaseHelper.setTestDatabaseFactory(null);
  });

  Future<void> seedCard(String id, String name, {String? provider}) async {
    final db = await DatabaseHelper().database;
    await db.insert('cards', {
      'id': id,
      'user_id': 'u1',
      'source': 'manual',
      'name': name,
      'provider': provider,
    });
  }

  // Reads card_links.source directly. Replaces the removed
  // CatalogRepository.linkSource (the lookup was inlined into the seeding
  // query in card_link_service); seeding still writes the same source values.
  Future<String?> linkSource(String cardId) async {
    final db = await DatabaseHelper().database;
    final rows = await db.query(
      'card_links',
      columns: ['source'],
      where: 'user_id = ? AND card_id = ?',
      whereArgs: ['u1', cardId],
      limit: 1,
    );
    return rows.isEmpty ? null : rows.first['source'] as String?;
  }

  test('heuristic name match links a recognizable card', () async {
    await seedCard('c1', 'Chase Freedom Flex', provider: 'Chase');
    final res = await CardLinkService().seedLinks('u1');
    expect(res.heuristic, 1);

    final links = await catalog.linkedCards('u1');
    expect(links.single.cardProductId, 'chase.freedom-flex');
    expect(await linkSource('c1'), 'heuristic');
  });

  test(
    'a Discover card links to its own product, whichever bank it syncs from',
    () async {
      await seedCard('c1', 'Discover it Cash Back', provider: 'Discover');
      await seedCard('c2', 'Discover it Cash Back', provider: 'Capital One');
      await seedCard('c3', 'Discover it Card', provider: 'Discover');
      await CardLinkService().seedLinks('u1');

      final links = await catalog.linkedCards('u1');
      expect(links.map((l) => l.cardProductId), [
        'discover.cash-back',
        'discover.cash-back',
        'discover.cash-back',
      ]);
    },
  );

  test('explicit product_identification beats heuristic', () async {
    await seedCard('c1', 'Chase Freedom Flex', provider: 'Chase');
    final db = await DatabaseHelper().database;
    await db.insert('card_overrides', {
      'card_id': 'c1',
      'user_id': 'u1',
      'product_identification': 'amex.gold', // a valid (if odd) slug
    });
    final res = await CardLinkService().seedLinks('u1');
    expect(res.explicit, 1);
    final links = await catalog.linkedCards('u1');
    expect(links.single.cardProductId, 'amex.gold');
    expect(await linkSource('c1'), 'preconfirmed');
  });

  test(
    'stale product_identification (unknown slug) falls back to heuristic',
    () async {
      await seedCard('c1', 'Chase Freedom Flex', provider: 'Chase');
      final db = await DatabaseHelper().database;
      await db.insert('card_overrides', {
        'card_id': 'c1',
        'user_id': 'u1',
        'product_identification': '509', // old numeric seed id, not a slug
      });
      await CardLinkService().seedLinks('u1');
      expect(await linkSource('c1'), 'heuristic');
    },
  );

  test('a user_confirmed link is never downgraded by re-seeding', () async {
    await seedCard('c1', 'Chase Freedom Flex', provider: 'Chase');
    await CardLinkService().confirmLink(
      userId: 'u1',
      cardId: 'c1',
      cardProductId: 'amex.gold',
    );
    await CardLinkService().seedLinks('u1');
    expect(await linkSource('c1'), 'user_confirmed');
    final links = await catalog.linkedCards('u1');
    expect(links.single.cardProductId, 'amex.gold');
  });

  test(
    'issuer match bridges "US Bank" provider to "Usbank" catalog issuer',
    () async {
      // The slug-derived catalog issuer drops the space; the synced provider
      // keeps it. Matching must still restrict to the right issuer.
      await seedCard(
        'c1',
        'US Bank Altitude Go Visa Signature Card',
        provider: 'US Bank',
      );
      final res = await CardLinkService().seedLinks('u1');
      expect(res.heuristic, 1);
      final links = await catalog.linkedCards('u1');
      expect(links.single.cardProductId, 'usbank.altitude-go');
    },
  );

  test('a hand-added card stays the product it was added as', () async {
    await CardRepository(DatabaseHelper()).addManualCard(
      userId: 'u1',
      productId: 'capitalone.venture-x',
      issuer: 'Capitalone',
      name: 'Venture X Rewards',
      network: null,
      imageUrl: null,
    );
    await CardLinkService().seedLinks('u1');
    var links = await catalog.linkedCards('u1');
    expect(links.single.cardProductId, 'capitalone.venture-x');

    // What releases up to 1.0.54 left behind: the wrong link and its name.
    final db = await DatabaseHelper().database;
    await db.update('card_links', {
      'card_product_id': 'capitalone.venture',
      'source': 'heuristic',
    });
    await db.update('cards', {'name': 'Venture Rewards'});
    await CardLinkService().seedLinks('u1');
    links = await catalog.linkedCards('u1');
    expect(links.single.cardProductId, 'capitalone.venture-x');
    expect(links.single.cardName, 'Venture X Rewards');

    // Until the user says it is another card.
    await CardLinkService().confirmLink(
      userId: 'u1',
      cardId: links.single.cardId,
      cardProductId: 'amex.gold',
    );
    await CardLinkService().seedLinks('u1');
    links = await catalog.linkedCards('u1');
    expect(links.single.cardProductId, 'amex.gold');
  });

  test('a hand-added card missing from this catalog keeps its link', () async {
    await seedCard('manual:capitalone.gone', 'Venture Gone Rewards');
    await catalog.upsertLink(
      userId: 'u1',
      cardId: 'manual:capitalone.gone',
      cardProductId: 'capitalone.gone',
      source: 'manual',
    );
    await CardLinkService().seedLinks('u1');
    final links = await catalog.linkedCards('u1');
    expect(links.single.cardProductId, 'capitalone.gone');
  });

  test('a bank card keeps its version when a second one appears', () async {
    final db = await DatabaseHelper().database;
    await seedCard('bank:1', 'American Express Gold Card', provider: 'Amex');
    await CardLinkService().seedLinks('u1');
    await db.update('card_products', {
      'version_note': 'Opened before Nov 18, 2026',
    }, where: "card_product_id = 'amex.gold'");
    await db.insert('card_products', {
      'card_product_id': 'amex.gold-2026',
      'issuer': 'Amex',
      'display_name': 'American Express Gold Card',
      'catalog_version': 't',
      'version_note': 'Opened Nov 18, 2026 or later',
    });
    await CardLinkService().seedLinks('u1');
    final links = await catalog.linkedCards('u1');
    expect(links.single.cardProductId, 'amex.gold');
  });

  test('a hand-added duplicate listing links to the real card', () async {
    await seedCard(
      'manual:capitalone.discover-it-cash-back',
      'Discover it Cash Back',
      provider: 'Capitalone',
    );
    await CardLinkService().seedLinks('u1');
    final links = await catalog.linkedCards('u1');
    expect(links.single.cardProductId, 'discover.cash-back');
  });

  test('a card moves to the version in its own currency, once', () async {
    final db = await DatabaseHelper().database;
    for (final (id, currency, note) in [
      ('amex.green-us', 'USD', null),
      ('amex.green-ca-old', 'CAD', 'Opened before Nov 18, 2026'),
      ('amex.green-ca-new', 'CAD', 'Opened Nov 18, 2026 or later'),
    ]) {
      await db.insert('card_products', {
        'card_product_id': id,
        'issuer': 'Amex',
        'display_name': 'Green Card',
        'catalog_version': 't',
        'country': currency == 'USD' ? 'US' : 'CA',
        'currency': currency,
        'version_note': note,
      });
    }
    await seedCard('bank:1', 'Green Card', provider: 'Amex');
    await db.insert('financial_accounts', {
      'id': 'bank:1',
      'user_id': 'u1',
      'linked_card_id': 'bank:1',
      'raw_json': '{"currency":"CAD"}',
    });
    Future<String> reseed(String from) async {
      await catalog.upsertLink(
        userId: 'u1',
        cardId: 'bank:1',
        cardProductId: from,
        source: 'heuristic',
      );
      await CardLinkService().seedLinks('u1');
      return (await catalog.linkedCards('u1')).single.cardProductId;
    }

    expect(await reseed('amex.green-us'), startsWith('amex.green-ca'));
    // Two versions in the right currency: a name can't tell them apart.
    expect(await reseed('amex.green-ca-old'), 'amex.green-ca-old');
    expect(await reseed('amex.green-ca-new'), 'amex.green-ca-new');
    // Without a currency the link stays, as before.
    await db.update('financial_accounts', {'raw_json': '{}'});
    for (final id in [
      'amex.green-us',
      'amex.green-ca-old',
      'amex.green-ca-new',
    ]) {
      expect(await reseed(id), id);
    }
  });

  group('the real bundled catalog', () {
    late List<Map<String, Object?>> products;

    setUp(() async {
      final data =
          jsonDecode(File('assets/catalog/free.json').readAsStringSync())
              as Map<String, dynamic>;
      products = (data['card_products'] as List).cast<Map<String, Object?>>();
      await catalog.replaceCatalog(
        pointSystems: const [],
        cardProducts: [
          for (final p in products)
            {...p, 'foreign_tx_fee_pct': p['foreign_tx_fee_pct'] ?? -1.0},
        ],
        rewardRules: const [],
        exclusions: const [],
      );
    });

    /// The product each card links to, by card id.
    Future<Map<String, String>> linked() async {
      await CardLinkService().seedLinks('u1');
      return {
        for (final l in await catalog.linkedCards('u1'))
          l.cardId: l.cardProductId,
      };
    }

    test("every product's own name finds it again", () async {
      // Two countries' cards whose names differ only in a dropped word, a
      // symbol or word order: a name can't tell these apart.
      const known = {
        'amex.en-ca-credit-cards-gold-rewards-card',
        'amex.en-ca-credit-cards-green-card',
        'amex.en-ca-credit-cards-hilton-honors-card',
      };
      final nameOf = {
        for (final p in products)
          p['card_product_id'] as String: p['display_name'] as String,
      };
      final issuerOf = {
        for (final p in products)
          p['card_product_id'] as String: p['issuer'] as String,
      };
      // Never matched on purpose: the discover.* card is the real one.
      final ids = nameOf.keys.where(
        (id) => id != 'capitalone.discover-it-cash-back',
      );
      for (final id in ids) {
        await seedCard(id, nameOf[id]!, provider: issuerOf[id]);
      }
      final links = await linked();
      final wrong = [
        for (final id in ids)
          if (!known.contains(id) &&
              (nameOf[links[id]] != nameOf[id] ||
                  issuerOf[links[id]] != issuerOf[id]))
            '$id "${nameOf[id]}" -> ${links[id]}',
      ];
      expect(wrong, isEmpty);
    });

    /// A bank card with its account, as a sync leaves them.
    Future<void> seedBankCard(
      String id,
      String name,
      String provider, {
      String? rawJson,
      List<String?> txCurrencies = const [],
    }) async {
      await seedCard(id, name, provider: provider);
      final db = await DatabaseHelper().database;
      await db.insert('financial_accounts', {
        'id': id,
        'user_id': 'u1',
        'linked_card_id': id,
        'raw_json': rawJson,
      });
      for (final (i, currency) in txCurrencies.indexed) {
        await db.insert('transactions', {
          'id': '$id-$i',
          'user_id': 'u1',
          'card_id': id,
          'currency': currency,
        });
      }
    }

    const caGold = 'amex.en-ca-credit-cards-gold-rewards-card';
    const caGreen = 'amex.en-ca-credit-cards-green-card';
    const caHilton = 'amex.en-ca-credit-cards-hilton-honors-card';
    const usGold = 'amex.us-credit-cards-card-gold-card';
    const usGreen = 'amex.us-credit-cards-card-green';
    const manualGreen = '${CardRepository.manualCardIdPrefix}$usGreen';
    const usHilton = 'amex.us-credit-cards-card-hilton-honors';

    test('an Amex card links to the version in its own currency', () async {
      String nameOf(String id) =>
          products.firstWhere((p) => p['card_product_id'] == id)['display_name']
              as String;
      // By either country's name: a wrong link overwrote the card's own.
      final want = <String, String>{};
      for (final (ca, us) in [
        (caGold, usGold),
        (caGreen, usGreen),
        (caHilton, usHilton),
      ]) {
        for (final name in [nameOf(ca), nameOf(us)]) {
          for (final (currency, id) in [('CAD', ca), ('USD', us)]) {
            want['$currency $name'] = id;
            await seedBankCard(
              '$currency $name',
              name,
              'American Express',
              rawJson: jsonEncode({'accountId': 'x', 'currency': currency}),
            );
          }
        }
      }
      expect(await linked(), want);
      expect(await linked(), want, reason: 'a second sync changes nothing');
    });

    test('a wrong currency never beats a better name', () async {
      final currencyOf = {
        for (final p in products)
          p['card_product_id'] as String: p['currency'] as String,
      };
      final cards = products.where(
        (p) => p['card_product_id'] != 'capitalone.discover-it-cash-back',
      );
      for (final p in cards) {
        final id = p['card_product_id'] as String;
        await seedBankCard(
          id,
          p['display_name'] as String,
          p['issuer'] as String,
          rawJson: jsonEncode({
            'currency': currencyOf[id] == 'USD' ? 'CAD' : 'USD',
          }),
        );
      }
      final nameOf = {
        for (final p in products)
          p['card_product_id'] as String: p['display_name'] as String,
      };
      final links = await linked();
      final wrong = {
        for (final p in cards)
          if (nameOf[links[p['card_product_id']]] != p['display_name'])
            p['card_product_id'],
      };
      // Sold in both countries under names that differ only in a dropped word,
      // a symbol or word order, so the currency decides.
      expect(wrong, hasLength(lessThan(10)));
      expect(wrong, containsAll([caGold, usGold, caHilton, usHilton]));
    });

    test('a wrong Green Card link heals, a chosen one stays', () async {
      const cad = '{"currency":"CAD"}';
      const name = 'American Express Green Card';
      for (final id in ['wrong', 'confirmed', 'picked', manualGreen]) {
        await seedBankCard(id, name, 'American Express', rawJson: cad);
        await catalog.upsertLink(
          userId: 'u1',
          cardId: id,
          cardProductId: usGreen,
          source: id == 'confirmed' ? 'user_confirmed' : 'heuristic',
        );
      }
      final db = await DatabaseHelper().database;
      await db.insert('card_overrides', {
        'card_id': 'picked',
        'user_id': 'u1',
        'product_identification': usGreen,
      });
      expect(await linked(), {
        'wrong': caGreen,
        'confirmed': usGreen,
        'picked': usGreen,
        manualGreen: usGreen,
      });
    });

    test("transactions tell the currency when the account doesn't", () async {
      const name = 'American Express Green Card';
      const txs = ['CAD', 'USD', 'CAD', null, '', ''];
      for (final (id, raw) in [
        ('null', null),
        ('broken', '{"currency":'),
        ('list', '["CAD"]'),
        ('number', '{"currency":7}'),
        ('other', '{"currency":"GBP"}'),
      ]) {
        await seedBankCard(id, name, 'Amex', rawJson: raw, txCurrencies: txs);
        // Nothing known at all: as before, the first of the equal names.
        await seedBankCard('$id, no tx', name, 'Amex', rawJson: raw);
      }
      await seedBankCard(
        'account first',
        name,
        'Amex',
        rawJson: '{"currency":"usd"}',
        txCurrencies: txs,
      );
      await seedCard('no account', name, provider: 'Amex');
      final links = await linked();
      for (final id in ['null', 'broken', 'list', 'number', 'other']) {
        expect(links[id], caGreen, reason: id);
        expect(links['$id, no tx'], links['no account'], reason: id);
      }
      expect(links['account first'], usGreen);
    });

    test("a Canadian bank's US dollar account finds its card", () async {
      final usdCards = {
        for (final p in products)
          if ((p['display_name'] as String).contains('U.S. Dollar'))
            p['card_product_id'] as String: p,
      };
      expect(usdCards, hasLength(5));
      for (final MapEntry(key: id, value: p) in usdCards.entries) {
        await seedBankCard(
          id,
          p['display_name'] as String,
          p['issuer'] as String,
          rawJson: '{"currency":"USD"}',
        );
      }
      final db = await DatabaseHelper().database;
      // While the catalog calls them CAD, and once it says USD.
      for (final currency in ['CAD', 'USD']) {
        for (final id in usdCards.keys) {
          await db.update(
            'card_products',
            {'currency': currency},
            where: 'card_product_id = ?',
            whereArgs: [id],
          );
        }
        expect(await linked(), {for (final id in usdCards.keys) id: id});
      }
    });

    test(
      '"X" and "+" tell cards apart, however the bank writes them',
      () async {
        const ventureX = 'capitalone.venture-x-rewards';
        const ventureXBusiness =
            'capitalone.small-business-credit-cards-venture-x-business';
        const cashPlus =
            'usbank.credit-cards-cash-plus-visa-signature-credit-card-html';
        final cases = {
          ('Capital One', 'Venture'): 'Venture Rewards',
          ('Capital One', 'Capital One Venture Card'): 'Venture Rewards',
          ('Capital One', 'Venture X'): ventureX,
          ('Capital One', 'Capital One Venture X'): ventureX,
          ('Capital One', 'Venture X Business'): ventureXBusiness,
          ('Wells Fargo', 'One Key'): 'One Key® Card',
          ('Wells Fargo', 'One Key+'): 'wellsfargo.one-key-plus-credit-card',
          ('Wells Fargo', 'One Key Plus Card'):
              'wellsfargo.one-key-plus-credit-card',
          // "U.S." stays dropped: the bank may write "US".
          ('U.S. Bank', 'U.S. Bank Cash+ Visa Signature Card'): cashPlus,
          ('US Bank', 'US Bank Cash Plus Visa Signature Card'): cashPlus,
          (null, 'US Bank Cash+'): cashPlus,
        };
        for (final (i, (provider, name)) in cases.keys.indexed) {
          await seedCard('bank:$i', name, provider: provider);
        }
        final links = await linked();
        for (final (i, MapEntry(:key, :value)) in cases.entries.indexed) {
          final id = links['bank:$i'];
          expect(
            [
              id,
              for (final p in products)
                if (p['card_product_id'] == id) p['display_name'],
            ],
            contains(value),
            reason: key.$2,
          );
        }
      },
    );
  });

  test('an unrecognizable card gets no link row', () async {
    await seedCard('c1', 'Mystery Metal Card', provider: 'Unknown');
    final res = await CardLinkService().seedLinks('u1');
    expect(res.unmatched, 1);
    expect(await catalog.linkedCards('u1'), isEmpty);
  });
}
