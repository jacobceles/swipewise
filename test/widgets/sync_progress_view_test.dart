import 'package:flutter_test/flutter_test.dart';
import 'package:google_fonts/google_fonts.dart';
import 'package:lucide_icons_flutter/lucide_icons.dart';
import 'package:material_ui/material_ui.dart';
import 'package:swipewise/theme/app_theme.dart';
import 'package:swipewise/widgets/sync_progress_view.dart';

void main() {
  setUpAll(() => GoogleFonts.config.allowRuntimeFetching = false);

  Future<void> pump(WidgetTester tester, List<ProgressStep> steps) =>
      tester.pumpWidget(
        MaterialApp(
          theme: darkTheme(),
          home: Scaffold(
            body: SyncProgressView(
              title: 'Working…',
              progress: null,
              steps: steps,
              tips: const ['First tip', 'Second tip'],
              footer: 'Footer',
            ),
          ),
        ),
      );

  testWidgets('the active step spins; done and failed show their icons', (
    tester,
  ) async {
    await pump(tester, const [
      ProgressStep(label: 'Done', state: ProgressStepState.done),
      ProgressStep(label: 'Failed', state: ProgressStepState.failed),
      ProgressStep(label: 'Now', state: ProgressStepState.active),
    ]);
    expect(find.byType(CircularProgressIndicator), findsOneWidget);
    expect(find.byIcon(LucideIcons.circleCheck), findsOneWidget);
    expect(find.byIcon(LucideIcons.circleAlert), findsOneWidget);
  });

  testWidgets('tips page forward on their own', (tester) async {
    await pump(tester, const [
      ProgressStep(label: 'Next', state: ProgressStepState.pending),
    ]);
    expect(find.text('First tip'), findsOneWidget);
    await tester.pump(const Duration(seconds: 9));
    await tester.pump(const Duration(milliseconds: 500));
    expect(find.text('Second tip'), findsOneWidget);
    expect(find.text('First tip'), findsNothing);
  });
}
