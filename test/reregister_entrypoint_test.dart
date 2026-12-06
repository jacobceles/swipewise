import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:swipewise/api/database_helper.dart';
import 'package:swipewise/main.dart';

void main() {
  tearDown(() => DatabaseHelper.upgradeElsewhere = false);

  Future<(Object?, List<String>)> call(String method, Object? args) async {
    final triggers = <String>[];
    final result = await handleReregisterCall(MethodCall(method, args), (
      trigger,
    ) async {
      triggers.add(trigger);
      return true;
    });
    return (result, triggers);
  }

  test('run passes the native trigger through to the registration', () async {
    final (result, triggers) = await call('run', {
      'trigger': 'vehicle_exit',
      'uiAlive': true,
    });
    expect(result, isTrue);
    expect(triggers, ['vehicle_exit']);
    expect(DatabaseHelper.upgradeElsewhere, isTrue);
  });

  test('run without a trigger reports background', () async {
    final (_, triggers) = await call('run', null);
    expect(triggers, ['background']);
    expect(DatabaseHelper.upgradeElsewhere, isFalse);
  });

  test(
    'a failed run answers false and other methods are not handled',
    () async {
      final failed = await handleReregisterCall(
        const MethodCall('run', {'trigger': 'boot'}),
        (_) async => throw StateError('synthetic failure'),
      );
      expect(failed, isFalse);
      final (other, triggers) = await call('other', {'trigger': 'boot'});
      expect(other, isNull);
      expect(triggers, isEmpty);
    },
  );
}
