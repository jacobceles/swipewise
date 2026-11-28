import 'dart:convert';

import 'package:sqflite/sqflite.dart';

import '../models/insights.dart';
import '../models/reward_category.dart';
import 'database_helper.dart';
import 'reward_category_mapper.dart';
import 'reward_engine.dart';
import 'types.dart';

/// One synced card bound to a catalog product — the input the engine ranks.
class LinkedCard {
  const LinkedCard({
    required this.cardId,
    required this.cardProductId,
    required this.cardName,
    this.lastFour,
    this.imageUrl,
  });

  final String cardId;
  final String cardProductId;
  final String cardName;
  final String? lastFour;
  final String? imageUrl;
}

/// An issuer as the wallet flow presents it: how many products we know of,
/// and one product image to represent them.
class CatalogIssuer {
  const CatalogIssuer({
    required this.id,
    required this.displayName,
    required this.productCount,
    this.countries = const {'US'},
    this.imageUrl,
  });

  /// The raw `card_products.issuer` value — the join key, not a label.
  final String id;

  /// What to show the user. See [issuerDisplayName].
  final String displayName;
  final int productCount;

  /// Countries the issuer sells in (among the products counted), so the
  /// unfiltered picker can tag the Canadian ones.
  final Set<String> countries;

  /// Art from one of the issuer's products, purely to make the row scannable.
  final String? imageUrl;
}

/// One quarter of a card's rotating bonus, for the Rewards tab and the
/// quarter-start activation reminder.
class RotatingQuarter {
  const RotatingQuarter({
    required this.year,
    required this.quarter,
    required this.rows,
    this.capSpendUsd,
  });

  final int year;
  final int quarter;

  /// One row per bonus category, labelled without the "(rotating)" suffix —
  /// the section heading already says so.
  final List<WalletRewardRow> rows;

  /// Spend the bonus applies to per quarter, when the catalog knows it.
  final double? capSpendUsd;

  DateTime get start => DateTime(year, 3 * quarter - 2);

  /// The quarter's last day (day 0 of the following month).
  DateTime get end => DateTime(year, 3 * quarter + 1, 0);
}

/// A card's rotating bonus programme around a given date. See
/// [CatalogRepository.rotatingScheduleForCard].
class RotatingSchedule {
  const RotatingSchedule({
    required this.issuerName,
    required this.requiresActivation,
    required this.rate,
    required this.currency,
    this.current,
    this.next,
  });

  final String issuerName;

  /// The issuer pays the bonus only once the cardholder activates it each
  /// quarter (Chase Freedom Flex, Discover it). The app can't see or do that —
  /// it ranks at the bonus rate regardless and only reminds.
  final bool requiresActivation;

  /// The headline bonus rate, for a reminder whose quarter has no categories
  /// in the catalog yet.
  final double rate;
  final String currency;
  final RotatingQuarter? current;
  final RotatingQuarter? next;
}

/// The catalog stores issuers as squashed slugs (`Bankofamerica`, `Usbank`,
/// `Sofi`) because the bank-linked flow matches them by stripping every
/// non-alphanumeric character — `_normalized('Bank of America')` and
/// `_normalized('Bankofamerica')` land on the same string, which is what
/// makes that fuzzy join work.
///
/// Those slugs are join keys, not labels, so the free wallet flow — which
/// shows issuers to the user directly rather than deriving them from a bank
/// they picked — needs real names. Keyed on the squashed form so a future
/// catalog that starts emitting `Bank of America` keeps resolving.
///
/// Unknown issuers fall through to the catalog's own string. That is
/// deliberately a bit ugly: a new issuer should be visible enough that
/// someone adds it here, but never so broken that the card can't be added.
const Map<String, String> _kIssuerDisplayNames = {
  'amex': 'American Express',
  'bankofamerica': 'Bank of America',
  'barclays': 'Barclays',
  'bilt': 'Bilt',
  'bmo': 'BMO',
  'capitalone': 'Capital One',
  'chase': 'Chase',
  'cibc': 'CIBC',
  'citi': 'Citi',
  'discover': 'Discover',
  'goldmansachs': 'Goldman Sachs',
  'nationalbank': 'National Bank',
  'navyfederal': 'Navy Federal',
  'penfed': 'PenFed',
  'rbc': 'RBC',
  'robinhood': 'Robinhood',
  'scotiabank': 'Scotiabank',
  'sofi': 'SoFi',
  'synchrony': 'Synchrony',
  'td': 'TD',
  'usaa': 'USAA',
  'usbank': 'U.S. Bank',
  'wellsfargo': 'Wells Fargo',
};

/// Presentable name for a `card_products.issuer` value.
String issuerDisplayName(String issuer) {
  final key = issuer.toLowerCase().replaceAll(RegExp(r'[^a-z0-9]'), '');
  return _kIssuerDisplayNames[key] ?? issuer;
}

/// Issuers with a logo bundled at `assets/issuers/<key>.png` (128 px opaque
/// squares from logo.dev; transparent ones flattened onto white).
/// Bundled, not served: ~23 small files that rarely change, so a catalog
/// field plus a publish would cost more than the ~150 KB they add.
const _kIssuerLogos = {
  'amex',
  'bankofamerica',
  'barclays',
  'bilt',
  'bmo',
  'capitalone',
  'chase',
  'cibc',
  'citi',
  'discover',
  'goldmansachs',
  'nationalbank',
  'navyfederal',
  'penfed',
  'rbc',
  'robinhood',
  'scotiabank',
  'sofi',
  'synchrony',
  'td',
  'usaa',
  'usbank',
  'wellsfargo',
};

/// Asset path of the issuer's logo, or null when none is bundled (the
/// caller shows a letter instead).
String? issuerLogoAsset(String issuer) {
  final key = issuer.toLowerCase().replaceAll(RegExp(r'[^a-z0-9]'), '');
  return _kIssuerLogos.contains(key) ? 'assets/issuers/$key.png' : null;
}

/// All DB access for the catalog Track-B tables: the six global catalog
/// tables (`point_systems`/`card_products`/`reward_rules`/
/// `reward_rule_exclusions`/`product_perks`/`bonus_selection_groups`), the
/// user-side `card_links`, `rotating_activations`, and
/// `user_bonus_selections`.
///
/// Deliberately the ONLY place that touches these tables, so `reward_engine`
/// stays a pure function over [CatalogSnapshot] and the rest of the app talks
/// to bindings through one surface.
class CatalogRepository {
  CatalogRepository(this._dbHelper);
  final DatabaseHelper _dbHelper;

  // ─────────────── Catalog hydration (global) ───────────────

  /// Replaces the global catalog tables atomically. Rows must already
  /// be column-projected (only real column keys). Deletes run in reverse FK
  /// order, inserts in forward FK order, so `foreign_keys = ON` is happy.
  ///
  /// Everything this wipes is **derived** — re-importable from the next
  /// bundle. `user_bonus_selections` is the one table in the catalog family
  /// that is not, so it is deliberately absent from the deletes below: a
  /// catalog refresh happens on any boot the publisher moved `dataVersion`,
  /// and it must never cost the user the bonus categories they picked.
  Future<void> replaceCatalog({
    required List<Map<String, Object?>> pointSystems,
    required List<Map<String, Object?>> cardProducts,
    required List<Map<String, Object?>> rewardRules,
    required List<Map<String, Object?>> exclusions,
    List<Map<String, Object?>> productPerks = const [],
    List<Map<String, Object?>> bonusSelectionGroups = const [],
  }) async {
    final db = await _dbHelper.database;
    await db.transaction((txn) async {
      await txn.delete('reward_rule_exclusions');
      await txn.delete('reward_rules');
      await txn.delete('product_perks');
      await txn.delete('bonus_selection_groups');
      await txn.delete('card_products');
      await txn.delete('point_systems');

      final batch = txn.batch();
      for (final p in pointSystems) {
        batch.insert('point_systems', p);
      }
      for (final c in cardProducts) {
        batch.insert('card_products', c);
      }
      for (final g in bonusSelectionGroups) {
        batch.insert('bonus_selection_groups', g);
      }
      for (final r in rewardRules) {
        batch.insert('reward_rules', r);
      }
      for (final e in exclusions) {
        batch.insert('reward_rule_exclusions', e);
      }
      for (final p in productPerks) {
        batch.insert('product_perks', p);
      }
      await batch.commit(noResult: true);
    });
  }

  /// The catalog `dataVersion` currently hydrated into the catalog tables, or
  /// 0 when none is recorded (nothing loaded, or a forced re-hydrate).
  Future<int> loadedDataVersion() async {
    final db = await _dbHelper.database;
    final rows = await db.query('catalog_state', where: 'id = 1');
    return rows.isEmpty ? 0 : (rows.first['data_version'] as num).toInt();
  }

  Future<void> setLoadedDataVersion(int version) async {
    final db = await _dbHelper.database;
    await db.insert('catalog_state', {
      'id': 1,
      'data_version': version,
    }, conflictAlgorithm: ConflictAlgorithm.replace);
  }

  /// Row counts per catalog table — used by the loader to log a hydration
  /// summary and by tests to assert the import landed.
  Future<Map<String, int>> catalogCounts() async {
    final db = await _dbHelper.database;
    final out = <String, int>{};
    for (final t in const [
      'point_systems',
      'card_products',
      'reward_rules',
      'reward_rule_exclusions',
      'bonus_selection_groups',
    ]) {
      final res = await db.rawQuery('SELECT COUNT(*) AS n FROM $t');
      out[t] = Sqflite.firstIntValue(res) ?? 0;
    }
    return out;
  }

  // ─────────────── Snapshot (engine input) ───────────────

  /// Reads the global catalog tables once and builds the immutable
  /// [CatalogSnapshot] the engine resolves against.
  Future<CatalogSnapshot> loadSnapshot() async {
    final db = await _dbHelper.database;
    final productRows = await db.query('card_products');
    final ruleRows = await db.query('reward_rules');
    final exclusionRows = await db.query('reward_rule_exclusions');
    final psRows = await db.query('point_systems');
    final groupRows = await db.query('bonus_selection_groups');

    final products = <String, CardProduct>{
      for (final r in productRows) r['card_product_id'] as String: _product(r),
    };

    final rulesByProduct = <String, List<RewardRule>>{};
    for (final r in ruleRows) {
      final rule = _rule(r);
      if (rule == null) continue;
      (rulesByProduct[rule.productId] ??= <RewardRule>[]).add(rule);
    }

    final exclusionsByRule = <String, Set<String>>{};
    for (final r in exclusionRows) {
      final ruleId = r['rule_id'] as String;
      (exclusionsByRule[ruleId] ??= <String>{}).add(r['brand'] as String);
    }

    final pointSystems = <String, PointSystem>{
      for (final r in psRows) r['point_system_id'] as String: _pointSystem(r),
    };

    return CatalogSnapshot(
      products: products,
      rulesByProduct: rulesByProduct,
      exclusionsByRule: exclusionsByRule,
      pointSystems: pointSystems,
      selectionGroups: {
        for (final r in groupRows) r['group_id'] as String: _selectionGroup(r),
      },
    );
  }

  /// Catalog products for an issuer (case-insensitive), for the Identify
  /// Card picker. Null/empty issuer returns the whole catalog.
  Future<List<CardProduct>> productsForIssuer(String? issuer) async {
    final db = await _dbHelper.database;
    final hasIssuer = issuer != null && issuer.trim().isNotEmpty;
    final rows = await db.query(
      'card_products',
      where: hasIssuer ? 'LOWER(issuer) = ?' : null,
      whereArgs: hasIssuer ? [issuer.trim().toLowerCase()] : null,
      orderBy: 'display_name',
    );
    return rows.map(_product).toList(growable: false);
  }

  /// Every issuer in the catalog, for the wallet flow's issuer picker.
  ///
  /// Retired products are excluded — a card nobody can hold shouldn't pad an
  /// issuer's count, and an issuer whose whole line-up is retired shouldn't
  /// appear at all. The image is just the first product that has art
  /// (~95% of the catalog does), used to make the row scannable.
  ///
  /// `COALESCE(country, 'US')` keeps an older catalog safe: bundles published
  /// before Canada carry no `country` at all, and every card in them is
  /// American.
  Future<List<CatalogIssuer>> issuers() async {
    final db = await _dbHelper.database;
    final rows = await db.rawQuery('''
      SELECT issuer,
             COUNT(*) AS product_count,
             GROUP_CONCAT(DISTINCT COALESCE(country, 'US')) AS countries,
             MIN(image_url) AS image_url
      FROM card_products
      WHERE retired_at IS NULL
      GROUP BY issuer
      ORDER BY issuer COLLATE NOCASE
    ''');
    return [
      for (final r in rows)
        CatalogIssuer(
          id: r['issuer'] as String,
          displayName: issuerDisplayName(r['issuer'] as String),
          productCount: (r['product_count'] as num).toInt(),
          countries: (r['countries'] as String).split(',').toSet(),
          imageUrl: r['image_url'] as String?,
        ),
    ]..sort((a, b) => a.displayName.compareTo(b.displayName));
  }

  /// How many of the user's cards belong to each issuer, keyed by the raw
  /// `card_products.issuer` value so it joins straight onto [issuers].
  ///
  /// Drives the "already added" count on each row of the issuer picker.
  /// Someone building a wallet adds a few cards across several issuers in one
  /// sitting, and without this the list looks identical before and after —
  /// there is nothing on screen to say where they got to.
  Future<Map<String, int>> linkedCountsByIssuer(String userId) async {
    final db = await _dbHelper.database;
    final rows = await db.rawQuery(
      '''
      SELECT cp.issuer AS issuer, COUNT(*) AS n
      FROM card_links cl
      JOIN card_products cp ON cp.card_product_id = cl.card_product_id
      WHERE cl.user_id = ?
      GROUP BY cp.issuer
      ''',
      [userId],
    );
    return {
      for (final r in rows) r['issuer'] as String: (r['n'] as num).toInt(),
    };
  }

  /// Every known `card_product_id` — used to validate a card's stored
  /// `product_identification` against the *current* catalog before treating
  /// it as an explicit link.
  Future<Set<String>> allProductIds() async {
    final db = await _dbHelper.database;
    final rows = await db.query('card_products', columns: ['card_product_id']);
    return {for (final r in rows) r['card_product_id'] as String};
  }

  // ─────────────── card_links (user-side) ───────────────

  /// The user's cards bound to a catalog product, joined to the synced
  /// `cards` row for display fields. Cards with no link are absent.
  Future<List<LinkedCard>> linkedCards(String userId) async {
    final db = await _dbHelper.database;
    final rows = await db.rawQuery(
      '''
      SELECT cl.card_id, cl.card_product_id,
             c.name AS card_name, c.last_four, c.image_url
      FROM card_links cl
      JOIN cards c ON c.id = cl.card_id AND c.user_id = cl.user_id
      WHERE cl.user_id = ?
      ''',
      [userId],
    );
    return [
      for (final r in rows)
        LinkedCard(
          cardId: r['card_id'] as String,
          cardProductId: r['card_product_id'] as String,
          cardName: (r['card_name'] as String?) ?? '',
          lastFour: r['last_four'] as String?,
          imageUrl: r['image_url'] as String?,
        ),
    ];
  }

  /// The linked product's foreign-transaction fee in percent: 0 = none, a
  /// negative value = never captured (the loader's sentinel), null = the card
  /// isn't linked to a catalog product.
  Future<double?> foreignFeeForCard(String userId, String cardId) async {
    final db = await _dbHelper.database;
    final rows = await db.rawQuery(
      '''
      SELECT p.foreign_tx_fee_pct AS fee
      FROM card_links cl
      JOIN card_products p ON p.card_product_id = cl.card_product_id
      WHERE cl.user_id = ? AND cl.card_id = ?
      ''',
      [userId, cardId],
    );
    return rows.isEmpty ? null : (rows.first['fee'] as num?)?.toDouble();
  }

  /// Countries the wallet's linked cards are sold in (null country = 'US').
  Future<Set<String>> walletCountries(String userId) async {
    final db = await _dbHelper.database;
    final rows = await db.rawQuery(
      '''
      SELECT DISTINCT COALESCE(p.country, 'US') AS country
      FROM card_links cl
      JOIN card_products p ON p.card_product_id = cl.card_product_id
      WHERE cl.user_id = ?
      ''',
      [userId],
    );
    return {for (final r in rows) (r['country'] as String).toUpperCase()};
  }

  Future<void> upsertLink({
    required String userId,
    required String cardId,
    required String cardProductId,
    required String source,
    double? confidence,
  }) async {
    final db = await _dbHelper.database;
    await db.insert('card_links', {
      'user_id': userId,
      'card_id': cardId,
      'card_product_id': cardProductId,
      'source': source,
      'confidence': confidence,
    }, conflictAlgorithm: ConflictAlgorithm.replace);
  }

  // ─────────────── rotating_activations (user-side) ───────────────

  /// card_id → set of activated `(year, quarter)` pairs for the user.
  Future<Map<String, Set<(int, int)>>> activations(String userId) async {
    final db = await _dbHelper.database;
    final rows = await db.query(
      'rotating_activations',
      where: 'user_id = ? AND activated_at IS NOT NULL',
      whereArgs: [userId],
    );
    final out = <String, Set<(int, int)>>{};
    for (final r in rows) {
      final cardId = r['card_id'] as String;
      final y = (r['rotation_year'] as num).toInt();
      final q = (r['rotation_quarter'] as num).toInt();
      (out[cardId] ??= <(int, int)>{}).add((y, q));
    }
    return out;
  }

  Future<void> setActivation({
    required String userId,
    required String cardId,
    required int year,
    required int quarter,
    required bool activated,
    DateTime? at,
  }) async {
    final db = await _dbHelper.database;
    await db.insert('rotating_activations', {
      'user_id': userId,
      'card_id': cardId,
      'rotation_year': year,
      'rotation_quarter': quarter,
      'activated_at': activated
          ? (at ?? DateTime.now()).toUtc().toIso8601String()
          : null,
    }, conflictAlgorithm: ConflictAlgorithm.replace);
  }

  // ─────────────── Selectable bonus categories (N17) ───────────────

  /// The selectable-bonus groups a product carries, in catalog order. Usually
  /// none; U.S. Bank Cash+ carries two.
  Future<List<BonusSelectionGroup>> selectionGroupsForProduct(
    String cardProductId,
  ) async {
    final db = await _dbHelper.database;
    final rows = await db.query(
      'bonus_selection_groups',
      where: 'card_product_id = ?',
      whereArgs: [cardProductId],
      orderBy: 'group_id',
    );
    return rows.map(_selectionGroup).toList(growable: false);
  }

  /// group_id → the categories the user picked for that group. The map the
  /// ranker consults; a group the user hasn't answered yet is simply absent.
  ///
  /// Not user-scoped — see `user_bonus_selections` in `database_helper.dart`.
  Future<Map<String, Set<RewardCategory>>> bonusSelections() async {
    final db = await _dbHelper.database;
    final rows = await db.query('user_bonus_selections');
    final out = <String, Set<RewardCategory>>{};
    for (final r in rows) {
      final groupId = r['group_id'] as String;
      (out[groupId] ??= <RewardCategory>{}).add(
        RewardCategory.fromName(r['category'] as String),
      );
    }
    return out;
  }

  /// Records the user's pick for ONE group, replacing whatever that group held
  /// before. Scoped to `group_id` on purpose: a card can carry two independent
  /// groups, and answering one must not blank the other.
  ///
  /// An empty [categories] clears the group — "I haven't decided" is a real
  /// answer, and it puts the card back to earning its baseline in rankings.
  Future<void> setBonusSelection({
    required String groupId,
    required String cardProductId,
    required Iterable<RewardCategory> categories,
    DateTime? at,
  }) async {
    final db = await _dbHelper.database;
    final chosenAt = (at ?? DateTime.now()).toUtc().toIso8601String();
    await db.transaction((txn) async {
      await txn.delete(
        'user_bonus_selections',
        where: 'group_id = ?',
        whereArgs: [groupId],
      );
      for (final c in categories) {
        await txn.insert('user_bonus_selections', {
          'group_id': groupId,
          'card_product_id': cardProductId,
          'category': c.name,
          'chosen_at': chosenAt,
        });
      }
    });
  }

  // ─────────────── Card-detail reads (via card_links) ───────────────

  /// Perks for a card, resolved through its catalog link. Display-only —
  /// `product_perks` has no user redemption state, so every perk is surfaced
  /// as available.
  Future<List<CardPerk>> perksForCard(String userId, String cardId) async {
    final db = await _dbHelper.database;
    final rows = await db.rawQuery(
      '''
      SELECT pp.perk_id AS id, ? AS card_id, pp.title, pp.kind, pp.description,
             pp.frequency, pp.value_estimate, pp.calendar_max_year_amount,
             pp.how_to_earn, pp.image_uri, pp.redemption_url
      FROM card_links cl
      JOIN product_perks pp ON pp.card_product_id = cl.card_product_id
      WHERE cl.user_id = ? AND cl.card_id = ?
      ORDER BY pp.title
      ''',
      [cardId, userId, cardId],
    );
    return rows.map(CardPerk.fromRow).toList(growable: false);
  }

  /// The card's everyday earn rules, shaped like the old `wallet_rewards` rows
  /// so the card-detail Rewards tab renders unchanged. 0-rate intro-APR promos
  /// are omitted (not earn rules); baseline sorts last. Quarter-dated rotating
  /// rules are left to [rotatingScheduleForCard] — the catalog carries past and
  /// announced-ahead quarters too (Freedom Flex ships Q3 2026 … Q1 2027), and
  /// listed together they read as duplicates.
  Future<List<WalletRewardRow>> rewardsForCard(
    String userId,
    String cardId,
  ) async {
    final db = await _dbHelper.database;
    final rows = await db.rawQuery(
      '''
      SELECT rr.*, ps.unit AS ps_unit
      FROM card_links cl
      JOIN reward_rules rr ON rr.card_product_id = cl.card_product_id
      LEFT JOIN point_systems ps ON ps.point_system_id = rr.point_system_id
      WHERE cl.user_id = ? AND cl.card_id = ?
      ''',
      [userId, cardId],
    );
    final labels = _currencyLabels(rows);
    final out = <WalletRewardRow>[];
    for (final r in rows) {
      final rule = _rule(r);
      if (rule == null) continue;
      if (rule.kind == RewardRuleKind.promo && rule.rate == 0) continue;
      if (rule.kind == RewardRuleKind.partnerPortal) continue;
      if (rule.kind == RewardRuleKind.rotating &&
          rule.rotationQuarter != null) {
        continue;
      }
      out.add(
        WalletRewardRow(
          ruleId: rule.ruleId,
          label: _ruleLabel(rule),
          categoryName: rule.category?.name ?? 'other',
          brandId: rule.brand,
          isBaseline: rule.kind == RewardRuleKind.baseline,
          amount: rule.rate,
          currency: labels[rule.pointSystemId]!,
          iconId: null,
          earnConstraint: rule.earnConstraint,
        ),
      );
    }
    out.sort((a, b) {
      if (a.isBaseline != b.isBaseline) return a.isBaseline ? 1 : -1;
      return (b.amount ?? 0).compareTo(a.amount ?? 0);
    });
    return out;
  }

  /// The card's rotating bonus around [now]: the live quarter and the one after
  /// it, each only when the catalog has its categories. Null for a card with no
  /// rotating rules at all — the common case.
  Future<RotatingSchedule?> rotatingScheduleForCard(
    String userId,
    String cardId, {
    DateTime? now,
  }) async {
    final when = now ?? DateTime.now();
    final db = await _dbHelper.database;
    final rows = await db.rawQuery(
      '''
      SELECT rr.*, cp.issuer, ps.unit AS ps_unit
      FROM card_links cl
      JOIN reward_rules rr ON rr.card_product_id = cl.card_product_id
      JOIN card_products cp ON cp.card_product_id = cl.card_product_id
      LEFT JOIN point_systems ps ON ps.point_system_id = rr.point_system_id
      WHERE cl.user_id = ? AND cl.card_id = ? AND rr.kind = 'rotating'
      ''',
      [userId, cardId],
    );
    if (rows.isEmpty) return null;
    final rules = rows.map(_rule).whereType<RewardRule>().toList();
    if (rules.isEmpty) return null;
    final labels = _currencyLabels(rows);

    RotatingQuarter? quarterAt(int year, int quarter) {
      final members = rules
          .where((r) => r.rotationYear == year && r.rotationQuarter == quarter)
          .toList();
      if (members.isEmpty) return null;
      return RotatingQuarter(
        year: year,
        quarter: quarter,
        rows: [
          for (final r in members)
            WalletRewardRow(
              ruleId: r.ruleId,
              label: r.brand != null
                  ? (brandDisplayNameFor(r.brand!) ?? r.brand!)
                  : (r.category?.label ?? 'Rotating'),
              categoryName: r.category?.name ?? 'other',
              brandId: r.brand,
              isBaseline: false,
              amount: r.rate,
              currency: labels[r.pointSystemId]!,
              iconId: null,
            ),
        ],
        capSpendUsd: members
            .map((r) => r.capSpendAmountUsd)
            .whereType<double>()
            .firstOrNull,
      );
    }

    final quarter = quarterOf(when);
    return RotatingSchedule(
      issuerName: issuerDisplayName(rows.first['issuer'] as String),
      requiresActivation: rules.any((r) => r.requiresActivation),
      rate: rules.first.rate,
      currency: labels[rules.first.pointSystemId]!,
      current: quarterAt(when.year, quarter),
      next: quarter == 4
          ? quarterAt(when.year + 1, 1)
          : quarterAt(when.year, quarter + 1),
    );
  }

  /// card_id → display currency ('USD' / 'POINTS' / 'MILES'), from each card's
  /// linked product's baseline point system. Replaces the wallet_rewards-based
  /// currency map used by the transactions list.
  Future<Map<String, String>> cardCurrencyMap(String userId) async {
    final db = await _dbHelper.database;
    final rows = await db.rawQuery(
      '''
      SELECT cl.card_id, rr.point_system_id, ps.unit AS ps_unit
      FROM card_links cl
      JOIN reward_rules rr ON rr.card_product_id = cl.card_product_id
                          AND rr.kind = 'baseline'
      LEFT JOIN point_systems ps ON ps.point_system_id = rr.point_system_id
      WHERE cl.user_id = ?
      ''',
      [userId],
    );
    final labels = _currencyLabels(rows);
    return {
      for (final r in rows)
        r['card_id'] as String: labels[r['point_system_id'] as String]!,
    };
  }

  /// Same buckets as [PointSystem.currencyLabel]: point_system_id → label,
  /// from rows that joined `point_systems.unit AS ps_unit`.
  static Map<String, String> _currencyLabels(List<Map<String, Object?>> rows) =>
      {
        for (final r in rows)
          r['point_system_id'] as String: rewardCurrencyLabel(
            r['point_system_id'] as String,
            r['ps_unit'] as String?,
          ),
      };

  static String _ruleLabel(RewardRule r) {
    switch (r.kind) {
      case RewardRuleKind.baseline:
        return 'All other purchases';
      case RewardRuleKind.rotating:
        final base = r.brand != null
            ? (brandDisplayNameFor(r.brand!) ?? r.brand!)
            : (r.category?.label ?? 'Rotating');
        return '$base (rotating)';
      case RewardRuleKind.brand:
        return brandDisplayNameFor(r.brand ?? '') ?? r.brand ?? 'Brand bonus';
      case RewardRuleKind.category:
        return r.category?.label ?? 'Category';
      case RewardRuleKind.promo:
      case RewardRuleKind.partnerPortal:
      case RewardRuleKind.unknown:
        return r.notes ?? r.category?.label ?? 'Rewards';
    }
  }

  // ─────────────── Row → model ───────────────

  static DateTime? _date(Object? v) =>
      v is String && v.isNotEmpty ? DateTime.tryParse(v) : null;

  CardProduct _product(Map<String, Object?> r) => CardProduct(
    id: r['card_product_id'] as String,
    issuer: r['issuer'] as String,
    displayName: r['display_name'] as String,
    network: r['network'] as String?,
    annualFeeUsd: (r['annual_fee_usd'] as num?)?.toDouble(),
    // Negative is the "never captured" sentinel written by CatalogLoader: the
    // column is NOT NULL DEFAULT 0.0 and has two FK dependents, so making it
    // nullable would mean a table rebuild for a distinction a sentinel carries
    // just as well. No real fee is negative.
    foreignTxFeePct: switch ((r['foreign_tx_fee_pct'] as num?)?.toDouble()) {
      null => null,
      final v when v < 0 => null,
      final v => v,
    },
    imageUrl: r['image_url'] as String?,
    catalogVersion: r['catalog_version'] as String,
    retiredAt: r['retired_at'] as String?,
    country: r['country'] as String?,
    currency: r['currency'] as String?,
  );

  RewardRule? _rule(Map<String, Object?> r) {
    final cat = r['category'] as String?;
    RewardCategory? parsedCat;
    if (cat != null) {
      parsedCat = RewardCategory.fromName(cat);
      if (parsedCat == RewardCategory.other &&
          cat != RewardCategory.other.name) {
        return null;
      }
    }
    return RewardRule(
      ruleId: r['rule_id'] as String,
      productId: r['card_product_id'] as String,
      kind: RewardRuleKind.fromName(r['kind'] as String?),
      category: parsedCat,
      brand: r['brand'] as String?,
      rate: (r['rate'] as num).toDouble(),
      pointSystemId: r['point_system_id'] as String,
      validFrom: _date(r['valid_from']),
      validTo: _date(r['valid_to']),
      rotationYear: (r['rotation_year'] as num?)?.toInt(),
      rotationQuarter: (r['rotation_quarter'] as num?)?.toInt(),
      requiresActivation: (r['requires_activation'] as num?)?.toInt() == 1,
      capSpendAmountUsd: (r['cap_spend_amount_usd'] as num?)?.toDouble(),
      capPeriod: r['cap_period'] as String?,
      capGroup: r['cap_group'] as String?,
      notes: r['notes'] as String?,
      earnConstraint: r['earn_constraint'] as String?,
      excludedCategories: _categoryList(r['excluded_categories']),
      selectionGroup: r['selection_group'] as String?,
    );
  }

  static BonusSelectionGroup _selectionGroup(Map<String, Object?> r) =>
      BonusSelectionGroup(
        groupId: r['group_id'] as String,
        productId: r['card_product_id'] as String,
        // Nullable in the schema so one malformed row can't roll back the
        // whole import; 1 is the only sane read of "a choice was offered".
        choose: (r['choose'] as num?)?.toInt() ?? 1,
        mode: BonusSelectionMode.fromName(r['mode'] as String?),
        period: r['period'] as String?,
      );

  /// Decode the stored `excluded_categories` JSON array (e.g. `'["transit"]'`) into
  /// `RewardCategory` values. Empty for null/blank/legacy rows (pre-migration data or
  /// the common case with no exclusions).
  static List<RewardCategory> _categoryList(Object? v) {
    if (v is! String || v.isEmpty) return const [];
    final decoded = jsonDecode(v);
    if (decoded is! List) return const [];
    return [
      for (final e in decoded)
        if (e is String) RewardCategory.fromName(e),
    ];
  }

  PointSystem _pointSystem(Map<String, Object?> r) => PointSystem(
    id: r['point_system_id'] as String,
    displayName: r['display_name'] as String,
    baselineCentValue: (r['baseline_cent_value'] as num).toDouble(),
    unit: r['unit'] as String?,
  );
}
