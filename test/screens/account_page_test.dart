import 'dart:async';

import 'package:flutter/rendering.dart' show RenderParagraph;
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:google_fonts/google_fonts.dart';
import 'package:material_ui/material_ui.dart';
import 'package:swipewise/api/account_delete_client.dart';
import 'package:swipewise/providers/auth_provider.dart';
import 'package:swipewise/providers/backup_provider.dart';
import 'package:swipewise/providers/entitlement_provider.dart';
import 'package:swipewise/screens/profile/account_page.dart';
import 'package:swipewise/screens/profile_screen.dart';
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
    bool needsSignIn = false,
    double textScale = 1,
  }) async {
    final auth = _Auth(email, needsSignIn: needsSignIn);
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
          builder: (context, child) => MediaQuery(
            data: MediaQuery.of(context)
                .copyWith(textScaler: TextScaler.linear(textScale)),
            child: child!,
          ),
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

  testWidgets('Back up now asks before it would lose cards', (tester) async {
    final controller = _Controller(
      info: const RemoteBackupInfo(exists: true, cardsNotOnThisPhone: 2),
    );
    await pump(
      tester,
      controller: controller,
      enabled: _Enabled(null, initial: true),
    );
    await tester.tap(find.text('Back up now'));
    await tester.pumpAndSettle();
    expect(find.textContaining('has 2 cards that this phone'), findsOneWidget);
    await tester.tap(find.text('Cancel'));
    await tester.pumpAndSettle();
    expect(controller.backUps, 0);
    await tapAndConfirm(tester, 'Back up now', 'Replace');
    expect(controller.backUps, 1);
  });

  testWidgets('Restore names the backup it would bring, not the last upload '
      'from this phone', (tester) async {
    await pump(
      tester,
      controller: _Controller(
        info: RemoteBackupInfo(
          exists: true,
          capturedAt: DateTime(2020, 3, 4),
          cards: 8,
        ),
      ),
    );
    await tester.tap(find.text('Restore…'));
    await tester.pumpAndSettle();
    expect(find.textContaining('from 4 Mar (8 cards)'), findsOneWidget);
  });

  testWidgets('Restore with no backup says so without asking', (tester) async {
    final controller = _Controller(info: const RemoteBackupInfo(exists: false));
    await pump(tester, controller: controller);
    await tester.tap(find.text('Restore…'));
    await tester.pumpAndSettle();
    expect(find.text('No backup found for your account.'), findsOneWidget);
    expect(find.text('Restore from backup?'), findsNothing);
    expect(controller.restores, 0);
  });

  testWidgets('a lost session offers a new sign-in instead of backup buttons '
      'that cannot work', (tester) async {
    final auth = await pump(tester, needsSignIn: true);
    expect(find.text('Back up now'), findsNothing);
    expect(find.text('Restore…'), findsNothing);
    expect(find.textContaining('Your cards are still here'), findsOneWidget);
    await tester.tap(find.text('Sign in with Google'));
    await tester.pumpAndSettle();
    expect(auth.signIns, 1);
    expect(find.text('Sign in with Google'), findsNothing);
    expect(find.text('Back up now'), findsOneWidget);
  });

  testWidgets('Profile says when a new sign-in is needed', (tester) async {
    for (final (needsSignIn, line) in [
      (true, 'Sign in again'),
      (false, 'Backup is off'),
    ]) {
      await tester.pumpWidget(
        ProviderScope(
          key: ValueKey(needsSignIn),
          overrides: [
            authProvider.overrideWith(
              () => _Auth('a@b.c', needsSignIn: needsSignIn),
            ),
            backupEnabledProvider.overrideWith(() => _Enabled(null)),
            lastBackupAtProvider.overrideWith((_) async => null),
            backupHeldCardsProvider.overrideWith((_) async => 0),
            backupNeedsAppUpdateProvider.overrideWith((_) async => false),
          ],
          child: MaterialApp(
            theme: darkTheme(),
            home: const Scaffold(body: BackupLine()),
          ),
        ),
      );
      await tester.pumpAndSettle();
      expect(find.text(line), findsOneWidget);
    }
  });

  testWidgets('a refused sign-in says why on the page', (tester) async {
    final auth = await pump(tester, needsSignIn: true);
    auth.signInError = 'The cards on this phone belong to a@b.c.';
    await tester.tap(find.text('Sign in with Google'));
    await tester.pumpAndSettle();
    expect(find.text(auth.signInError!), findsOneWidget);
    expect(find.text('Sign in with Google'), findsOneWidget);
  });

  testWidgets('signing in on an empty phone brings the wallet back at once', (
    tester,
  ) async {
    final controller = _Controller(autoRestore: RestoreOutcome.restored);
    await pump(tester, needsSignIn: true, controller: controller);
    await tester.tap(find.text('Sign in with Google'));
    await tester.pumpAndSettle();
    expect(find.text('Wallet restored from your backup.'), findsOneWidget);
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

  testWidgets("the deletion question fits Android's largest text", (
    tester,
  ) async {
    await pump(tester, textScale: 2);
    await tester.binding.setSurfaceSize(const Size(400, 3000));
    await tester.pumpAndSettle();
    await tester.tap(find.text('Delete account'));
    await tester.pumpAndSettle();
    // Only the question is judged here, on a small phone.
    await tester.binding.setSurfaceSize(const Size(320, 640));
    await tester.pumpAndSettle();
    expect(tester.takeException(), isNull);
    for (final answer in ['Delete account', 'Keep my account']) {
      final label = find.descendant(
        of: find.byType(Dialog),
        matching: find.text(answer),
      );
      final button = find.ancestor(
        of: label,
        matching: find.byWidgetPredicate((w) => w is ButtonStyleButton),
      );
      expect(label.hitTestable(), findsOneWidget, reason: answer);
      final box = tester.getRect(button);
      final text = tester.getRect(label);
      final needed = tester
          .renderObject<RenderParagraph>(
            find.descendant(of: label, matching: find.byType(RichText)),
          )
          .getMaxIntrinsicHeight(text.width);
      expect(box.height, greaterThanOrEqualTo(needed), reason: answer);
    }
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
    (
      DeleteFailure.unavailable,
      "You're not signed in. Sign in to delete your online account, or sign "
          'out to clear this phone.',
    ),
    (
      DeleteFailure.accountLeft,
      "Your online data is deleted, but we couldn't confirm that your account "
          'is too. Try again.',
    ),
    (
      DeleteFailure.phoneNotCleared,
      'Your account is deleted, but your wallet is still on this phone. Sign '
          'out to clear it.',
    ),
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
    expect(find.byType(SnackBar), findsNothing);
  });

  testWidgets('without a session, both ways out are on the page', (
    tester,
  ) async {
    final auth = await pump(tester, nested: true, needsSignIn: true);
    auth.finish.complete(DeleteFailure.unavailable);
    await tapAndConfirm(tester, 'Delete account', 'Delete account');
    expect(find.textContaining("You're not signed in."), findsOneWidget);
    expect(find.text('Sign in with Google'), findsOneWidget);
    await tapAndConfirm(tester, 'Sign out', 'Sign out');
    expect(auth.logouts, 1);
  });

  for (final failure in [
    DeleteFailure.unavailable,
    DeleteFailure.accountLeft,
  ]) {
    testWidgets("the message for $failure fits Android's largest text", (
      tester,
    ) async {
      final auth = await pump(tester, needsSignIn: true, textScale: 2);
      await tester.binding.setSurfaceSize(const Size(400, 3000));
      await tester.pumpAndSettle();
      await tapAndConfirm(tester, 'Delete account', 'Delete account');
      // Only the message is judged here, on a small phone.
      await tester.binding.setSurfaceSize(const Size(320, 640));
      await tester.pumpAndSettle();
      auth.finish.complete(failure);
      await tester.pumpAndSettle();
      expect(tester.takeException(), isNull);
      final message = find.descendant(
        of: find.byType(SnackBar),
        matching: find.byType(RichText),
      );
      final screen = tester.getRect(find.byType(AccountPage));
      final text = tester.getRect(message);
      expect(screen.contains(text.topLeft), isTrue);
      expect(screen.contains(text.bottomRight), isTrue);
      expect(
        tester.renderObject<RenderParagraph>(message).didExceedMaxLines,
        isFalse,
      );
    });
  }

  testWidgets('a sign-out that failed says so', (tester) async {
    final auth = await pump(tester, nested: true);
    auth.signsOut = false;
    await tapAndConfirm(tester, 'Sign out', 'Sign out');
    expect(
      find.text(
        "Couldn't sign out. Your wallet is still on this phone. Try again.",
      ),
      findsOneWidget,
    );
  });
}

class _Auth extends AuthNotifier {
  _Auth(this.email, {this.needsSignIn = false});
  final String? email;
  final bool needsSignIn;
  String? signInError;
  int signIns = 0;
  int deletes = 0;
  int logouts = 0;
  bool signsOut = true;
  final finish = Completer<DeleteFailure?>();

  @override
  AuthState build() => AuthState(
    isLoggedIn: true,
    userId: 'u1',
    email: email,
    identifier: 'U',
    needsSignIn: needsSignIn,
  );

  @override
  Future<void> signInWithGoogle() async {
    signIns++;
    state = state.copyWith(
      needsSignIn: signInError != null,
      error: signInError,
    );
  }

  @override
  Future<bool> logout() async {
    logouts++;
    return signsOut;
  }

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
    this.info = const RemoteBackupInfo(exists: true),
    this.autoRestore = RestoreOutcome.nothingToRestore,
    this.backUp = BackupStatus.ok,
    this.restore = RestoreOutcome.restored,
  });
  final bool remoteThrows;
  final RemoteBackupInfo info;
  final RestoreOutcome autoRestore;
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
  Future<RestoreOutcome> maybeAutoRestore() async => autoRestore;

  @override
  Future<RestoreOutcome> restoreNow() async {
    restores++;
    return restore;
  }

  @override
  dynamic noSuchMethod(Invocation invocation) => super.noSuchMethod(invocation);
}
