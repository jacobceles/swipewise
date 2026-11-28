import 'dart:async';

import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:google_fonts/google_fonts.dart';
import 'package:material_ui/material_ui.dart';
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
  }) async {
    await tester.pumpWidget(
      ProviderScope(
        overrides: [
          authProvider.overrideWith(_Auth.new),
          alertChecksProvider.overrideWith(
            (_) async => {AlertCheck.notifications: true},
          ),
          paymentRemindersEnabledProvider.overrideWith((_) async => false),
          paymentReminderLeadDaysProvider.overrideWith((_) async => 3),
          activationRemindersEnabledProvider.overrideWith((_) => activation()),
          cardsProvider.overrideWith((_) async => const <CardSummary>[]),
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
    expect(find.byType(Switch), findsWidgets);
  });
}

class _Auth extends AuthNotifier {
  @override
  AuthState build() => AuthState(isLoggedIn: true, userId: 'u1');
}
