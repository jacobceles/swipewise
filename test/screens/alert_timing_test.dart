import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:swipewise/providers/auth_provider.dart';
import 'package:swipewise/providers/nearby_providers.dart';
import 'package:swipewise/screens/profile/alert_timing_page.dart';
import 'package:swipewise/theme/app_theme.dart';

class _SignedOut extends AuthNotifier {
  @override
  AuthState build() => AuthState();
}

void main() {
  Future<void> pump(WidgetTester tester, {bool muted = false}) async {
    await tester.pumpWidget(
      ProviderScope(
        overrides: [
          authProvider.overrideWith(_SignedOut.new),
          mutedMerchantsListProvider.overrideWith(
            (_) async => muted
                ? [
                    {'merchant_id': 'shop', 'name': 'Muted Coffee'},
                  ]
                : [],
          ),
        ],
        child: MaterialApp(theme: darkTheme(), home: const AlertTimingPage()),
      ),
    );
    await tester.pumpAndSettle();
  }

  testWidgets(
    'automatic timing replaces wait controls and keeps muted stores',
    (tester) async {
      await pump(tester);
      expect(find.textContaining('adjusts automatically'), findsOneWidget);
      expect(find.text('Alert after'), findsNothing);
      expect(find.text('Reset'), findsNothing);
      expect(find.bySemanticsLabel('Longer wait for Dining'), findsNothing);
      expect(find.text('Muted stores'), findsOneWidget);
      expect(find.text('None muted'), findsOneWidget);
      expect(find.text('Kinds of places · set in Advisor'), findsOneWidget);
    },
  );

  testWidgets('muted store names and unmute action remain on narrow screens', (
    tester,
  ) async {
    tester.view.physicalSize = const Size(320, 640);
    tester.view.devicePixelRatio = 1;
    addTearDown(tester.view.resetPhysicalSize);
    addTearDown(tester.view.resetDevicePixelRatio);
    await pump(tester, muted: true);
    expect(find.text('Muted Coffee'), findsOneWidget);
    expect(find.text('Unmute'), findsOneWidget);
    expect(tester.takeException(), isNull);
  });
}
