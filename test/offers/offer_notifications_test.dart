import 'package:flutter_test/flutter_test.dart';
import 'package:swipewise/offers/offer_notifications.dart';

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();

  test('a tap that came before Home was there is not lost, or kept', () async {
    final notes = OfferNotifications.instance;
    final seen = <String?>[];
    void onOpened() {
      if (notes.opened.value == null) return;
      seen.add(notes.opened.value);
      notes.opened.value = null;
    }

    addTearDown(() => notes.opened.removeListener(onOpened));
    notes.opened.value = 'offers_paused:chase';
    await notes.listen(onOpened);
    expect(seen, ['offers_paused:chase']);
    notes.opened.value = 'offers';
    expect(seen, ['offers_paused:chase', 'offers']);
  });
}
