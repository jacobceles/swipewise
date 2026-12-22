import 'dart:io';

import 'package:flutter/services.dart';

/// The test font is about twice as wide as a real one, so nothing would fit a
/// phone. The app downloads its fonts; this is what it shows without them.
Future<void> loadRealFont() async {
  final fonts =
      '${Platform.environment['FLUTTER_ROOT']}/bin/cache/'
      'artifacts/material_fonts';
  for (final (weight, file) in const [
    ('regular', 'Regular'),
    ('600', 'Bold'),
    ('700', 'Bold'),
  ]) {
    final bytes = File('$fonts/Roboto-$file.ttf').readAsBytesSync();
    final loader = FontLoader('Inter_$weight')
      ..addFont(Future.value(ByteData.sublistView(bytes)));
    await loader.load();
  }
}
