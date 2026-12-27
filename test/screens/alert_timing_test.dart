import 'dart:async';

import 'package:flutter/services.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:swipewise/api/data_repository.dart';
import 'package:swipewise/providers/auth_provider.dart';
import 'package:swipewise/providers/data_providers.dart';
import 'package:swipewise/providers/nearby_providers.dart';
import 'package:swipewise/screens/profile/alert_timing_page.dart';
import 'package:swipewise/theme/app_theme.dart';

class _SignedIn extends AuthNotifier {
  @override
  AuthState build() => AuthState(isLoggedIn: true, userId: 'u');
}

class _FakeRepo implements DataRepository {
  final unmuted = <String>[];
  bool fail = false;
  @override
  Future<bool> unmuteMerchant(String userId, String merchantId) async {
    if (fail) throw StateError('db locked');
    unmuted.add(merchantId);
    return true;
  }

  @override
  dynamic noSuchMethod(Invocation invocation) => super.noSuchMethod(invocation);
}

void main() {
  Future<void> pump(
    WidgetTester tester, {
    bool muted = false,
    DataRepository? repo,
  }) async {
    await tester.pumpWidget(
      ProviderScope(
        overrides: [
          authProvider.overrideWith(_SignedIn.new),
          if (repo != null) dataRepositoryProvider.overrideWithValue(repo),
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

  testWidgets('Unmute removes the store through the repository', (
    tester,
  ) async {
    final repo = _FakeRepo();
    await pump(tester, muted: true, repo: repo);
    await tester.tap(find.text('Unmute'));
    await tester.pumpAndSettle();
    expect(repo.unmuted, ['shop']);
  });

  testWidgets('Unmute updates the stored fences at once, without '
      're-registering', (tester) async {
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
    final repo = _FakeRepo();
    await pump(tester, muted: true, repo: repo);
    await tester.tap(find.text('Unmute'));
    await tester.pumpAndSettle();
    expect(repo.unmuted, ['shop']);
    expect(calls.map((c) => c.method), ['updateOption']);
    expect(calls.single.arguments, {
      'user_id': 'u',
      'merchant_id': 'shop',
      'muted': false,
    });
  });

  testWidgets('a failed unmute says so and keeps the store listed', (
    tester,
  ) async {
    final repo = _FakeRepo()..fail = true;
    await pump(tester, muted: true, repo: repo);
    await tester.tap(find.text('Unmute'));
    await tester.pumpAndSettle();
    expect(find.text("Couldn't unmute. Try again."), findsOneWidget);
    expect(find.textContaining('locked'), findsNothing);
    expect(find.text('Muted Coffee'), findsOneWidget);
  });

  testWidgets('while muted stores load, a spinner shows, not a blank list', (
    tester,
  ) async {
    final never = Completer<List<Map<String, Object?>>>();
    await tester.pumpWidget(
      ProviderScope(
        overrides: [
          authProvider.overrideWith(_SignedIn.new),
          mutedMerchantsListProvider.overrideWith((_) => never.future),
        ],
        child: MaterialApp(theme: darkTheme(), home: const AlertTimingPage()),
      ),
    );
    await tester.pump();
    expect(find.byType(CircularProgressIndicator), findsOneWidget);
    expect(find.text('None muted'), findsNothing);
  });
}
