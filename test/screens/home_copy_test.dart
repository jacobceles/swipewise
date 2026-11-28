import 'package:flutter_test/flutter_test.dart';
import 'package:swipewise/screens/home_screen.dart';
import 'package:swipewise/widgets/bank_connect_body.dart';

void main() {
  test('a store with no category is described in user terms', () {
    final msg = noRewardInfoMessage('Corner Cafe');
    expect(msg, contains('Corner Cafe'));
    expect(msg, isNot(contains('no category data')));
    expect(msg, isNot(contains('Tap on')));
  });

  test('sync failure text does not promise a gesture some screens lack', () {
    expect(syncFailedMessage, "Sync didn't complete.");
    expect(syncFailedMessage.toLowerCase(), isNot(contains('pull down')));
  });

  test('the product is spelled SwipeWise in connect tips', () {
    final all = bankConnectTips.join(' ');
    expect(all, contains('SwipeWise'));
    expect(all, isNot(contains('Swipewise')));
  });
}
