import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:google_fonts/google_fonts.dart';
import 'package:material_ui/material_ui.dart';
import 'package:swipewise/nearby/geofence_channel.dart';
import 'package:swipewise/screens/disambiguation_sheet.dart';
import 'package:swipewise/theme/app_theme.dart';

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
