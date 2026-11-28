import 'dart:async';

/// A FIFO lock for async work in one isolate. [acquire] waits for every
/// earlier holder to release, then returns this holder's release function.
class AsyncMutex {
  Future<void> _last = Future.value();
  int _holders = 0;

  /// True while anyone holds or is waiting for the lock. Checking it and
  /// calling [acquire] with no `await` between them is atomic.
  bool get isLocked => _holders > 0;

  Future<void Function()> acquire() async {
    final previous = _last;
    final released = Completer<void>();
    _last = released.future;
    _holders++;
    await previous;
    return () {
      if (released.isCompleted) return;
      _holders--;
      released.complete();
    };
  }
}
