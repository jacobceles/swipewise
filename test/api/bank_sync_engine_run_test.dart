import 'package:flutter_test/flutter_test.dart';
import 'package:sqflite_common_ffi/sqflite_ffi.dart';
import 'package:swipewise/api/bank_client.dart';
import 'package:swipewise/api/data_repository.dart';
import 'package:swipewise/api/database_helper.dart';
import 'package:swipewise/sync/bank_sync_engine.dart';

/// Pins which local bank data a full [BankSyncEngine.run] may delete. The
/// drop pass removes a bank's connection, cards and transactions, so it may
/// only act on members genuinely absent from a complete Members listing.
///
/// Every stored connection is `last_sync_status='failed'` so the per-member
/// sync skips it with no network calls — these tests exercise only the
/// listing / dedupe / drop logic.
void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  sqfliteFfiInit();

  const userId = 'u1';

  setUp(() async {
    DatabaseHelper.setTestDatabaseFactory(() async {
      return databaseFactoryFfi.openDatabase(
        inMemoryDatabasePath,
        options: OpenDatabaseOptions(
          version: 1,
          onConfigure: DatabaseHelper.configureForTesting,
          onCreate: (db, _) => DatabaseHelper.bootstrapSchema(db),
        ),
      );
    });
    final db = await DatabaseHelper().database;
    await db.insert('users', {'id': userId, 'identifier': 'u1@test'});
  });

  tearDown(() async {
    final db = await DatabaseHelper().database;
    await db.close();
    DatabaseHelper.setTestDatabaseFactory(null);
  });

  /// A long-standing bank link with one card and one transaction.
  Future<void> seedBank({
    required String mid,
    required String iid,
    required String? name,
  }) async {
    final db = await DatabaseHelper().database;
    await db.insert('bank_connections', {
      'user_institution_id': mid,
      'user_id': userId,
      'member_id': mid,
      'institution_id': iid,
      'institution_name': name,
      'last_synced_at': '2020-01-02 00:00:00',
      'last_sync_status': 'failed',
      'created_at': '2020-01-01 00:00:00',
    });
    final cardId = 'bank:$iid:1234:card';
    await db.insert('cards', {
      'id': cardId,
      'user_id': userId,
      'source': 'bank',
      'name': 'Card',
      'last_four': '1234',
      'institution_id': iid,
    });
    await db.insert('transactions', {
      'id': '$cardId:tx',
      'user_id': userId,
      'card_id': cardId,
      'amount': 10.0,
    });
  }

  Future<int> count(String table) async {
    final db = await DatabaseHelper().database;
    final rows = await db.rawQuery('SELECT COUNT(*) AS n FROM $table');
    return rows.first['n'] as int;
  }

  Future<Set<String>> connectionIds() async {
    final rows = await (await DatabaseHelper().database).query(
      'bank_connections',
    );
    return {for (final r in rows) r['user_institution_id'] as String};
  }

  Future<void> run(_FakeBankClient client) => BankSyncEngine(
    DataRepository(),
    client,
  ).run(userId: userId, bankCustomerId: 'c', firstSyncCompleted: true);

  // Old enough that orphan cleanup (2h window) never targets it.
  Map<String, String> member(String mid, String iid, {String? modified}) => {
    'MemberID': mid,
    'InstitutionID': iid,
    'LastModified': modified ?? '2020-01-01T00:00:00Z',
  };

  group('drop pass', () {
    test('drops a member genuinely absent from a complete listing', () async {
      await seedBank(mid: 'm1', iid: 'i1', name: 'Bank One');
      await seedBank(mid: 'm2', iid: 'i2', name: 'Bank Two');
      await run(
        _FakeBankClient(
          members: [member('m1', 'i1')],
          institutions: {'i1': 'Bank One'},
        ),
      );
      expect(await connectionIds(), {'m1'});
      expect(await count('cards'), 1);
    });

    test('keeps a listed member whose institution lookup failed', () async {
      // Stored row has no name to fall back on, so the member can't be
      // resolved this sync — it is still listed, so it must not be dropped.
      await seedBank(mid: 'm1', iid: 'i1', name: null);
      await run(_FakeBankClient(members: [member('m1', 'i1')]));
      expect(await connectionIds(), {'m1'});
      expect(await count('cards'), 1);
      expect(await count('transactions'), 1);
    });

    test(
      'skips the whole drop pass when any member could not be resolved',
      () async {
        // Re-link: m2 replaces m1 at the same bank but its lookup failed and
        // it has no stored row yet. Dropping m1 would wipe the bank's cards
        // and the frozen transaction archive m2 is about to inherit.
        await seedBank(mid: 'm1', iid: 'i1', name: 'Bank One');
        await run(_FakeBankClient(members: [member('m2', 'i1')]));
        expect(await connectionIds(), {'m1'});
        expect(await count('cards'), 1);
        expect(await count('transactions'), 1);
      },
    );

    test('an empty 2xx members body is a protocol error, not "no banks"', () {
      expect(
        () => BankClient.membersFromResponse(null, 'v2/customers/c/members'),
        throwsA(isA<SophtronProtocolException>()),
      );
      expect(
        BankClient.membersFromResponse(const [], 'v2/customers/c/members'),
        isEmpty,
      );
    });
  });

  group('member dedupe', () {
    test('two logins at the same-named bank both keep their data', () async {
      await seedBank(mid: 'm1', iid: 'i1', name: 'Chase');
      await seedBank(mid: 'm2', iid: 'i2', name: 'Chase Bank');
      final client = _FakeBankClient(
        members: [
          member('m1', 'i1', modified: '2020-01-01T00:00:00Z'),
          member('m2', 'i2', modified: '2020-02-01T00:00:00Z'),
        ],
        institutions: {'i1': 'Chase', 'i2': 'Chase Bank'},
      );
      await run(client);
      expect(await connectionIds(), {'m1', 'm2'});
      expect(await count('cards'), 2);
      expect(await count('transactions'), 2);
      expect(client.deleted, isEmpty);
    });

    test('a re-link of the same login keeps only the newest', () async {
      await seedBank(mid: 'm1', iid: 'i1', name: 'Chase');
      final db = await DatabaseHelper().database;
      await db.insert('bank_connections', {
        'user_institution_id': 'm2',
        'user_id': userId,
        'member_id': 'm2',
        'institution_id': 'i1',
        'institution_name': 'Chase',
        'last_sync_status': 'failed',
        'created_at': '2020-01-01 00:00:00',
      });
      final client = _FakeBankClient(
        members: [
          member('m1', 'i1', modified: '2020-01-01T00:00:00Z'),
          member('m2', 'i1', modified: '2020-02-01T00:00:00Z'),
        ],
        institutions: {'i1': 'Chase'},
        accounts: {
          'm1': [account('a1', '1111', 'Sapphire')],
          'm2': [account('a9', '1111', 'Sapphire')],
        },
      );
      await run(client);
      expect(client.deleted, ['m1']);
      expect(await connectionIds(), {'m2'});
      // The bank is still linked, so its cards and history stay.
      expect(await count('cards'), 1);
      expect(await count('transactions'), 1);
    });

    for (final (label, accounts) in [
      (
        'different accounts',
        {
          'm1': [account('a1', '1111', 'Personal')],
          'm2': [account('b1', '2222', 'Business')],
        },
      ),
      ('accounts that could not be read', <String, List<Object>>{}),
    ]) {
      test('two logins at one InstitutionID with $label both stay', () async {
        await seedBank(mid: 'm1', iid: 'i1', name: 'Chase');
        final db = await DatabaseHelper().database;
        await db.insert('bank_connections', {
          'user_institution_id': 'm2',
          'user_id': userId,
          'member_id': 'm2',
          'institution_id': 'i1',
          'institution_name': 'Chase',
          'last_sync_status': 'failed',
          'created_at': '2020-01-01 00:00:00',
        });
        final client = _FakeBankClient(
          members: [
            member('m1', 'i1', modified: '2020-01-01T00:00:00Z'),
            member('m2', 'i1', modified: '2020-02-01T00:00:00Z'),
          ],
          institutions: {'i1': 'Chase'},
          accounts: accounts,
        );
        await run(client);
        expect(client.deleted, isEmpty);
        expect(await connectionIds(), {'m1', 'm2'});
        expect(await count('cards'), 1);
      });
    }
  });
}

/// One FDX account entry as `getMemberAccountsV3` returns it.
Map<String, Object> account(String id, String last4, String name) => {
  'depositAccount': {
    'accountId': id,
    'accountNumberDisplay': 'xxxx$last4',
    'accountType': 'Credit_Card',
    'nickname': name,
  },
};

class _FakeBankClient extends BankClient {
  _FakeBankClient({
    required this.members,
    this.institutions = const {},
    this.accounts = const {},
  });

  final List<dynamic> members;

  /// InstitutionID → name. A missing id fails the lookup.
  final Map<String, String> institutions;
  final deleted = <String>[];

  /// MemberID → its accounts. A missing member fails the read.
  final Map<String, List<Object>> accounts;

  @override
  Future<List<dynamic>> getMemberAccountsV3({
    required String customerId,
    required String memberId,
  }) async {
    final a = accounts[memberId];
    if (a == null) {
      throw SophtronProtocolException(path: 'accounts', reason: 'failed');
    }
    return a;
  }

  @override
  Future<String> resolveCustomerId(String uniqueId) async => 'c';

  @override
  Future<List<dynamic>> getMembersV2(String customerId) async => members;

  @override
  Future<Map<String, dynamic>?> getInstitutionByID(String institutionId) async {
    final name = institutions[institutionId];
    if (name == null) {
      throw SophtronProtocolException(path: 'inst', reason: 'lookup failed');
    }
    return {'InstitutionName': name};
  }

  @override
  Future<void> deleteMember({
    required String customerId,
    required String memberId,
  }) async => deleted.add(memberId);
}
