import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:go_router/go_router.dart';
import 'package:google_fonts/google_fonts.dart';
import 'package:material_ui/material_ui.dart';
import 'package:sqflite_common_ffi/sqflite_ffi.dart';
import 'package:swipewise/providers/auth_provider.dart';
import 'package:swipewise/api/database_helper.dart';
import 'package:swipewise/api/types.dart';
import 'package:swipewise/models/card.dart';
import 'package:swipewise/providers/data_providers.dart';
import 'package:swipewise/providers/entitlement_provider.dart';
import 'package:swipewise/screens/cards/cards_screen.dart';
import 'package:swipewise/theme/app_theme.dart';

import '../support/entitlement_fakes.dart';

CardSummary _bank(String id, String member, {String inst = 'chase'}) =>
    CardSummary(
      cardId: id,
      source: 'bank',
      provider: 'Chase',
      name: 'Card $id',
      institutionId: inst,
      memberId: member,
      accountType: 'CREDIT_CARD',
      txCount: 0,
      balance: 0,
    );

CardSummary _manual(String id, {String? provider, String? inst}) => CardSummary(
  cardId: id,
  source: 'manual',
  provider: provider,
  name: 'Card $id',
  institutionId: inst,
  txCount: 0,
  balance: 0,
);

BankConnectionRow _conn(
  String member,
  String created, {
  String inst = 'chase',
}) => BankConnectionRow(
  userInstitutionId: member,
  userId: 'u1',
  institutionId: inst,
  institutionName: 'Chase',
  createdAt: created,
  lastSyncStatus: 'ok',
);

void main() {
  setUpAll(() {
    GoogleFonts.config.allowRuntimeFetching = false;
    sqfliteFfiInit();
  });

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

  Future<List<Uri>> pump(
    WidgetTester tester, {
    required List<CardSummary> cards,
    Map<String, List<BankConnectionRow>> conns = const {},
  }) async {
    tester.view.physicalSize = const Size(900, 3000);
    tester.view.devicePixelRatio = 1;
    addTearDown(tester.view.reset);
    final pushed = <Uri>[];
    final router = GoRouter(
      routes: [
        GoRoute(
          path: '/',
          builder: (_, _) => const Scaffold(body: CardsScreen()),
        ),
        GoRoute(
          path: '/add-bank',
          builder: (_, state) {
            pushed.add(state.uri);
            return const Scaffold(body: Text('add bank'));
          },
        ),
      ],
    );
    await tester.pumpWidget(
      ProviderScope(
        overrides: [
          authProvider.overrideWith(_SignedIn.new),
          cardsProvider.overrideWith((ref) async => cards),
          bankConnectionsByInstitutionIdProvider.overrideWith(
            (ref) async => conns,
          ),
          proEntitlementProvider.overrideWith(ProUser.new),
        ],
        child: MaterialApp.router(theme: darkTheme(), routerConfig: router),
      ),
    );
    await tester.pumpAndSettle();
    return pushed;
  }

  testWidgets('a linked bank: bank name, "Automatic · N cards"', (
    tester,
  ) async {
    await pump(
      tester,
      cards: [_bank('a', 'm1'), _bank('b', 'm1')],
      conns: {
        'chase': [_conn('m1', '2026-01-01')],
      },
    );
    expect(find.text('Chase'), findsOneWidget);
    expect(find.text('Automatic · 2 cards'), findsOneWidget);
  });

  testWidgets(
    'manual groups: issuer name without "(Manual)"; legacy "Manual"',
    (tester) async {
      await pump(
        tester,
        cards: [
          _manual('a', provider: 'amex', inst: 'manual:amex'),
          _manual('b'),
          _manual('c'),
        ],
      );
      expect(find.text('Manual · 1 card'), findsOneWidget);
      expect(find.text('Manual · 2 cards'), findsOneWidget);
      expect(find.textContaining('(Manual)'), findsNothing);
      expect(find.text('Manual'), findsOneWidget); // the legacy bucket's title
    },
  );

  testWidgets('two logins at one bank are two sections, oldest first', (
    tester,
  ) async {
    await pump(
      tester,
      cards: [_bank('a', 'm1'), _bank('b', 'm2'), _bank('c', 'm2')],
      conns: {
        'chase': [_conn('m1', '2026-01-01'), _conn('m2', '2026-03-01')],
      },
    );
    expect(find.text('Chase'), findsNWidgets(2));
    expect(find.text('Automatic · 1 card'), findsOneWidget);
    expect(find.text('Automatic 2 · 2 cards'), findsOneWidget);
    expect(
      tester.getTopLeft(find.text('Automatic · 1 card')).dy,
      lessThan(tester.getTopLeft(find.text('Automatic 2 · 2 cards')).dy),
    );
  });

  testWidgets('the second login\'s sheet reconnects that login only', (
    tester,
  ) async {
    final pushed = await pump(
      tester,
      cards: [_bank('a', 'm1'), _bank('b', 'm2')],
      conns: {
        'chase': [_conn('m1', '2026-01-01'), _conn('m2', '2026-03-01')],
      },
    );
    await tester.tap(find.text('Automatic 2 · 1 card'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('Reconnect'));
    await tester.pumpAndSettle();
    expect(pushed.single.queryParameters['institutionId'], 'chase');
    expect(pushed.single.queryParameters['memberId'], 'm2');
  });

  group('sectionKeyFor', () {
    final two = [_conn('m1', '1'), _conn('m2', '2')];

    test('one login: the institution, as before', () {
      expect(sectionKeyFor(_bank('a', 'm1'), [two.first]), 'chase');
      expect(sectionKeyFor(_bank('a', 'm1'), null), 'chase');
    });

    test('several logins: one section each', () {
      expect(sectionKeyFor(_bank('a', 'm1'), two), 'chase#m1');
      expect(sectionKeyFor(_bank('b', 'm2'), two), 'chase#m2');
    });

    test('unclaimed or gone-login cards join the oldest login', () {
      expect(sectionKeyFor(_bank('a', 'gone'), two), 'chase#m1');
      expect(
        sectionKeyFor(
          CardSummary(
            cardId: 'x',
            source: 'bank',
            name: 'x',
            institutionId: 'chase',
            txCount: 0,
            balance: 0,
          ),
          two,
        ),
        'chase#m1',
      );
    });

    test('manual cards never take a login', () {
      expect(
        sectionKeyFor(_manual('a', inst: 'manual:chase'), two),
        'manual:chase',
      );
      expect(sectionKeyFor(_manual('a'), two), manualSectionKey);
    });
  });
}

class _SignedIn extends AuthNotifier {
  @override
  AuthState build() =>
      AuthState(isLoggedIn: true, userId: 'u1', email: 'u1@example.com');
}
