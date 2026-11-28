import 'package:flutter_test/flutter_test.dart';
import 'package:swipewise/util/async_mutex.dart';

void main() {
  test('holders run one at a time, in order', () async {
    final lock = AsyncMutex();
    final order = <String>[];
    final releaseA = await lock.acquire();
    final b = lock.acquire().then((release) {
      order.add('b');
      release();
    });
    await Future<void>.delayed(Duration.zero);
    expect(order, isEmpty, reason: 'b waits for a');
    expect(lock.isLocked, isTrue);

    order.add('a');
    releaseA();
    await b;
    expect(order, ['a', 'b']);
    expect(lock.isLocked, isFalse);
  });

  test('releasing twice is harmless', () async {
    final lock = AsyncMutex();
    final release = await lock.acquire();
    release();
    release();
    expect(lock.isLocked, isFalse);
    (await lock.acquire())();
    expect(lock.isLocked, isFalse);
  });
}
