import 'dart:convert';
import 'dart:math';

import 'package:sqflite/sqflite.dart';

import '../api/database_helper.dart';
import 'offer_models.dart';

/// Reads and writes the bank-offer tables.
class OfferRepository {
  OfferRepository([DatabaseHelper? helper])
    : _dbHelper = helper ?? DatabaseHelper();

  final DatabaseHelper _dbHelper;

  static const _content = [
    'offer_bank_cards',
    'bank_offers',
    'bank_offer_status',
  ];
  static const _copies = 'offer_copies';
  static const _ofLogin = 'user_id = ? AND connection_id = ?';

  Future<List<OfferConnection>> connections(String userId) async {
    final rows = await (await _dbHelper.database).query(
      'offer_connections',
      where: 'user_id = ?',
      whereArgs: [userId],
    );
    return [
      for (final r in rows)
        if (OfferLogin.byId(r['connection_id'] as String) case final login?)
          OfferConnection(
            login: login,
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

  /// A login of [bank] to connect: the first, else one that was never
  /// connected or not any more, else a new one.
  Future<OfferLogin> freeLogin(String userId, OfferBank bank) async {
    final known = [
      for (final c in await connections(userId))
        if (c.bank == bank) c,
    ];
    final first = OfferLogin.first(bank);
    if (!known.any((c) => c.login == first && c.isConnected)) return first;
    return known.where((c) => !c.isConnected).firstOrNull?.login ??
        OfferLogin.other(bank, _random(6));
  }

  static String _random(int length) {
    final random = Random.secure();
    return [
      for (var i = 0; i < length; i++) random.nextInt(16).toRadixString(16),
    ].join();
  }

  /// The profile this phone signs in with for [login], made on first use. Random,
  /// so it says nothing about the account and survives a guest signing in.
  Future<String> profileFor(String userId, OfferLogin login) async {
    final db = await _dbHelper.database;
    return db.transaction((txn) async {
      final rows = await txn.query(
        'offer_connections',
        columns: ['profile'],
        where: _ofLogin,
        whereArgs: [userId, login.id],
      );
      final known = rows.firstOrNull?['profile'] as String?;
      if (known != null) return known;
      final made = 'offers_${_random(16)}';
      if (rows.isEmpty) {
        await txn.insert('offer_connections', {
          'user_id': userId,
          'connection_id': login.id,
          'profile': made,
        });
      } else {
        await txn.update(
          'offer_connections',
          {'profile': made},
          where: _ofLogin,
          whereArgs: [userId, login.id],
        );
      }
      return made;
    });
  }

  /// The next sync starts with a new sign-in. The old one is erased with the
  /// profiles that nobody uses.
  Future<void> forgetSignIn(String userId, OfferLogin login) async =>
      (await _dbHelper.database).update(
        'offer_connections',
        {'profile': null},
        where: _ofLogin,
        whereArgs: [userId, login.id],
      );

  /// The profiles of everyone in the database.
  Future<List<String>> profilesInUse() async => [
    for (final r in await (await _dbHelper.database).query(
      'offer_connections',
      columns: ['profile'],
      where: 'profile IS NOT NULL',
    ))
      r['profile']! as String,
  ];

  Future<List<OfferBankCard>> bankCards(String userId, OfferLogin login) async {
    final rows = await (await _dbHelper.database).query(
      'offer_bank_cards',
      where: _ofLogin,
      whereArgs: [userId, login.id],
      orderBy: 'rowid',
    );
    return [for (final r in rows) _card(login.bank, r)];
  }

  /// The cards of every connected login.
  Future<Map<OfferLogin, List<OfferBankCard>>> cardsByLogin(
    String userId,
  ) async => {
    for (final c in await connections(userId))
      if (c.isConnected) c.login: await bankCards(userId, c.login),
  };

  Future<void> saveBankCards(
    String userId,
    OfferLogin login,
    List<OfferBankCard> cards,
  ) async {
    final db = await _dbHelper.database;
    await db.transaction((txn) async {
      for (final c in cards) {
        await txn.insert('offer_bank_cards', {
          'user_id': userId,
          'connection_id': login.id,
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
    OfferLogin login,
    String bankCardId,
    List<({BankOffer offer, OfferState state})> read, {
    required bool complete,
    Set<String> used = const {},
  }) async {
    final db = await _dbHelper.database;
    await db.transaction((txn) async {
      final args = [userId, login.id, bankCardId];
      final before = {
        for (final r in await txn.query(
          'bank_offer_status',
          where: '$_ofLogin AND bank_card_id = ?',
          whereArgs: args,
        ))
          r['offer_id'] as String: r,
      };
      for (final (:offer, :state) in read) {
        await txn.insert('bank_offers', {
          'user_id': userId,
          'connection_id': login.id,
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
          'connection_id': login.id,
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
          where: '$_ofLogin AND bank_card_id = ? AND offer_id = ?',
          whereArgs: [...args, gone],
        );
      }
      await _dropOrphans(txn, userId, login);
    });
  }

  /// Forgets the bank's cards that are not [bankCardIds] any more, and what was
  /// on them. The person's answers for [kAllBankCards] stay.
  Future<void> keepBankCards(
    String userId,
    OfferLogin login,
    Set<String> bankCardIds,
  ) async {
    final db = await _dbHelper.database;
    await db.transaction((txn) async {
      final gone =
          '$_ofLogin AND bank_card_id NOT IN '
          '(${List.filled(bankCardIds.length, '?').join(', ')})';
      final args = [userId, login.id, ...bankCardIds];
      await txn.delete('bank_offer_status', where: gone, whereArgs: args);
      await txn.delete(
        'offer_bank_cards',
        where: "$gone AND bank_card_id NOT LIKE '$kAllBankCards%'",
        whereArgs: args,
      );
      await _dropOrphans(txn, userId, login);
    });
  }

  /// What the bank says was used. [exhausted] = no uses left.
  Future<void> saveUse(
    String userId,
    OfferLogin login,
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
    where: '$_ofLogin AND bank_card_id = ? AND offer_id = ?',
    whereArgs: [userId, login.id, bankCardId, offerId],
  );

  /// On every login of the offer's bank: it is one offer to the person.
  Future<void> setUsedByUser(
    String userId,
    BankOffer offer, {
    required bool used,
  }) async => (await _dbHelper.database).update(
    'bank_offer_status',
    {'used_by_user': used ? 1 : 0},
    where:
        'user_id = ? AND offer_id = ? '
        "AND (connection_id = ? OR connection_id LIKE ? || ':%')",
    whereArgs: [userId, offer.id, offer.bank.id, offer.bank.id],
  );

  /// Every current offer with its cards, soonest end first: of one [login], or
  /// of all of them. An offer that two logins of a bank have is one offer.
  Future<List<OfferWithCards>> offers(
    String userId, {
    OfferLogin? login,
    DateTime? now,
  }) async {
    final db = await _dbHelper.database;
    final where = login == null ? 'user_id = ?' : _ofLogin;
    final args = [userId, ?login?.id];
    final cards = await db.query(
      'offer_bank_cards',
      where: where,
      whereArgs: args,
      orderBy: 'rowid',
    );
    final statuses = await db.query(
      'bank_offer_status',
      where: where,
      whereArgs: args,
    );
    final offers = await db.query(
      'bank_offers',
      where: where,
      whereArgs: args,
      orderBy: 'ends_at IS NULL, ends_at, store COLLATE NOCASE',
    );
    final cardsOf = <String, List<OfferBankCard>>{};
    for (final r in cards) {
      final of = r['connection_id'] as String;
      final bank = OfferLogin.byId(of)?.bank;
      if (bank != null) (cardsOf[of] ??= []).add(_card(bank, r));
    }
    final statusOf = <(String, String), List<Map<String, Object?>>>{};
    for (final r in statuses) {
      final key = (r['connection_id'] as String, r['offer_id'] as String);
      (statusOf[key] ??= []).add(r);
    }
    final at = now ?? DateTime.now();
    final found = <(OfferBank, String), OfferWithCards>{};
    for (final r in offers) {
      final of = OfferLogin.byId(r['connection_id'] as String);
      if (of == null) continue;
      final offer = _offer(of.bank, r);
      if (!offer.isCurrentAt(at)) continue;
      final here = [
        for (final s in statusOf[(of.id, offer.id)] ?? const [])
          ..._onCards(_status(of, s), cardsOf[of.id] ?? const []),
      ];
      found.update(
        (of.bank, offer.id),
        (o) => OfferWithCards(o.offer, [...o.cards, ...here]),
        ifAbsent: () => OfferWithCards(offer, here),
      );
    }
    return found.values.toList();
  }

  /// [status] with the bank card it is for. One for all cards of a login comes
  /// with each wallet card the person said is on it, or with null when nobody
  /// was asked.
  static List<({OfferStatus status, OfferBankCard? card})> _onCards(
    OfferStatus status,
    List<OfferBankCard> cards,
  ) {
    if (status.bankCardId != kAllBankCards) {
      return [
        (
          status: status,
          card: cards.where((c) => c.id == status.bankCardId).firstOrNull,
        ),
      ];
    }
    final on = cards.where((c) => c.walletCardId != null);
    return [
      for (final c in on) (status: status, card: c),
      if (on.isEmpty)
        (
          status: status,
          card: cards.isEmpty
              ? null
              // Asked, and it is a card that isn't in the wallet.
              : OfferBankCard(
                  bank: status.login.bank,
                  id: kAllBankCards,
                  label: '${status.login.bank.label} card',
                ),
        ),
    ];
  }

  /// Ends a run. A run that read nothing keeps the last good sync time.
  Future<void> finish(
    String userId,
    OfferLogin login,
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
      'WHERE $_ofLogin',
      [
        outcome.name, added, total, readAll ? 1 : 0, at, //
        readAll ? 1 : 0, at, readAll ? 1 : 0, userId, login.id,
      ],
    );
  }

  /// Forgets everything about [login] but that it was disconnected. Returns the
  /// WebView profile to delete.
  Future<String?> disconnect(
    String userId,
    OfferLogin login, {
    DateTime? now,
  }) async {
    final db = await _dbHelper.database;
    return db.transaction((txn) async {
      final args = [userId, login.id];
      final rows = await txn.query(
        'offer_connections',
        where: _ofLogin,
        whereArgs: args,
      );
      for (final table in [..._content, _copies]) {
        await txn.delete(table, where: _ofLogin, whereArgs: args);
      }
      await txn.insert('offer_connections', {
        'user_id': userId,
        'connection_id': login.id,
        'disconnected_at': (now ?? DateTime.now()).millisecondsSinceEpoch,
      }, conflictAlgorithm: ConflictAlgorithm.replace);
      return rows.firstOrNull?['profile'] as String?;
    });
  }

  // --- Going back ----------------------------------------------------------

  static const _keptCopies = 5;

  /// Keeps the list of [login] as the last sync left it, before a new one
  /// replaces it. At most one a day: a second sync on the day a bank's page
  /// broke must not push out a good list. Without the long terms.
  Future<void> keepCopy(String userId, OfferLogin login) async {
    final db = await _dbHelper.database;
    await db.transaction((txn) async {
      final args = [userId, login.id];
      final synced = (await txn.query(
        'offer_connections',
        columns: ['last_synced_at'],
        where: _ofLogin,
        whereArgs: args,
      )).firstOrNull?['last_synced_at'];
      if (synced is! int) return;
      final kept = [
        for (final r in await txn.query(
          _copies,
          columns: ['synced_at'],
          where: _ofLogin,
          whereArgs: args,
          orderBy: 'synced_at DESC',
        ))
          r['synced_at']! as int,
      ];
      const day = Duration.millisecondsPerDay;
      if (kept.isNotEmpty && synced - kept.first < day) return;
      await txn.insert(_copies, {
        'user_id': userId,
        'connection_id': login.id,
        'synced_at': synced,
        'content': jsonEncode({
          for (final table in _content)
            table: [
              for (final r in await txn.query(
                table,
                where: _ofLogin,
                whereArgs: args,
              ))
                {...r}
                  ..remove('user_id')
                  ..remove('connection_id')
                  ..remove('terms'),
            ],
        }),
      });
      for (final old in kept.skip(_keptCopies - 1)) {
        await txn.delete(
          _copies,
          where: '$_ofLogin AND synced_at = ?',
          whereArgs: [...args, old],
        );
      }
    });
  }

  /// Takes back what the syncs of [bank] between two times saved, when its
  /// page had changed and the app read it wrongly: each login gets the last
  /// list from before, or none. What the person marked as used stays marked.
  /// Returns whether anything changed; a second call changes nothing.
  Future<bool> undoSyncs(
    String userId,
    OfferBank bank, {
    required DateTime from,
    required DateTime until,
  }) async {
    var changed = false;
    for (final c in await connections(userId)) {
      if (c.bank == bank && await _goBack(userId, c.login, from, until)) {
        changed = true;
      }
    }
    return changed;
  }

  Future<bool> _goBack(
    String userId,
    OfferLogin login,
    DateTime before,
    DateTime until,
  ) async {
    final db = await _dbHelper.database;
    return db.transaction((txn) async {
      final args = [userId, login.id];
      // Asked in here, so that a second call at the same time finds it done.
      final bad = await txn.query(
        'offer_connections',
        columns: ['connection_id'],
        where: '$_ofLogin AND last_synced_at >= ? AND last_synced_at < ?',
        whereArgs: [
          ...args,
          before.millisecondsSinceEpoch,
          until.millisecondsSinceEpoch,
        ],
      );
      if (bad.isEmpty) return false;
      final copy = (await txn.query(
        _copies,
        where: '$_ofLogin AND synced_at < ?',
        whereArgs: [...args, before.millisecondsSinceEpoch],
        orderBy: 'synced_at DESC',
        limit: 1,
      )).firstOrNull;
      final marked = {
        for (final r in await txn.query(
          'bank_offer_status',
          columns: ['offer_id', 'bank_card_id'],
          where: '$_ofLogin AND used_by_user = 1',
          whereArgs: args,
        ))
          (r['offer_id'], r['bank_card_id']),
      };
      final content = copy == null
          ? const <String, Object?>{}
          : jsonDecode(copy['content']! as String) as Map<String, Object?>;
      for (final table in _content) {
        await txn.delete(table, where: _ofLogin, whereArgs: args);
        for (final r in (content[table] as List? ?? const []).cast<Map>()) {
          await txn.insert(table, {
            ...r.cast<String, Object?>(),
            'user_id': userId,
            'connection_id': login.id,
            if (marked.contains((r['offer_id'], r['bank_card_id'])))
              'used_by_user': 1,
          });
        }
      }
      await txn.delete(
        _copies,
        where: '$_ofLogin AND synced_at >= ?',
        whereArgs: [
          ...args,
          copy?['synced_at'] ?? before.millisecondsSinceEpoch,
        ],
      );
      await txn.update(
        'offer_connections',
        {
          'last_synced_at': copy?['synced_at'],
          'last_outcome': OfferSyncOutcome.unreadable.name,
          'added_count': null,
          'total_count': null,
        },
        where: _ofLogin,
        whereArgs: args,
      );
      return true;
    });
  }

  static Future<void> _dropOrphans(
    Transaction txn,
    String userId,
    OfferLogin login,
  ) => txn.rawDelete(
    'DELETE FROM bank_offers WHERE $_ofLogin AND NOT EXISTS ('
    'SELECT 1 FROM bank_offer_status s WHERE s.user_id = bank_offers.user_id '
    'AND s.connection_id = bank_offers.connection_id '
    'AND s.offer_id = bank_offers.offer_id)',
    [userId, login.id],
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

  static OfferStatus _status(OfferLogin login, Map<String, Object?> r) =>
      OfferStatus(
        login: login,
        offerId: r['offer_id'] as String,
        bankCardId: r['bank_card_id'] as String,
        state: _byName(OfferState.values, r['state']) ?? OfferState.available,
        usedByUser: r['used_by_user'] == 1,
        usesCount: r['uses_count'] as int?,
        lastUsedOn: r['last_used_on'] as String?,
        lastUsedAmount: (r['last_used_amount'] as num?)?.toDouble(),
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
