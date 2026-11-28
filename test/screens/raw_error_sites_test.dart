import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:google_fonts/google_fonts.dart';
import 'package:material_ui/material_ui.dart';
import 'package:swipewise/providers/data_providers.dart';
import 'package:swipewise/screens/add_cards_screen.dart';
import 'package:swipewise/screens/subscriptions_screen.dart';
import 'package:swipewise/theme/app_theme.dart';

/// Load failures show a plain message and a Retry — never the exception.
void main() {
  setUpAll(() => GoogleFonts.config.allowRuntimeFetching = false);

  Future<void> pump(WidgetTester tester, Widget home, List overrides) async {
    await tester.pumpWidget(
      ProviderScope(
        overrides: [...overrides],
        child: MaterialApp(theme: darkTheme(), home: home),
      ),
    );
    await tester.pumpAndSettle();
  }

  testWidgets('recurring payments failure: message and Retry, no exception', (
    tester,
  ) async {
    var calls = 0;
    await pump(tester, const SubscriptionsScreen(), [
      recurringPaymentsProvider.overrideWith((_) async {
        calls++;
        throw StateError('SQLITE_CORRUPT');
      }),
    ]);
    expect(find.text('Could not load recurring transactions'), findsOneWidget);
    expect(find.textContaining('SQLITE'), findsNothing);
    final before = calls;
    await tester.tap(find.text('Retry'));
    await tester.pumpAndSettle();
    expect(calls, greaterThan(before));
  });

  testWidgets('card catalog failure: message and Retry, no exception', (
    tester,
  ) async {
    await pump(tester, const AddCardsScreen(), [
      catalogIssuersProvider.overrideWith(
        (_) async => throw StateError('SQLITE_CORRUPT'),
      ),
      catalogProductNamesByIssuerProvider.overrideWith(
        (_) async => const <String, List<String>>{},
      ),
      walletCountsByIssuerProvider.overrideWith(
        (_) async => const <String, int>{},
      ),
    ]);
    expect(find.text("Couldn't load the card catalog"), findsOneWidget);
    expect(find.textContaining('SQLITE'), findsNothing);
    expect(find.text('Retry'), findsOneWidget);
  });
}
