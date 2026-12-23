import 'dart:io';

import 'package:flutter_test/flutter_test.dart';
import 'package:swipewise/sync/wallet_backup_client.dart';
import 'package:swipewise/sync/wallet_snapshot.dart';

void main() {
  final snapshot = WalletSnapshot(
    schemaVersion: WalletSnapshot.currentSchemaVersion,
    capturedAt: DateTime.utc(2026),
    cards: const [],
    cardOverrides: const [],
    cardLinks: const [],
    settings: const {},
  );

  test('no session is "sign in"; a sign-in that cannot be checked offline is '
      'a failure to retry', () async {
    final signedOut = WalletBackupClient(authHeaders: () async => null);
    expect((await signedOut.pull()).status, BackupStatus.unavailable);
    expect(await signedOut.push(snapshot), BackupStatus.unavailable);

    final offline = WalletBackupClient(
      authHeaders: () async => throw const SocketException('offline'),
    );
    expect((await offline.pull()).status, BackupStatus.failed);
    expect(await offline.push(snapshot), BackupStatus.failed);
  });
}
