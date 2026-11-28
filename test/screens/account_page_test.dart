import 'dart:async';

import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:google_fonts/google_fonts.dart';
import 'package:material_ui/material_ui.dart';
import 'package:swipewise/api/account_delete_client.dart';
import 'package:swipewise/providers/auth_provider.dart';
import 'package:swipewise/providers/backup_provider.dart';
import 'package:swipewise/providers/entitlement_provider.dart';
import 'package:swipewise/screens/profile/account_page.dart';
import 'package:swipewise/sync/wallet_backup_client.dart';
import 'package:swipewise/theme/app_theme.dart';

void main() {
  setUpAll(() => GoogleFonts.config.allowRuntimeFetching = false);

  Future<_Auth> pump(
    WidgetTester tester, {
    String? email = 'a@b.c',
    _Controller? controller,
    BackupStatus? seedStatus,
  }) async {
    final auth = _Auth(email);
    await tester.binding.setSurfaceSize(const Size(400, 1200));
    addTearDown(() => tester.binding.setSurfaceSize(null));
    await tester.pumpWidget(
      ProviderScope(
        overrides: [
          authProvider.overrideWith(() => auth),
          proEntitlementProvider.overrideWith(_Free.new),
          backupSupportedProvider.overrideWithValue(true),
          backupAvailableProvider.overrideWithValue(true),
          backupEnabledProvider.overrideWith(() => _Enabled(seedStatus)),
          lastBackupAtProvider.overrideWith((_) async => null),
          backupHeldCardsProvider.overrideWith((_) async => 0),
          backupNeedsAppUpdateProvider.overrideWith((_) async => false),
          walletBackupControllerProvider.overrideWithValue(
            controller ?? _Controller(),
          ),
        ],
        child: MaterialApp(theme: darkTheme(), home: const AccountPage()),
      ),
    );
    await tester.pumpAndSettle();
    return auth;
  }

  testWidgets('no email: the subtitle is not a dangling separator', (
    tester,
  ) async {
    await pump(tester, email: null);
    expect(find.text('Google'), findsOneWidget);
    expect(find.textContaining('· Google'), findsNothing);
  });

  testWidgets('turning backup on says what the upload actually did', (
    tester,
  ) async {
    await pump(tester, seedStatus: BackupStatus.failed);
    await tester.tap(find.byType(Switch));
    await tester.pumpAndSettle();
    expect(find.text("Backup didn't complete."), findsOneWidget);
    expect(find.text('Wallet backed up.'), findsNothing);
  });

  testWidgets('a backup from a newer build is named, not called a success', (
    tester,
  ) async {
    await pump(tester, seedStatus: BackupStatus.needsAppUpdate);
    await tester.tap(find.byType(Switch));
    await tester.pumpAndSettle();
    expect(find.textContaining('newer version of SwipeWise'), findsOneWidget);
  });

  testWidgets('a failed lookup of the existing backup is a plain message', (
    tester,
  ) async {
    await pump(tester, controller: _Controller(remoteThrows: true));
    await tester.tap(find.byType(Switch));
    await tester.pumpAndSettle();
    expect(find.textContaining("Couldn't check"), findsOneWidget);
    expect(find.textContaining('Exception'), findsNothing);
  });

  testWidgets('delete account cannot be started twice while it runs', (
    tester,
  ) async {
    final auth = await pump(tester);
    Future<void> confirm() async {
      await tester.ensureVisible(find.text('Delete account'));
      await tester.tap(find.text('Delete account'));
      await tester.pumpAndSettle();
      await tester.tap(find.text('Delete account').last);
      await tester.pumpAndSettle();
    }

    await confirm();
    await tester.tap(find.text('Delete account'), warnIfMissed: false);
    await tester.pumpAndSettle();
    expect(auth.deletes, 1);
    expect(find.text('Keep my account'), findsNothing);

    auth.finish.complete(DeleteFailure.failed);
    await tester.pumpAndSettle();
    expect(
      find.text("Couldn't delete your account. Try again."),
      findsOneWidget,
    );
  });
}

class _Auth extends AuthNotifier {
  _Auth(this.email);
  final String? email;
  int deletes = 0;
  final finish = Completer<DeleteFailure?>();

  @override
  AuthState build() =>
      AuthState(isLoggedIn: true, userId: 'u1', email: email, identifier: 'U');

  @override
  Future<DeleteFailure?> deleteAccount() {
    deletes++;
    return finish.future;
  }
}

class _Free extends ProEntitlementNotifier {
  @override
  bool build() => false;
}

class _Enabled extends BackupEnabledNotifier {
  _Enabled(this.status);
  final BackupStatus? status;
  @override
  bool build() => false;
  @override
  Future<BackupStatus?> setEnabled(
    bool enabled, {
    bool seedBackup = true,
  }) async {
    state = enabled;
    return enabled ? status : null;
  }
}

class _Controller implements WalletBackupController {
  _Controller({this.remoteThrows = false});
  final bool remoteThrows;
  @override
  Future<RemoteBackupInfo> remoteInfo() async {
    if (remoteThrows) throw Exception('boom');
    return const RemoteBackupInfo(exists: false);
  }

  @override
  dynamic noSuchMethod(Invocation invocation) => super.noSuchMethod(invocation);
}
