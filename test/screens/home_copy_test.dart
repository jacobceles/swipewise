import 'package:flutter_test/flutter_test.dart';
import 'package:swipewise/screens/home_screen.dart';
import 'package:swipewise/widgets/bank_connect_body.dart';

void main() {
  test('a store with no category is described in user terms', () {
    expect(
      noRewardInfoMessage('Corner Cafe'),
      "We don't have reward info for Corner Cafe yet.",
    );
  });

  test('the product is spelled SwipeWise in connect tips', () {
    final all = bankConnectTips.join(' ');
    expect(all, contains('SwipeWise'));
    expect(all, isNot(contains('Swipewise')));
  });
}
