import 'package:material_ui/material_ui.dart';

import '../theme/app_theme.dart';

/// One line of a disclosure: an icon and what happens to the data.
typedef DisclosurePoint = (IconData icon, String text);

/// What a permission's data is for and where it goes, one line each, under the
/// sentence that says it is collected.
class DisclosurePoints extends StatelessWidget {
  const DisclosurePoints({
    super.key,
    required this.points,
    required this.color,
  });
  final List<DisclosurePoint> points;
  final Color color;

  @override
  Widget build(BuildContext context) => Column(
    crossAxisAlignment: CrossAxisAlignment.stretch,
    children: [
      for (final (icon, text) in points)
        Padding(
          padding: const EdgeInsets.only(top: 10),
          child: Row(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Padding(
                padding: const EdgeInsets.fromLTRB(1, 2, 11, 0),
                child: Icon(icon, size: 16, color: color),
              ),
              Expanded(
                child: Text(
                  text,
                  style: AppText.bodyMd(color: AppColors.foreground),
                ),
              ),
            ],
          ),
        ),
    ],
  );
}

/// A prominent disclosure as a dialog, for asks outside the setup flow. Pops
/// true only on "Agree". Wireframe: "Location disclosure, outside setup".
class DisclosureDialog extends StatelessWidget {
  const DisclosureDialog({
    super.key,
    required this.icon,
    required this.title,
    required this.lead,
    required this.points,
    this.note,
    this.accept = 'Agree',
  });
  final IconData icon;
  final String title;
  final String lead;
  final List<DisclosurePoint> points;
  final String? note;
  final String accept;

  @override
  Widget build(BuildContext context) => Dialog(
    backgroundColor: AppColors.sheet,
    insetPadding: const EdgeInsets.all(24),
    shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(24)),
    child: Padding(
      padding: const EdgeInsets.fromLTRB(24, 24, 24, 16),
      child: Column(
        mainAxisSize: MainAxisSize.min,
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          // Scrolls at large text sizes; the answers stay in view.
          Flexible(
            child: SingleChildScrollView(
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  CircleAvatar(
                    radius: 24,
                    backgroundColor: AppColors.obInkTeal,
                    child: Icon(icon, size: 22, color: AppColors.obTeal),
                  ),
                  const SizedBox(height: 16),
                  Text(
                    title,
                    style: AppText.titleLg().copyWith(
                      fontWeight: FontWeight.w700,
                    ),
                  ),
                  const SizedBox(height: 8),
                  Text(
                    lead,
                    style: AppText.bodyMd(color: AppColors.foreground),
                  ),
                  DisclosurePoints(points: points, color: AppColors.obTeal),
                  if (note != null) ...[
                    const SizedBox(height: 10),
                    Text(
                      note!,
                      style: AppText.bodyMd(color: AppColors.mutedFg),
                    ),
                  ],
                ],
              ),
            ),
          ),
          const SizedBox(height: 20),
          FilledButton(
            style: FilledButton.styleFrom(
              backgroundColor: AppColors.primary,
              foregroundColor: AppColors.onPrimary,
              minimumSize: const Size.fromHeight(44),
              shape: const StadiumBorder(),
            ),
            onPressed: () => Navigator.pop(context, true),
            child: Text(
              accept,
              style: AppText.bodyMd(
                color: AppColors.onPrimary,
              ).copyWith(fontWeight: FontWeight.w600),
            ),
          ),
          const SizedBox(height: 4),
          TextButton(
            onPressed: () => Navigator.pop(context, false),
            child: Text(
              'Not now',
              style: AppText.bodyMd(
                color: AppColors.foreground,
              ).copyWith(fontWeight: FontWeight.w600),
            ),
          ),
        ],
      ),
    ),
  );
}
