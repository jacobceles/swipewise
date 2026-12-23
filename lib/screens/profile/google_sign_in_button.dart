import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:material_ui/material_ui.dart';

import '../../providers/auth_provider.dart';
import '../../providers/backup_provider.dart';
import '../../theme/app_theme.dart';
import '../../util/logger.dart';

/// Signs in with Google from Profile, for a first sign-in and for one that
/// ended ([AuthState.needsSignIn]), and shows why when it doesn't work.
///
/// A phone with no cards gets its backup straight away. Home does the same at
/// launch, but by then this phone had no account to ask for.
class GoogleSignInButton extends ConsumerWidget {
  const GoogleSignInButton({super.key});

  /// The button goes away once signed in, so everything needed afterwards is
  /// read first.
  Future<void> _signIn(BuildContext context, WidgetRef ref) async {
    final messenger = ScaffoldMessenger.of(context);
    final backup = ref.read(walletBackupControllerProvider);
    await ref.read(authProvider.notifier).signInWithGoogle();
    try {
      final message = switch (await backup.maybeAutoRestore()) {
        RestoreOutcome.restored => 'Wallet restored from your backup.',
        RestoreOutcome.needsAppUpdate =>
          'Update the app to restore this backup.',
        _ => null,
      };
      if (message != null) {
        messenger.showSnackBar(SnackBar(content: Text(message)));
      }
    } catch (e) {
      Log.w('backup', 'restore after sign-in failed', e);
    }
  }

  @override
  Widget build(BuildContext context, WidgetRef ref) {
    final palette = AppPalette.of(context);
    final auth = ref.watch(authProvider);
    return Column(
      mainAxisSize: MainAxisSize.min,
      children: [
        if (auth.error != null) ...[
          Text(
            auth.error!,
            textAlign: TextAlign.center,
            style: AppText.bodySm(color: palette.red),
          ),
          const SizedBox(height: 14),
        ],
        SizedBox(
          height: 44,
          child: FilledButton(
            style: FilledButton.styleFrom(
              backgroundColor: AppColors.foreground,
              foregroundColor: AppColors.onPrimary,
              padding: const EdgeInsets.symmetric(horizontal: 22),
              shape: const StadiumBorder(),
            ),
            onPressed: auth.isLoading ? null : () => _signIn(context, ref),
            child: auth.isLoading
                ? const SizedBox(
                    width: 20,
                    height: 20,
                    child: CircularProgressIndicator(strokeWidth: 2.5),
                  )
                : Row(
                    mainAxisSize: MainAxisSize.min,
                    children: [
                      Text(
                        'G',
                        style: AppText.titleMd(
                          color: AppColors.onPrimary,
                        ).copyWith(fontWeight: FontWeight.w800),
                      ),
                      const SizedBox(width: 10),
                      Flexible(
                        child: Text(
                          'Sign in with Google',
                          maxLines: 1,
                          overflow: TextOverflow.ellipsis,
                          style: AppText.bodyMd(
                            color: AppColors.onPrimary,
                          ).copyWith(fontWeight: FontWeight.w600),
                        ),
                      ),
                    ],
                  ),
          ),
        ),
      ],
    );
  }
}
