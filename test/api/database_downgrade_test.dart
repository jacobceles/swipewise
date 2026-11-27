import 'dart:io';

import 'package:flutter_test/flutter_test.dart';
import 'package:path/path.dart' as p;
import 'package:sqflite_common_ffi/sqflite_ffi.dart';
import 'package:swipewise/api/database_helper.dart';

/// Opening a database written by a newer build must refuse, not wipe: the
/// wallet is only on this device. The launch gate turns the error into an
/// explicit "Reset app data" choice.
void main() {
  sqfliteFfiInit();

  test(
    'a downgrade throws a typed error and leaves the data in place',
    () async {
      final dir = await Directory.systemTemp.createTemp('downgrade');
      addTearDown(() => dir.delete(recursive: true));
      final path = p.join(dir.path, 'swipewise.db');

      final newer = await databaseFactoryFfi.openDatabase(
        path,
        options: OpenDatabaseOptions(
          version: 99,
          onCreate: (db, _) async {
            await db.execute('CREATE TABLE cards (id TEXT)');
            await db.insert('cards', {'id': 'kept'});
          },
        ),
      );
      await newer.close();

      await expectLater(
        databaseFactoryFfi.openDatabase(
          path,
          options: OpenDatabaseOptions(
            version: 22,
            onDowngrade: DatabaseHelper.refuseDowngrade,
          ),
        ),
        throwsA(
          isA<DatabaseDowngradeException>()
              .having((e) => e.storedVersion, 'storedVersion', 99)
              .having((e) => e.appVersion, 'appVersion', 22),
        ),
      );

      final reopened = await databaseFactoryFfi.openDatabase(path);
      addTearDown(reopened.close);
      expect(await reopened.getVersion(), 99);
      expect((await reopened.query('cards')).single['id'], 'kept');
    },
  );
}
