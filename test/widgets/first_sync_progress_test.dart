import 'package:flutter_test/flutter_test.dart';
import 'package:swipewise/widgets/first_sync_body.dart';

void main() {
  test('progress is indeterminate until the bank count is known', () {
    expect(firstSyncProgress(finished: 0, total: null), isNull);
    expect(firstSyncProgress(finished: 2, total: 0), isNull);
  });

  test('progress is banks finished over banks reported', () {
    expect(firstSyncProgress(finished: 1, total: 4), 0.25);
    expect(firstSyncProgress(finished: 5, total: 4), 1.0);
  });
}
