import 'dart:io';

import 'package:flutter_test/flutter_test.dart';

/// Google Play rejected the app (2026-12-21) because Android's location prompt
/// came before the prominent disclosure. `NearbyPermissionGate` shows it before
/// every request, so nothing else may ask Android for a permission or skip it.
void main() {
  const gate = 'lib/nearby/nearby_permission_gate.dart';
  const setup = 'lib/screens/onboarding/setup_flow.dart';

  /// The files under [root] whose code (not its comments) matches [pattern].
  List<String> matching(String root, String extension, Pattern pattern) {
    final files = Directory(root)
        .listSync(recursive: true)
        .whereType<File>()
        .where((f) => f.path.endsWith(extension))
        .toList();
    expect(files, isNotEmpty, reason: 'no $extension files under $root');
    return [
      for (final f in files)
        if (f
            .readAsLinesSync()
            .where((l) => !l.trimLeft().startsWith('//'))
            .join('\n')
            .contains(pattern))
          f.path,
    ]..sort();
  }

  test('only the gate asks Android for a permission', () {
    expect(
      matching('lib', '.dart', RegExp(r'requestPermission\(|\.request\(\)')),
      [gate],
    );
    expect(
      matching('android/app/src/main', '.kt', RegExp(r'requestPermissions?\(')),
      isEmpty,
    );
  });

  test(
    "only setup, whose screens are the disclosure, skips the gate's dialog",
    () {
      expect(matching('lib', '.dart', 'disclosedOnScreen: true'), [setup]);
    },
  );

  test("only the gate and setup send the user to the app's settings", () {
    expect(matching('lib', '.dart', 'openAppSettings('), [gate, setup]);
  });
}
