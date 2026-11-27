import 'package:material_ui/material_ui.dart';

import '../theme/app_theme.dart';

/// Shown instead of the app when the database on this phone was written by a
/// newer build (`DatabaseDowngradeException`). The wallet lives only on the
/// device, so nothing is deleted unless the user chooses "Reset app data".
class DatabaseDowngradeApp extends StatelessWidget {
  const DatabaseDowngradeApp({super.key, required this.onReset});

  /// Deletes the local data and starts the app fresh.
  final Future<void> Function() onReset;

  @override
  Widget build(BuildContext context) {
    return MaterialApp(
      title: 'SwipeWise',
      theme: darkTheme(),
      themeMode: ThemeMode.dark,
      home: _DowngradeScreen(onReset: onReset),
    );
  }
}

class _DowngradeScreen extends StatelessWidget {
  const _DowngradeScreen({required this.onReset});

  final Future<void> Function() onReset;

  Future<void> _confirmReset(BuildContext context) async {
    final palette = AppPalette.of(context);
    final confirmed = await showDialog<bool>(
      context: context,
      builder: (ctx) => AlertDialog(
        backgroundColor: AppColors.sheet,
        title: Text('Reset app data?', style: AppText.titleMd()),
        content: Text(
          'Deletes the cards, settings and transactions on this phone. '
          'This cannot be undone.',
          style: AppText.bodySm(color: palette.muted),
        ),
        actions: [
          TextButton(
            onPressed: () => Navigator.of(ctx).pop(false),
            child: const Text('Cancel'),
          ),
          TextButton(
            onPressed: () => Navigator.of(ctx).pop(true),
            child: Text('Reset', style: AppText.bodyMd(color: palette.red)),
          ),
        ],
      ),
    );
    if (confirmed == true) await onReset();
  }

  @override
  Widget build(BuildContext context) {
    final palette = AppPalette.of(context);
    return Scaffold(
      body: SafeArea(
        child: Padding(
          padding: const EdgeInsets.all(24),
          child: Column(
            mainAxisAlignment: MainAxisAlignment.center,
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Text("Can't open your data", style: AppText.titleLg()),
              const SizedBox(height: 12),
              Text(
                'The data on this phone was saved by a newer version of '
                'SwipeWise. Install the latest version to keep it, or reset '
                'the app data to start over.',
                style: AppText.bodyMd(color: palette.muted),
              ),
              const SizedBox(height: 24),
              TextButton(
                onPressed: () => _confirmReset(context),
                child: Text(
                  'Reset app data',
                  style: AppText.bodyMd(color: palette.red),
                ),
              ),
            ],
          ),
        ),
      ),
    );
  }
}
