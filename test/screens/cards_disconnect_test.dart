import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:google_fonts/google_fonts.dart';
import 'package:material_ui/material_ui.dart';
import 'package:sqflite_common_ffi/sqflite_ffi.dart';
import 'package:swipewise/api/bank_client.dart';
import 'package:swipewise/api/database_helper.dart';
import 'package:swipewise/api/data_repository.dart';
import 'package:swipewise/api/types.dart';
import 'package:swipewise/models/card.dart';
import 'package:swipewise/providers/auth_provider.dart';
import 'package:swipewise/providers/data_providers.dart';
import 'package:swipewise/providers/entitlement_provider.dart';
import 'package:swipewise/screens/cards/cards_screen.dart';
import 'package:swipewise/theme/app_theme.dart';

import '../support/entitlement_fakes.dart';

CardSummary _bank(String id, String member) => CardSummary(
  cardId: id,
  source: 'bank',
  provider: 'Chase',
  name: 'Card $id',
  institutionId: 'chase',
  memberId: member,
  accountType: 'CREDIT_CARD',
  txCount: 0,
  balance: 0,
);

BankConnectionRow _conn(String member, String created) => BankConnectionRow(
  userInstitutionId: member,
  userId: 'u1',
  institutionId: 'chase',
  institutionName: 'Chase',
  createdAt: created,
  lastSyncStatus: 'ok',
);

/// Two logins at one bank are two sections; Disconnect on one of them must
/// remove that login alone — at the aggregator and locally.
void main() {
  setUpAll(() {
    GoogleFonts.config.allowRuntimeFetching = false;
    sqfliteFfiInit();
  });

  // Settings notifiers read the real database; the code under test does not.
  setUp(() {
    DatabaseHelper.setTestDatabaseFactory(
      () => databaseFactoryFfi.openDatabase(
        inMemoryDatabasePath,
        options: OpenDatabaseOptions(
          version: 1,
          onCreate: (db, _) => DatabaseHelper.bootstrapSchema(db),
        ),
      ),
    );
  });

  tearDown(() async {
    await (await DatabaseHelper().database).close();
    DatabaseHelper.setTestDatabaseFactory(null);
  });

  testWidgets(
    'without a Google session Disconnect says to sign in, and removes nothing',
    (tester) async {
      tester.view.physicalSize = const Size(900, 3000);
      tester.view.devicePixelRatio = 1;
      addTearDown(tester.view.reset);
      final client = _Client();
      final repo = _Repo();
      await tester.pumpWidget(
        ProviderScope(
          overrides: [
            authProvider.overrideWith(_SessionEnded.new),
            proEntitlementProvider.overrideWith(ProUser.new),
            bankClientProvider.overrideWithValue(client),
            dataRepositoryProvider.overrideWithValue(repo),
            cardsProvider.overrideWith(
              (ref) async => [_bank('a', 'm1'), _bank('b', 'm2')],
            ),
            bankConnectionsByInstitutionIdProvider.overrideWith(
              (ref) async => {
                'chase': [_conn('m1', '2026-01-01'), _conn('m2', '2026-03-01')],
              },
            ),
          ],
          child: MaterialApp(
            theme: darkTheme(),
            home: const Scaffold(body: CardsScreen()),
          ),
        ),
      );
      await tester.pumpAndSettle();

      await tester.tap(find.text('Automatic 2 · 1 card'));
      await tester.pumpAndSettle();
      await tester.tap(find.text('Disconnect'));
      await tester.pumpAndSettle();
      expect(find.textContaining('Sign in from Profile first'), findsOneWidget);
      expect(
        find.text('Disconnect'),
        findsNothing,
        reason: 'an open sheet would cover the message',
      );
      expect(find.byType(AlertDialog), findsNothing);
      expect(client.deleted, isEmpty);
      expect(repo.deleted, isEmpty);
    },
  );

  testWidgets('Disconnect on the second login removes only that login', (
    tester,
  ) async {
    tester.view.physicalSize = const Size(900, 3000);
    tester.view.devicePixelRatio = 1;
    addTearDown(tester.view.reset);
    final client = _Client();
    final repo = _Repo();
    await tester.pumpWidget(
      ProviderScope(
        overrides: [
          authProvider.overrideWith(_SignedIn.new),
          proEntitlementProvider.overrideWith(ProUser.new),
          bankClientProvider.overrideWithValue(client),
          dataRepositoryProvider.overrideWithValue(repo),
          cardsProvider.overrideWith(
            (ref) async => [_bank('a', 'm1'), _bank('b', 'm2')],
          ),
          bankConnectionsByInstitutionIdProvider.overrideWith(
            (ref) async => {
              'chase': [_conn('m1', '2026-01-01'), _conn('m2', '2026-03-01')],
            },
          ),
        ],
        child: MaterialApp(
          theme: darkTheme(),
          home: const Scaffold(body: CardsScreen()),
        ),
      ),
    );
    await tester.pumpAndSettle();

    await tester.tap(find.text('Automatic 2 · 1 card'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('Disconnect'));
    // The sheet's button spins while its future (dialog included) runs, so
    // the tree never settles here.
    await tester.pump(const Duration(milliseconds: 500));
    expect(find.text('Disconnect Chase?'), findsOneWidget);
    // The dialog's confirm button, not the sheet's.
    await tester.tap(
      find.descendant(
        of: find.byType(AlertDialog),
        matching: find.text('Disconnect'),
      ),
    );
    await tester.pumpAndSettle();

    expect(client.deleted, ['m2']);
    expect(repo.deleted, ['m2']);
    expect(find.text('Disconnected Chase'), findsOneWidget);
  });
}

class _Client implements BankClient {
  final deleted = <String>[];
  @override
  Future<String> resolveCustomerId() async => 'me';
  @override
  Future<void> deleteMember({
    required String customerId,
    required String memberId,
  }) async => deleted.add(memberId);
  @override
  dynamic noSuchMethod(Invocation invocation) => super.noSuchMethod(invocation);
}

class _Repo implements DataRepository {
  final deleted = <String>[];
  @override
  Future<void> deleteMemberData({
    required String userId,
    required String userInstitutionId,
  }) async => deleted.add(userInstitutionId);
  @override
  dynamic noSuchMethod(Invocation invocation) => super.noSuchMethod(invocation);
}

class _SignedIn extends AuthNotifier {
  @override
  AuthState build() =>
      AuthState(isLoggedIn: true, userId: 'u1', email: 'u1@example.com');
}

class _SessionEnded extends AuthNotifier {
  @override
  AuthState build() => AuthState(
    isLoggedIn: true,
    userId: 'u1',
    email: 'u1@example.com',
    needsSignIn: true,
  );
}
