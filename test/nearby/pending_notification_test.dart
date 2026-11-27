import 'dart:convert';

import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:swipewise/nearby/geofence_channel.dart';

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  const channel = MethodChannel('com.appsoflife/geofence');
  final messenger =
      TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
  final option = {
    'merchant_id': 'synthetic-choice',
    'name': 'Synthetic choice',
    'category': 'Dining',
  };
  String? response;

  setUp(() {
    response = null;
    messenger.setMockMethodCallHandler(channel, (call) async {
      expect(call.method, 'consumePendingMerchant');
      return response;
    });
  });
  tearDown(() => messenger.setMockMethodCallHandler(channel, null));

  test(
    'versioned payload preserves confidence for one or several options',
    () async {
      for (final count in [1, 2]) {
        for (final confidence in ['resolved', 'approximate', 'unknown']) {
          response = jsonEncode({
            'version': 1,
            'confidence': confidence,
            'options': List.filled(count, option),
          });
          final pending = await GeofenceChannel.consumePendingMerchant();
          expect(pending, isNotNull);
          expect(pending!.confidence.name, confidence);
          expect(pending.options.length, count);
        }
      }
    },
  );

  test(
    'legacy array is usable but never implicitly location resolved',
    () async {
      response = jsonEncode([option]);
      final pending = await GeofenceChannel.consumePendingMerchant();
      expect(pending, isNotNull);
      expect(pending!.confidence.name, 'unknown');
      expect(pending.isUncertain, isTrue);
      expect(pending.options.single.merchantId, 'synthetic-choice');
    },
  );

  test(
    'missing or unrecognized confidence cannot assert a resolved arrival',
    () async {
      for (final value in [null, 'future-confidence', true]) {
        response = jsonEncode({
          'version': 1,
          'confidence': value,
          'options': [option],
        });
        final pending = await GeofenceChannel.consumePendingMerchant();
        expect(pending, isNotNull);
        expect(pending!.confidence.name, 'unknown');
      }
    },
  );

  test('unsupported or malformed payload cannot open merchant advice', () async {
    for (final raw in [
      '',
      '{broken',
      'null',
      '{"version":2,"confidence":"resolved","options":[]}',
      '{"version":1,"confidence":"resolved","options":{}}',
      '{"version":1,"confidence":"resolved","options":[null]}',
      '{"version":1,"confidence":"resolved","options":[{"name":"missing id"}]}',
    ]) {
      response = raw;
      expect(await GeofenceChannel.consumePendingMerchant(), isNull);
    }
  });
}
