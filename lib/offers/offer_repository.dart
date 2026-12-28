import 'dart:math';

import 'package:sqflite/sqflite.dart';

import '../api/database_helper.dart';
import 'offer_models.dart';

/// Reads and writes the four bank-offer tables.
class OfferRepository {
  OfferRepository([DatabaseHelper? helper])
    : _dbHelper = helper ?? DatabaseHelper();

  final DatabaseHelper _dbHelper;

  static const _content = [
    'offer_bank_cards',
    'bank_offers',
    'bank_offer_status',
  ];
  static const _ofBank = 'user_id = ? AND connection_id = ?';

  Future<List<OfferConnection>> connections(String userId) async {
    final rows = await (await _dbHelper.database).query(
      'offer_connections',
      where: 'user_id = ?',
      whereArgs: [userId],
    );
    return [
      for (final r in rows)
        if (OfferBank.byId(r['connection_id'] as String) case final bank?)
          OfferConnection(
            bank: bank,
            profile: r['profile'] as String?,
            connectedAt: _time(r['connected_at']),
            disconnectedAt: _time(r['disconnected_at']),
            lastSyncedAt: _time(r['last_synced_at']),
            lastOutcome: _byName(OfferSyncOutcome.values, r['last_outcome']),
            addedCount: r['added_count'] as int?,
            totalCount: r['total_count'] as int?,
          ),
    ];
  }

  /// The profile this phone signs in to [bank] with, made on first use. Random,
  /// so it says nothing about the account and survives a guest signing in.
  Future<String> profileFor(String userId, OfferBank bank) async {
    final db = await _dbHelper.database;
    return db.transaction((txn) async {
      final rows = await txn.query(
        'offer_connections',
        columns: ['profile'],
        where: _ofBank,
        whereArgs: [userId, bank.id],
      );
      final known = rows.firstOrNull?['profile'] as String?;
      if (known != null) return known;
      final random = Random.secure();
      final made =
          'offers_${List.generate(16, (_) => random.nextInt(16).toRadixString(16)).join()}';
      if (rows.isEmpty) {
        await txn.insert('offer_connections', {
          'user_id': userId,
          'connection_id': bank.id,
          'profile': made,
        });
      } else {
        await txn.update(
          'offer_connections',
          {'profile': made},
          where: _ofBank,
          whereArgs: [userId, bank.id],
        );
      }
      return made;
    });
  }

  /// The profiles of everyone in the database.
  Future<List<String>> profilesInUse() async => [
    for (final r in await (await _dbHelper.database).query(
      'offer_connections',
      columns: ['profile'],
      where: 'profile IS NOT NULL',
    ))
      r['profile']! as String,
  ];

  Future<List<OfferBankCard>> bankCards(String userId, OfferBank bank) async {
    final rows = await (await _dbHelper.database).query(
      'offer_bank_cards',
      where: _ofBank,
      whereArgs: [userId, bank.id],
      orderBy: 'rowid',
    );
    return [for (final r in rows) _card(bank, r)];
  }

  Future<void> saveBankCards(
    String userId,
    OfferBank bank,
    List<OfferBankCard> cards,
  ) async {
    final db = await _dbHelper.database;
    await db.transaction((txn) async {
      for (final c in cards) {
        await txn.insert('offer_bank_cards', {
          'user_id': userId,
          'connection_id': bank.id,
          'bank_card_id': c.id,
          'label': c.label,
          'last_four': c.lastFour,
          'card_id': c.walletCardId,
          'matched_by': c.matchedBy,
        }, conflictAlgorithm: ConflictAlgorithm.replace);
      }
    });
  }

  /// Saves what was read for one bank card (or [kAllBankCards]).
  ///
  /// [complete] says the whole list was read: only then may an offer missing
  /// from it go, unless the bank lists it as [used]. "Used" said by the user,
  /// and what was used when, are kept until the bank says something about it.
  Future<void> saveOffers(
    String userId,
    OfferBank bank,
    String bankCardId,
    List<({BankOffer offer, OfferState state})> read, {
    required bool complete,
    Set<String> used = const {},
  }) async {
    final db = await _dbHelper.database;
    await db.transaction((txn) async {
      final args = [userId, bank.id, bankCardId];
      final before = {
        for (final r in await txn.query(
          'bank_offer_status',
          where: '$_ofBank AND bank_card_id = ?',
          whereArgs: args,
        ))
          r['offer_id'] as String: r,
      };
      for (final (:offer, :state) in read) {
        await txn.insert('bank_offers', {
          'user_id': userId,
          'connection_id': bank.id,
          'offer_id': offer.id,
          'store': offer.store,
          'category': offer.category,
          'reward_kind': offer.isPercent ? 'percent' : 'dollars',
          'reward_value': offer.value,
          'max_back': offer.maxBack,
          'min_spend': offer.minSpend,
          'max_uses': offer.maxUses,
          'starts_at': offer.startsAt?.millisecondsSinceEpoch,
          'ends_at': offer.endsAt?.millisecondsSinceEpoch,
          'ends_on': offer.endsOn,
          'channel': offer.channel.name,
          'subscription': offer.subscription ? 1 : 0,
          'terms': offer.terms,
        }, conflictAlgorithm: ConflictAlgorithm.replace);
        final was = before.remove(offer.id);
        await txn.insert('bank_offer_status', {
          ...?was,
          'user_id': userId,
          'connection_id': bank.id,
          'offer_id': offer.id,
          'bank_card_id': bankCardId,
          // The list still says "added" after the last use.
          'state':
              was?['state'] == OfferState.used.name && state == OfferState.added
              ? OfferState.used.name
              : state.name,
        }, conflictAlgorithm: ConflictAlgorithm.replace);
      }
      if (!complete) {
        return;
      }
      for (final gone in before.keys) {
        if (used.contains(gone)) continue;
        await txn.delete(
          'bank_offer_status',
          where: '$_ofBank AND bank_card_id = ? AND offer_id = ?',
          whereArgs: [...args, gone],
        );
      }
      await _dropOrphans(txn, userId, bank);
    });
  }

  /// What the bank says was used. [exhausted] = no uses left.
  Future<void> saveUse(
    String userId,
    OfferBank bank,
    String bankCardId,
    String offerId, {
    required bool exhausted,
    int? count,
    String? lastOn,
    double? lastAmount,
  }) async => (await _dbHelper.database).update(
    'bank_offer_status',
    {
      if (exhausted) 'state': OfferState.used.name,
      // The bank knows better than an earlier tap on "Mark as used".
      'used_by_user': 0,
      'uses_count': count,
      'last_used_on': lastOn,
      'last_used_amount': lastAmount,
    },
    where: '$_ofBank AND bank_card_id = ? AND offer_id = ?',
    whereArgs: [userId, bank.id, bankCardId, offerId],
  );

  Future<void> setUsedByUser(
    String userId,
    BankOffer offer, {
    required bool used,
  }) async => (await _dbHelper.database).update(
    'bank_offer_status',
    {'used_by_user': used ? 1 : 0},
    where: '$_ofBank AND offer_id = ?',
    whereArgs: [userId, offer.bank.id, offer.id],
  );

  /// Every current offer with its cards, soonest end first.
  Future<List<OfferWithCards>> offers(String userId, {DateTime? now}) async {
    final db = await _dbHelper.database;
    const mine = 'user_id = ?';
    final cards = await db.query(
      'offer_bank_cards',
      where: mine,
      whereArgs: [userId],
    );
    final statuses = await db.query(
      'bank_offer_status',
      where: mine,
      whereArgs: [userId],
    );
    final offers = await db.query(
      'bank_offers',
      where: mine,
      whereArgs: [userId],
      orderBy: 'ends_at IS NULL, ends_at, store COLLATE NOCASE',
    );
    final cardOf = <(String, String), OfferBankCard>{};
    for (final r in cards) {
      final bank = OfferBank.byId(r['connection_id'] as String);
      if (bank != null) {
        cardOf[(bank.id, r['bank_card_id'] as String)] = _card(bank, r);
      }
    }
    final statusOf = <(String, String), List<Map<String, Object?>>>{};
    for (final r in statuses) {
      statusOf
          .putIfAbsent((
            r['connection_id'] as String,
            r['offer_id'] as String,
          ), () => [])
          .add(r);
    }
    final at = now ?? DateTime.now();
    final out = <OfferWithCards>[];
    for (final r in offers) {
      final bank = OfferBank.byId(r['connection_id'] as String);
      if (bank == null) continue;
      final offer = _offer(bank, r);
      if (!offer.isCurrentAt(at)) continue;
      out.add(
        OfferWithCards(offer, [
          for (final s in statusOf[(bank.id, offer.id)] ?? const [])
            (
              status: OfferStatus(
                bank: bank,
                offerId: offer.id,
                bankCardId: s['bank_card_id'] as String,
                state:
                    _byName(OfferState.values, s['state']) ??
                    OfferState.available,
                usedByUser: s['used_by_user'] == 1,
                usesCount: s['uses_count'] as int?,
                lastUsedOn: s['last_used_on'] as String?,
                lastUsedAmount: (s['last_used_amount'] as num?)?.toDouble(),
              ),
              card: cardOf[(bank.id, s['bank_card_id'] as String)],
            ),
        ]),
      );
    }
    return out;
  }

  /// Ends a run. A run that read nothing keeps the last good sync time.
  Future<void> finish(
    String userId,
    OfferBank bank,
    OfferSyncOutcome outcome, {
    int? added,
    int? total,
    bool readAll = false,
    DateTime? now,
  }) async {
    final at = (now ?? DateTime.now()).millisecondsSinceEpoch;
    await (await _dbHelper.database).rawUpdate(
      'UPDATE offer_connections SET last_outcome = ?, added_count = ?, '
      'total_count = ?, last_synced_at = CASE WHEN ? THEN ? ELSE last_synced_at END, '
      'connected_at = CASE WHEN ? THEN COALESCE(connected_at, ?) ELSE connected_at END, '
      'disconnected_at = CASE WHEN ? THEN NULL ELSE disconnected_at END '
      'WHERE $_ofBank',
      [
        outcome.name, added, total, readAll ? 1 : 0, at, //
        readAll ? 1 : 0, at, readAll ? 1 : 0, userId, bank.id,
      ],
    );
  }

  /// Forgets everything about [bank] but that it was disconnected. Returns the
  /// WebView profile to delete.
  Future<String?> disconnect(
    String userId,
    OfferBank bank, {
    DateTime? now,
  }) async {
    final db = await _dbHelper.database;
    return db.transaction((txn) async {
      final args = [userId, bank.id];
      final rows = await txn.query(
        'offer_connections',
        where: _ofBank,
        whereArgs: args,
      );
      for (final table in _content) {
        await txn.delete(table, where: _ofBank, whereArgs: args);
      }
      await txn.insert('offer_connections', {
        'user_id': userId,
        'connection_id': bank.id,
        'disconnected_at': (now ?? DateTime.now()).millisecondsSinceEpoch,
      }, conflictAlgorithm: ConflictAlgorithm.replace);
      return rows.firstOrNull?['profile'] as String?;
    });
  }

  static Future<void> _dropOrphans(
    Transaction txn,
    String userId,
    OfferBank bank,
  ) => txn.rawDelete(
    'DELETE FROM bank_offers WHERE $_ofBank AND NOT EXISTS ('
    'SELECT 1 FROM bank_offer_status s WHERE s.user_id = bank_offers.user_id '
    'AND s.connection_id = bank_offers.connection_id '
    'AND s.offer_id = bank_offers.offer_id)',
    [userId, bank.id],
  );

  static OfferBankCard _card(OfferBank bank, Map<String, Object?> r) =>
      OfferBankCard(
        bank: bank,
        id: r['bank_card_id'] as String,
        label: r['label'] as String,
        lastFour: r['last_four'] as String?,
        walletCardId: r['card_id'] as String?,
        matchedBy: r['matched_by'] as String?,
      );

  static BankOffer _offer(OfferBank bank, Map<String, Object?> r) => BankOffer(
    bank: bank,
    id: r['offer_id'] as String,
    store: r['store'] as String,
    category: r['category'] as String?,
    isPercent: r['reward_kind'] == 'percent',
    value: (r['reward_value'] as num).toDouble(),
    maxBack: (r['max_back'] as num?)?.toDouble(),
    minSpend: (r['min_spend'] as num?)?.toDouble(),
    maxUses: r['max_uses'] as int?,
    startsAt: _time(r['starts_at']),
    endsAt: _time(r['ends_at']),
    endsOn: r['ends_on'] as String?,
    channel: _byName(OfferChannel.values, r['channel']) ?? OfferChannel.unknown,
    subscription: r['subscription'] == 1,
    terms: r['terms'] as String?,
  );

  static DateTime? _time(Object? ms) =>
      ms is int ? DateTime.fromMillisecondsSinceEpoch(ms, isUtc: true) : null;

  static T? _byName<T extends Enum>(List<T> values, Object? name) {
    for (final v in values) {
      if (v.name == name) return v;
    }
    return null;
  }
}
