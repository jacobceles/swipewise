import 'dart:async';

import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:google_fonts/google_fonts.dart';
import 'package:material_ui/material_ui.dart';
import 'package:swipewise/api/data_repository.dart';
import 'package:swipewise/models/card.dart';
import 'package:swipewise/providers/activation_reminder_provider.dart';
import 'package:swipewise/providers/auth_provider.dart';
import 'package:swipewise/providers/data_providers.dart';
import 'package:swipewise/providers/nearby_providers.dart';
import 'package:swipewise/providers/payment_reminder_provider.dart';
import 'package:swipewise/screens/profile/reminders_page.dart';
import 'package:swipewise/theme/app_theme.dart';

void main() {
  setUpAll(() => GoogleFonts.config.allowRuntimeFetching = false);

  Future<void> pump(
    WidgetTester tester, {
    required Future<bool> Function() activation,
    DataRepository? repo,
    List<CardSummary> cards = const [],
  }) async {
    await tester.pumpWidget(
      ProviderScope(
        overrides: [
          authProvider.overrideWith(_Auth.new),
          if (repo != null) dataRepositoryProvider.overrideWithValue(repo),
          alertChecksProvider.overrideWith(
            (_) async => {AlertCheck.notifications: true},
          ),
          paymentRemindersEnabledProvider.overrideWith((_) async => false),
          paymentReminderLeadDaysProvider.overrideWith((_) async => 3),
          activationRemindersEnabledProvider.overrideWith((_) => activation()),
          cardsProvider.overrideWith((_) async => cards),
        ],
        child: MaterialApp(theme: darkTheme(), home: const RemindersPage()),
      ),
    );
  }

  testWidgets('no switches with made-up values while settings load', (
    tester,
  ) async {
    final never = Completer<bool>();
    await pump(tester, activation: () => never.future);
    await tester.pump();
    expect(find.byType(CircularProgressIndicator), findsOneWidget);
    expect(find.byType(Switch), findsNothing);
  });

  testWidgets('switches appear once the stored values are known', (
    tester,
  ) async {
    await pump(tester, activation: () async => true);
    await tester.pumpAndSettle();
    expect(find.byType(CircularProgressIndicator), findsNothing);
    expect(find.byType(Switch), findsNWidgets(2));
  });

  testWidgets('a failed save says so and the switch shows the stored value', (
    tester,
  ) async {
    await pump(tester, activation: () async => true, repo: _FailingRepo());
    await tester.pumpAndSettle();
    await tester.tap(find.byType(Switch).last);
    await tester.pumpAndSettle();
    expect(find.text("Couldn't save that. Try again."), findsOneWidget);
    expect(find.textContaining('disk'), findsNothing);
    expect(tester.widget<Switch>(find.byType(Switch).last).value, isTrue);
  });
}

class _FailingRepo implements DataRepository {
  @override
  Future<void> setSetting(String userId, String key, String value) async =>
      throw StateError('disk full');
  @override
  dynamic noSuchMethod(Invocation invocation) => super.noSuchMethod(invocation);
}

class _Auth extends AuthNotifier {
  @override
  AuthState build() => AuthState(isLoggedIn: true, userId: 'u1');
}
