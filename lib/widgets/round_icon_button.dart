import 'package:material_ui/material_ui.dart';

import '../theme/app_theme.dart';

/// The 36 px round icon control of the top bars (Cards "+", Advisor search
/// and filters). Drawn at 36 but hit-tested at 48 dp, the minimum touch
/// target, and named by [tooltip] for screen readers. Its layout box is
/// 48 × 48: the 6 dp margin is part of the button.
class RoundIconButton extends StatelessWidget {
  const RoundIconButton({
    super.key,
    required this.icon,
    required this.tooltip,
    required this.onPressed,
    this.background = AppColors.secondary,
    this.foreground = AppColors.foreground,
  });

  final IconData icon;
  final String tooltip;
  final VoidCallback onPressed;
  final Color background;
  final Color foreground;

  @override
  Widget build(BuildContext context) {
    return IconButton(
      onPressed: onPressed,
      tooltip: tooltip,
      icon: Icon(icon, size: 18),
      style: IconButton.styleFrom(
        backgroundColor: background,
        foregroundColor: foreground,
        fixedSize: const Size.square(36),
        minimumSize: const Size.square(36),
        padding: EdgeInsets.zero,
        tapTargetSize: MaterialTapTargetSize.padded,
        visualDensity: VisualDensity.standard,
      ),
    );
  }
}
