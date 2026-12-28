import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:swipewise/api/database_helper.dart';
import 'package:swipewise/main.dart';

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  const channel = MethodChannel('com.appsoflife/geofence-reregister');
  final messenger =
      TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;

  tearDown(() {
    DatabaseHelper.upgradeElsewhere = false;
    messenger.setMockMethodCallHandler(channel, null);
  });

  /// Runs the handshake against a fake native side that answers 'ready' with
  /// [ready] (or throws [readyError]); returns the calls native saw.
  Future<List<MethodCall>> handshake(
    Future<({bool ok, bool searched})> Function(ReregisterRequest request)
    run, {
    Object? ready,
    PlatformException? readyError,
  }) async {
    final calls = <MethodCall>[];
    messenger.setMockMethodCallHandler(channel, (call) async {
      calls.add(call);
      if (call.method == 'ready' && readyError != null) throw readyError;
      return call.method == 'ready' ? ready : null;
    });
    await runReregisterHandshake(channel, run);
    return calls;
  }

  test('ready pulls the trigger and uiAlive, then done reports ok', () async {
    final triggers = <String>[];
    final calls = await handshake((request) async {
      triggers.add(request.trigger);
      expect(DatabaseHelper.upgradeElsewhere, isTrue);
      return (ok: true, searched: true);
    }, ready: {'trigger': 'vehicle_exit', 'uiAlive': true});
    expect(triggers, ['vehicle_exit']);
    expect(calls.map((c) => c.method), ['ready', 'done']);
    expect(calls.last.arguments, {'status': 'ok', 'searched': true});
  });

  test('missing arguments run as background with the UI not alive', () async {
    final requests = <ReregisterRequest>[];
    await handshake((request) async {
      requests.add(request);
      return (ok: true, searched: false);
    });
    expect(requests, [(trigger: 'background', savedOnly: false, at: null)]);
    expect(DatabaseHelper.upgradeElsewhere, isFalse);
  });

  test('a run on the saved list gets the place native measured', () async {
    final requests = <ReregisterRequest>[];
    await handshake(
      (request) async {
        requests.add(request);
        return (ok: true, searched: false);
      },
      ready: const {
        'trigger': 'fallback',
        'savedOnly': true,
        'lat': 10.5,
        'lng': 20.5,
      },
    );
    expect(requests, [
      (trigger: 'fallback', savedOnly: true, at: (lat: 10.5, lng: 20.5)),
    ]);
  });

  test('a run answering false reports false', () async {
    final calls = await handshake(
      (_) async => (ok: false, searched: false),
      ready: const {},
    );
    expect(calls.last.arguments, {'status': 'false', 'searched': false});
  });

  test('an exception reports error at once instead of waiting for native '
      'to time out', () async {
    final calls = await handshake(
      (_) async => throw StateError('synthetic failure before the manager'),
      ready: const {'trigger': 'boot'},
    ).timeout(const Duration(seconds: 5));
    expect(calls.map((c) => c.method), ['ready', 'done']);
    expect(calls.last.arguments, {'status': 'error'});

    final readyFailed = await handshake(
      (_) async => fail('must not run without arguments'),
      readyError: PlatformException(code: 'synthetic'),
    ).timeout(const Duration(seconds: 5));
    expect(readyFailed.last.arguments, {'status': 'error'});
  });
}
