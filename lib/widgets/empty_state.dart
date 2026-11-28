import 'package:material_ui/material_ui.dart';

import '../theme/app_theme.dart';

/// The one full-screen "nothing to show here" body: an icon, what is
/// missing, an optional line on why or what next, and an optional action.
/// Its failure twin is `ErrorState`.
class EmptyState extends StatelessWidget {
  const EmptyState({
    super.key,
    required this.icon,
    required this.title,
    this.message,
    this.action,
  });

  final IconData icon;
  final String title;
  final String? message;

  /// A button, laid out 200 wide under the text.
  final Widget? action;

  @override
  Widget build(BuildContext context) {
    return Center(
      child: Padding(
        padding: const EdgeInsets.symmetric(horizontal: 32),
        child: Column(
          mainAxisSize: MainAxisSize.min,
          children: [
            Icon(
              icon,
              size: 56,
              color: AppColors.mutedFg.withValues(alpha: 0.5),
            ),
            const SizedBox(height: 16),
            Text(title, style: AppText.titleMd()),
            if (message != null) ...[
              const SizedBox(height: 8),
              Text(
                message!,
                style: AppText.bodySm(),
                textAlign: TextAlign.center,
              ),
            ],
            if (action != null) ...[
              const SizedBox(height: 16),
              SizedBox(width: 200, child: action),
            ],
          ],
        ),
      ),
    );
  }
}
