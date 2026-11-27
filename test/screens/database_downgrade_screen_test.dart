import 'package:google_fonts/google_fonts.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:swipewise/screens/database_downgrade_screen.dart';

void main() {
  setUpAll(() => GoogleFonts.config.allowRuntimeFetching = false);

  testWidgets('explains the problem and resets only after confirmation', (
    tester,
  ) async {
    var resets = 0;
    await tester.pumpWidget(
      DatabaseDowngradeApp(onReset: () async => resets++),
    );

    expect(find.textContaining('newer version of SwipeWise'), findsOneWidget);

    await tester.tap(find.text('Reset app data'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('Cancel'));
    await tester.pumpAndSettle();
    expect(resets, 0);

    await tester.tap(find.text('Reset app data'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('Reset').last);
    await tester.pumpAndSettle();
    expect(resets, 1);
  });
}
