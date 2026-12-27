import 'package:flutter/services.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:google_fonts/google_fonts.dart';
import 'package:material_ui/material_ui.dart';
import 'package:swipewise/api/data_repository.dart';
import 'package:swipewise/nearby/geofence_channel.dart';
import 'package:swipewise/providers/auth_provider.dart';
import 'package:swipewise/providers/data_providers.dart';
import 'package:swipewise/screens/disambiguation_sheet.dart';
import 'package:swipewise/theme/app_theme.dart';

class _PickRepo implements DataRepository {
  final picked = <String>[];
  bool fail = false;
  @override
  Future<int> recordStorePick(String userId, String merchantId) async {
    if (fail) throw StateError('db locked');
    picked.add(merchantId);
    return 42;
  }

  @override
  dynamic noSuchMethod(Invocation invocation) => super.noSuchMethod(invocation);
}

void main() {
  setUpAll(() => GoogleFonts.config.allowRuntimeFetching = false);
  const options = [
    PendingMerchantOption(
      merchantId: 'first',
      name: 'First choice',
      category: 'Dining',
    ),
    PendingMerchantOption(
      merchantId: 'second',
      name: 'Second choice',
      category: 'Dining',
    ),
  ];

  Future<List<MethodCall>> pickSecond(
    WidgetTester tester,
    DataRepository repo,
  ) async {
    final calls = <MethodCall>[];
    const channel = MethodChannel('com.appsoflife/geofence');
    tester.binding.defaultBinaryMessenger.setMockMethodCallHandler(channel, (
      call,
    ) async {
      calls.add(call);
      return null;
    });
    addTearDown(
      () => tester.binding.defaultBinaryMessenger.setMockMethodCallHandler(
        channel,
        null,
      ),
    );
    await tester.pumpWidget(
      ProviderScope(
        overrides: [
          sessionProvider.overrideWithValue(
            Session.from(AuthState(isLoggedIn: true, userId: 'u')),
          ),
          dataRepositoryProvider.overrideWithValue(repo),
        ],
        child: MaterialApp(
          theme: darkTheme(),
          home: Builder(
            builder: (context) => TextButton(
              onPressed: () => showDisambiguationSheet(
                context,
                // No category: the tap opens no ranking sheet.
                options: const [
                  PendingMerchantOption(merchantId: 'first', name: 'First'),
                  PendingMerchantOption(merchantId: 'second', name: 'Second'),
                ],
              ),
              child: const Text('open'),
            ),
          ),
        ),
      ),
    );
    await tester.tap(find.text('open'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('Second'));
    await tester.pumpAndSettle();
    return calls;
  }

  testWidgets('a pick updates the stored fences at once, without '
      're-registering', (tester) async {
    final repo = _PickRepo();
    final calls = await pickSecond(tester, repo);
    expect(repo.picked, ['second']);
    expect(calls.map((c) => c.method), ['updateOption']);
    expect(calls.single.arguments, {
      'user_id': 'u',
      'merchant_id': 'second',
      'picked_at': 42,
    });
  });

  testWidgets('a pick that fails to save raises no uncaught error', (
    tester,
  ) async {
    final calls = await pickSecond(tester, _PickRepo()..fail = true);
    expect(calls, isEmpty);
    expect(tester.takeException(), isNull);
  });

  testWidgets('Not listed closes the sheet asking for all nearby stores, '
      'and picks nothing', (tester) async {
    final repo = _PickRepo();
    bool? result;
    await tester.pumpWidget(
      ProviderScope(
        overrides: [dataRepositoryProvider.overrideWithValue(repo)],
        child: MaterialApp(
          theme: darkTheme(),
          home: Builder(
            builder: (context) => TextButton(
              onPressed: () async => result = await showDisambiguationSheet(
                context,
                options: options,
              ),
              child: const Text('open'),
            ),
          ),
        ),
      ),
    );
    await tester.tap(find.text('open'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('Not listed? See all nearby stores'));
    await tester.pumpAndSettle();
    expect(result, isTrue);
    expect(repo.picked, isEmpty);
    expect(find.text('First choice'), findsNothing);
  });

  testWidgets('points show as "x", cash and older alerts as "%"', (
    tester,
  ) async {
    final fromAlert = [
      for (final currency in ['POINTS', 'USD', null])
        PendingMerchantOption.fromJson({
          'merchant_id': '$currency',
          'name': 'Store $currency',
          'best_card_name': 'Card $currency',
          'best_rate': 4.0,
          'best_currency': ?currency,
        }),
    ];
    expect(fromAlert.first.toJson()['best_currency'], 'POINTS');
    await tester.pumpWidget(
      MaterialApp(
        theme: darkTheme(),
        home: Builder(
          builder: (context) => TextButton(
            onPressed: () =>
                showDisambiguationSheet(context, options: fromAlert),
            child: const Text('open'),
          ),
        ),
      ),
    );
    await tester.tap(find.text('open'));
    await tester.pumpAndSettle();
    expect(find.text('Best: Card POINTS · 4x'), findsOneWidget);
    expect(find.text('Best: Card USD · 4%'), findsOneWidget);
    expect(find.text('Best: Card null · 4%'), findsOneWidget);
  });

  testWidgets('a store that takes none of the cards says so', (tester) async {
    tester.view.physicalSize = const Size(360, 740);
    tester.view.devicePixelRatio = 1;
    addTearDown(tester.view.reset);
    final option = PendingMerchantOption.fromJson({
      'merchant_id': 'm',
      'name': 'Store',
      'category': 'Wholesale',
      'no_card_reason': 'Costco takes Mastercard only',
    });
    expect(
      PendingMerchantOption.fromJson(option.toJson()).noCardReason,
      'Costco takes Mastercard only',
    );
    await tester.pumpWidget(
      MaterialApp(
        theme: darkTheme(),
        home: Builder(
          builder: (context) => TextButton(
            onPressed: () =>
                showDisambiguationSheet(context, options: [option]),
            child: const Text('open'),
          ),
        ),
      ),
    );
    await tester.tap(find.text('open'));
    await tester.pumpAndSettle();
    expect(
      find.text('Wholesale · Costco takes Mastercard only'),
      findsOneWidget,
    );
  });

  testWidgets('a card that costs more than it earns is not called best', (
    tester,
  ) async {
    tester.view.physicalSize = const Size(360, 740);
    tester.view.devicePixelRatio = 1;
    addTearDown(tester.view.reset);
    // As native sends them; an alert from an older version has no cost.
    final fromAlert = [
      for (final (rate, cost) in [
        (1.0, 1.5),
        (1.0, null),
        (null, 0.0),
        (null, null),
      ])
        PendingMerchantOption.fromJson({
          'merchant_id': '$rate $cost',
          'name': 'Store $rate $cost',
          'best_card_name': 'Card',
          'best_rate': ?rate,
          'best_cost': ?cost,
        }),
    ];
    expect(fromAlert.map((o) => o.toJson()['best_cost']), [1.5, null, 0, null]);
    await tester.pumpWidget(
      MaterialApp(
        theme: darkTheme(),
        home: Builder(
          builder: (context) => TextButton(
            onPressed: () =>
                showDisambiguationSheet(context, options: fromAlert),
            child: const Text('open'),
          ),
        ),
      ),
    );
    await tester.tap(find.text('open'));
    await tester.pumpAndSettle();
    expect(find.text('Lowest cost: Card · 1.5% after fees'), findsOneWidget);
    expect(find.text('Best: Card · 1%'), findsOneWidget);
    expect(find.text('No foreign fee: Card'), findsOneWidget);
    expect(find.text('Card · value unknown'), findsOneWidget);
  });

  for (final confidence in PendingMerchantConfidence.values) {
    testWidgets(
      'cluster sheet retains ${confidence.name} confidence without selecting a store',
      (tester) async {
        tester.view.physicalSize = const Size(360, 740);
        tester.view.devicePixelRatio = 1;
        addTearDown(tester.view.reset);
        await tester.pumpWidget(
          ProviderScope(
            child: MaterialApp(
              theme: darkTheme(),
              home: Builder(
                builder: (context) => TextButton(
                  onPressed: () => showDisambiguationSheet(
                    context,
                    options: options,
                    confidence: confidence,
                  ),
                  child: const Text('open'),
                ),
              ),
            ),
          ),
        );
        await tester.tap(find.text('open'));
        await tester.pumpAndSettle();

        final uncertain = confidence != PendingMerchantConfidence.resolved;
        expect(
          find.text(
            uncertain
                ? 'Nearby choices — location uncertain'
                : 'You may be at one of these',
          ),
          findsOneWidget,
        );
        expect(find.text('First choice'), findsOneWidget);
        expect(find.text('Second choice'), findsOneWidget);
        expect(find.text('Nearby card advice'), findsNothing);
      },
    );
  }
}
