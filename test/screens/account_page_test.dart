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
import '../support/entitlement_fakes.dart';

void main() {
  setUpAll(() => GoogleFonts.config.allowRuntimeFetching = false);

  Future<_Auth> pump(
    WidgetTester tester, {
    String? email = 'a@b.c',
    _Controller? controller,
    BackupStatus? seedStatus,
    _Enabled? enabled,
    bool nested = false,
  }) async {
    final auth = _Auth(email);
    await tester.binding.setSurfaceSize(const Size(400, 1200));
    addTearDown(() => tester.binding.setSurfaceSize(null));
    await tester.pumpWidget(
      ProviderScope(
        overrides: [
          authProvider.overrideWith(() => auth),
          proEntitlementProvider.overrideWith(FreeUser.new),
          backupSupportedProvider.overrideWithValue(true),
          backupAvailableProvider.overrideWithValue(true),
          backupEnabledProvider.overrideWith(
            () => enabled ?? _Enabled(seedStatus),
          ),
          lastBackupAtProvider.overrideWith((_) async => null),
          backupHeldCardsProvider.overrideWith((_) async => 0),
          backupNeedsAppUpdateProvider.overrideWith((_) async => false),
          walletBackupControllerProvider.overrideWithValue(
            controller ?? _Controller(),
          ),
        ],
        child: MaterialApp(
          theme: darkTheme(),
          // `nested`: the page sits above a route it can pop back to, as in
          // the app (Profile → Account).
          home: nested
              ? Builder(
                  builder: (context) => Scaffold(
                    body: TextButton(
                      onPressed: () => Navigator.of(context).push(
                        MaterialPageRoute<void>(
                          builder: (_) => const AccountPage(),
                        ),
                      ),
                      child: const Text('open account'),
                    ),
                  ),
                )
              : const AccountPage(),
        ),
      ),
    );
    await tester.pumpAndSettle();
    if (nested) {
      await tester.tap(find.text('open account'));
      await tester.pumpAndSettle();
    }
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

  Future<void> tapAndConfirm(
    WidgetTester tester,
    String open,
    String action,
  ) async {
    await tester.ensureVisible(find.text(open));
    await tester.tap(find.text(open));
    await tester.pumpAndSettle();
    await tester.tap(find.text(action).last);
    await tester.pumpAndSettle();
  }

  testWidgets('turning backup off just turns it off, with no message', (
    tester,
  ) async {
    final enabled = _Enabled(BackupStatus.ok, initial: true);
    await pump(tester, enabled: enabled);
    await tester.tap(find.byType(Switch));
    await tester.pumpAndSettle();
    expect(enabled.calls, [false]);
    expect(find.byType(SnackBar), findsNothing);
  });

  testWidgets(
    'a backup that would lose cards asks first; cancel uploads nothing',
    (tester) async {
      final enabled = _Enabled(BackupStatus.ok);
      await pump(
        tester,
        enabled: enabled,
        controller: _Controller(
          info: const RemoteBackupInfo(exists: true, cardsNotOnThisPhone: 3),
        ),
      );
      await tester.tap(find.byType(Switch));
      await tester.pumpAndSettle();
      expect(find.text('This would lose cards'), findsOneWidget);
      expect(
        find.textContaining('has 3 cards that this phone does'),
        findsOneWidget,
      );

      await tester.tap(find.text('Cancel'));
      await tester.pumpAndSettle();
      expect(enabled.calls, isEmpty);
      expect(find.byType(SnackBar), findsNothing);
      expect(tester.widget<Switch>(find.byType(Switch)).value, isFalse);
    },
  );

  testWidgets('Replace anyway uploads and reports the result', (tester) async {
    final enabled = _Enabled(BackupStatus.ok);
    await pump(
      tester,
      enabled: enabled,
      controller: _Controller(
        info: const RemoteBackupInfo(exists: true, cardsNotOnThisPhone: 1),
      ),
    );
    await tester.tap(find.byType(Switch));
    await tester.pumpAndSettle();
    expect(
      find.textContaining('has 1 card that this phone does'),
      findsOneWidget,
    );
    await tester.tap(find.text('Replace anyway'));
    await tester.pumpAndSettle();
    expect(enabled.calls, [true]);
    expect(find.text('Wallet backed up.'), findsOneWidget);
  });

  testWidgets('an existing backup that loses nothing is not a question', (
    tester,
  ) async {
    final enabled = _Enabled(BackupStatus.ok);
    await pump(
      tester,
      enabled: enabled,
      controller: _Controller(info: const RemoteBackupInfo(exists: true)),
    );
    await tester.tap(find.byType(Switch));
    await tester.pumpAndSettle();
    expect(find.text('This would lose cards'), findsNothing);
    expect(enabled.calls, [true]);
  });

  testWidgets('Back up now does nothing while backup is off', (tester) async {
    final controller = _Controller();
    await pump(tester, controller: controller);
    await tester.tap(find.text('Back up now'));
    await tester.pumpAndSettle();
    expect(controller.backUps, 0);
    expect(find.byType(SnackBar), findsNothing);
  });

  testWidgets('Back up now uploads and reports the outcome', (tester) async {
    final controller = _Controller(backUp: BackupStatus.failed);
    await pump(
      tester,
      controller: controller,
      enabled: _Enabled(null, initial: true),
    );
    await tester.tap(find.text('Back up now'));
    await tester.pumpAndSettle();
    expect(controller.backUps, 1);
    expect(find.text("Backup didn't complete."), findsOneWidget);
  });

  testWidgets('Restore asks first; cancel restores nothing', (tester) async {
    final controller = _Controller();
    await pump(tester, controller: controller);
    await tester.tap(find.text('Restore…'));
    await tester.pumpAndSettle();
    expect(find.text('Restore from backup?'), findsOneWidget);
    await tester.tap(find.text('Cancel'));
    await tester.pumpAndSettle();
    expect(controller.restores, 0);
    expect(find.byType(SnackBar), findsNothing);
  });

  for (final (outcome, message) in [
    (RestoreOutcome.restored, 'Wallet restored from backup.'),
    (RestoreOutcome.nothingToRestore, 'No backup found for your account.'),
    (RestoreOutcome.failed, "Restore didn't complete."),
    (RestoreOutcome.needsAppUpdate, 'Update the app to restore this backup.'),
    (RestoreOutcome.unavailable, 'Sign in to restore your wallet.'),
  ]) {
    testWidgets('confirmed Restore says "$message" for $outcome', (
      tester,
    ) async {
      final controller = _Controller(restore: outcome);
      await pump(tester, controller: controller);
      await tapAndConfirm(tester, 'Restore…', 'Restore');
      expect(controller.restores, 1);
      expect(find.text(message), findsOneWidget);
    });
  }

  testWidgets('Restore works with backup switched off', (tester) async {
    final controller = _Controller();
    await pump(tester, controller: controller);
    expect(tester.widget<Switch>(find.byType(Switch)).value, isFalse);
    await tapAndConfirm(tester, 'Restore…', 'Restore');
    expect(controller.restores, 1);
  });

  testWidgets('Keep my account deletes nothing', (tester) async {
    final auth = await pump(tester, nested: true);
    await tester.ensureVisible(find.text('Delete account'));
    await tester.tap(find.text('Delete account'));
    await tester.pumpAndSettle();
    expect(find.text('Delete your account?'), findsOneWidget);
    await tester.tap(find.text('Keep my account'));
    await tester.pumpAndSettle();
    expect(auth.deletes, 0);
    expect(find.byType(AccountPage), findsOneWidget);
    expect(find.byType(SnackBar), findsNothing);
  });

  testWidgets('a deleted account closes the page and says so', (tester) async {
    final auth = await pump(tester, nested: true);
    auth.finish.complete(null);
    await tapAndConfirm(tester, 'Delete account', 'Delete account');
    expect(auth.deletes, 1);
    expect(find.byType(AccountPage), findsNothing);
    expect(find.text('Your account and data were deleted.'), findsOneWidget);
  });

  for (final (failure, message) in [
    (
      DeleteFailure.needsRecentLogin,
      'For security, sign in again and then retry deleting.',
    ),
    (DeleteFailure.unavailable, 'Sign in first to delete your account.'),
  ]) {
    testWidgets('a refused delete ($failure) stays on the page and says why', (
      tester,
    ) async {
      final auth = await pump(tester, nested: true);
      auth.finish.complete(failure);
      await tapAndConfirm(tester, 'Delete account', 'Delete account');
      expect(find.byType(AccountPage), findsOneWidget);
      expect(find.text(message), findsOneWidget);
    });
  }

  testWidgets('Sign out asks first; cancel keeps the account', (tester) async {
    final auth = await pump(tester, nested: true);
    await tester.ensureVisible(find.text('Sign out'));
    await tester.tap(find.text('Sign out'));
    await tester.pumpAndSettle();
    expect(find.text('Sign out?'), findsOneWidget);
    await tester.tap(find.text('Cancel'));
    await tester.pumpAndSettle();
    expect(auth.logouts, 0);
    expect(find.byType(AccountPage), findsOneWidget);
  });

  testWidgets('confirmed Sign out logs out and leaves the page', (
    tester,
  ) async {
    final auth = await pump(tester, nested: true);
    await tapAndConfirm(tester, 'Sign out', 'Sign out');
    expect(auth.logouts, 1);
    expect(find.byType(AccountPage), findsNothing);
  });
}

class _Auth extends AuthNotifier {
  _Auth(this.email);
  final String? email;
  int deletes = 0;
  int logouts = 0;
  final finish = Completer<DeleteFailure?>();

  @override
  AuthState build() =>
      AuthState(isLoggedIn: true, userId: 'u1', email: email, identifier: 'U');

  @override
  Future<void> logout() async => logouts++;

  @override
  Future<DeleteFailure?> deleteAccount() {
    deletes++;
    return finish.future;
  }
}

class _Enabled extends BackupEnabledNotifier {
  _Enabled(this.status, {this.initial = false});
  final BackupStatus? status;
  final bool initial;

  /// Every value the page asked the switch to take.
  final calls = <bool>[];

  @override
  bool build() => initial;

  @override
  Future<BackupStatus?> setEnabled(
    bool enabled, {
    bool seedBackup = true,
  }) async {
    calls.add(enabled);
    state = enabled;
    return enabled ? status : null;
  }
}

class _Controller implements WalletBackupController {
  _Controller({
    this.remoteThrows = false,
    this.info = const RemoteBackupInfo(exists: false),
    this.backUp = BackupStatus.ok,
    this.restore = RestoreOutcome.restored,
  });
  final bool remoteThrows;
  final RemoteBackupInfo info;
  final BackupStatus backUp;
  final RestoreOutcome restore;
  int backUps = 0;
  int restores = 0;

  @override
  Future<RemoteBackupInfo> remoteInfo() async {
    if (remoteThrows) throw Exception('boom');
    return info;
  }

  @override
  Future<BackupStatus> backUpNow() async {
    backUps++;
    return backUp;
  }

  @override
  Future<RestoreOutcome> restoreNow() async {
    restores++;
    return restore;
  }

  @override
  dynamic noSuchMethod(Invocation invocation) => super.noSuchMethod(invocation);
}
