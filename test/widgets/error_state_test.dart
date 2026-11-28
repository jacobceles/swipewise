import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:google_fonts/google_fonts.dart';
import 'package:material_ui/material_ui.dart';
import 'package:swipewise/theme/app_theme.dart';
import 'package:swipewise/widgets/error_state.dart';

void main() {
  setUpAll(() => GoogleFonts.config.allowRuntimeFetching = false);

  testWidgets('shows a human message, never the exception, and Retry reloads', (
    tester,
  ) async {
    var calls = 0;
    final provider = FutureProvider<int>((ref) async {
      calls++;
      if (calls == 1) throw StateError('SQLITE_CORRUPT secret detail');
      return calls;
    });
    await tester.pumpWidget(
      ProviderScope(
        child: MaterialApp(
          theme: darkTheme(),
          home: Scaffold(
            body: Consumer(
              builder: (context, ref, _) => ref
                  .watch(provider)
                  .when(
                    loading: () => const SizedBox(),
                    error: (e, _) => ErrorState(
                      title: 'Could not load things',
                      onRetry: () => ref.invalidate(provider),
                    ),
                    data: (v) => Text('loaded $v'),
                  ),
            ),
          ),
        ),
      ),
    );
    await tester.pumpAndSettle();
    expect(find.text('Could not load things'), findsOneWidget);
    expect(find.textContaining('SQLITE'), findsNothing);

    await tester.tap(find.text('Retry'));
    await tester.pumpAndSettle();
    expect(find.text('loaded 2'), findsOneWidget);
  });
}
