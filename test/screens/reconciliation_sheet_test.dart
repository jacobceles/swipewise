import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:google_fonts/google_fonts.dart';
import 'package:material_ui/material_ui.dart';
import 'package:swipewise/screens/widgets/reconciliation_sheet.dart';
import 'package:swipewise/theme/app_theme.dart';

OrphanReconciliationGroup _group(String id) => OrphanReconciliationGroup(
  orphanCardId: id,
  institutionName: 'Bank',
  txCount: 3,
  earliest: DateTime(2026, 1, 1),
  latest: DateTime(2026, 2, 1),
);

void main() {
  setUpAll(() => GoogleFonts.config.allowRuntimeFetching = false);

  testWidgets('multi-group sheet offers no unfinished "choose individually"', (
    tester,
  ) async {
    await tester.binding.setSurfaceSize(const Size(400, 1200));
    addTearDown(() => tester.binding.setSurfaceSize(null));
    await tester.pumpWidget(
      ProviderScope(
        child: MaterialApp(
          theme: darkTheme(),
          home: Scaffold(
            body: SingleChildScrollView(
              child: ReconciliationSheet(
                newCardId: 'n',
                newBankName: 'Bank',
                newLastFour: '1234',
                groups: [_group('a'), _group('b')],
              ),
            ),
          ),
        ),
      ),
    );
    expect(find.text('Attach all'), findsOneWidget);
    expect(find.textContaining('choose individually'), findsNothing);
  });

  test('a later group failing still reports what already moved', () async {
    final outcome = await attachGroups([_group('a'), _group('b')], (g) async {
      if (g.orphanCardId == 'b') throw StateError('disk');
      return 4;
    });
    expect(outcome.failed, isTrue);
    expect(outcome.moved, 4);
    expect(outcome.groupsAttached, 1);
  });

  test('all groups moving is a clean success', () async {
    final outcome = await attachGroups([
      _group('a'),
      _group('b'),
    ], (_) async => 2);
    expect(outcome, (moved: 4, groupsAttached: 2, failed: false));
  });
}
