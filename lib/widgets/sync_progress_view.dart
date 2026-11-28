import 'dart:async';

import 'package:lucide_icons_flutter/lucide_icons.dart';
import 'package:material_ui/material_ui.dart';

import '../theme/app_theme.dart';

enum ProgressStepState { pending, active, done, failed }

class ProgressStep {
  const ProgressStep({required this.label, required this.state});
  final String label;
  final ProgressStepState state;
}

/// The "this takes a while" page shared by a bank connecting
/// (`BankConnectBody`) and the first sync (`FirstSyncBody`): a title, a
/// progress bar, a step checklist, a rotating tip, and a footer caption.
/// The waits run to tens of seconds, and a lone spinner reads as stuck.
class SyncProgressView extends StatelessWidget {
  const SyncProgressView({
    super.key,
    required this.title,
    required this.progress,
    required this.steps,
    required this.tips,
    required this.footer,
    this.padding = const EdgeInsets.fromLTRB(20, 16, 20, 16),
  });

  final String title;

  /// Fraction done, or null for an indeterminate bar.
  final double? progress;
  final List<ProgressStep> steps;
  final List<String> tips;
  final String footer;
  final EdgeInsets padding;

  @override
  Widget build(BuildContext context) {
    return Padding(
      padding: padding,
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          Expanded(
            child: Column(
              mainAxisAlignment: MainAxisAlignment.center,
              crossAxisAlignment: CrossAxisAlignment.stretch,
              children: [
                Text(
                  title,
                  style: AppText.titleMd().copyWith(
                    fontWeight: FontWeight.w700,
                    fontSize: 18,
                  ),
                ),
                const SizedBox(height: 12),
                ClipRRect(
                  borderRadius: BorderRadius.circular(3),
                  child: LinearProgressIndicator(
                    value: progress,
                    minHeight: 6,
                    backgroundColor: AppColors.secondary,
                    valueColor: const AlwaysStoppedAnimation<Color>(
                      AppColors.primary,
                    ),
                  ),
                ),
                const SizedBox(height: 16),
                for (final step in steps)
                  Padding(
                    padding: const EdgeInsets.symmetric(vertical: 4),
                    child: _StepRow(step: step),
                  ),
                const SizedBox(height: 24),
                _TipCarousel(tips: tips),
              ],
            ),
          ),
          Text(
            footer,
            style: AppText.bodySm(color: AppColors.mutedFg),
            textAlign: TextAlign.center,
          ),
        ],
      ),
    );
  }
}

class _StepRow extends StatelessWidget {
  const _StepRow({required this.step});
  final ProgressStep step;

  @override
  Widget build(BuildContext context) {
    final Widget leading = switch (step.state) {
      ProgressStepState.done => const Icon(
        LucideIcons.circleCheck,
        size: 18,
        color: AppColors.green,
      ),
      ProgressStepState.failed => const Icon(
        LucideIcons.circleAlert,
        size: 18,
        color: AppColors.red,
      ),
      ProgressStepState.active => const SizedBox(
        width: 18,
        height: 18,
        child: CircularProgressIndicator(strokeWidth: 2),
      ),
      ProgressStepState.pending => const Icon(
        LucideIcons.circle,
        size: 18,
        color: AppColors.mutedFg,
      ),
    };
    final textColor = step.state == ProgressStepState.pending
        ? AppColors.mutedFg
        : AppColors.foreground;
    return Row(
      children: [
        leading,
        const SizedBox(width: 10),
        Expanded(
          child: Text(step.label, style: AppText.bodyMd(color: textColor)),
        ),
      ],
    );
  }
}

class _TipCarousel extends StatefulWidget {
  const _TipCarousel({required this.tips});
  final List<String> tips;

  @override
  State<_TipCarousel> createState() => _TipCarouselState();
}

class _TipCarouselState extends State<_TipCarousel> {
  // Fake-infinite carousel: start at a large multiple of the tip count
  // and always animate forward by one page. Mapping the absolute page
  // back through `% tips.length` keeps the visible tip + dot indicator
  // correct. Going forward forever avoids the old "backwards sweep
  // across 4 pages in 450ms" jolt that happened when `animateToPage(0)`
  // was called from page 4.
  static const _carouselOrigin = 10000;

  late final Timer _tipTimer;
  final _pageController = PageController(initialPage: _carouselOrigin);
  int _tipIndex = 0;

  @override
  void initState() {
    super.initState();
    // 9s interval: long enough to actually read a tip, short enough that
    // the screen still feels alive during a slow Sophtron Polling stretch.
    _tipTimer = Timer.periodic(const Duration(seconds: 9), (_) {
      if (!mounted || !_pageController.hasClients) return;
      final current = _pageController.page?.round() ?? _carouselOrigin;
      _pageController.animateToPage(
        current + 1,
        duration: const Duration(milliseconds: 450),
        curve: Curves.easeInOut,
      );
    });
  }

  @override
  void dispose() {
    _tipTimer.cancel();
    _pageController.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final tips = widget.tips;
    return Container(
      padding: const EdgeInsets.all(20),
      decoration: BoxDecoration(
        color: AppColors.card,
        borderRadius: BorderRadius.circular(kRadiusM),
      ),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          Text(
            'TIP',
            style: AppText.labelSm(
              color: AppColors.primary,
            ).copyWith(fontWeight: FontWeight.w700, letterSpacing: 0.5),
          ),
          const SizedBox(height: 8),
          // Fixed height so PageView has bounded vertical space. Sized to
          // fit ~3 lines of bodyMd - the longest tips wrap to 2 lines on
          // typical phone widths, with some padding.
          SizedBox(
            height: 64,
            child: PageView.builder(
              controller: _pageController,
              // No itemCount → the PageView can scroll indefinitely in
              // either direction. Combined with the controller's large
              // `initialPage` and the modulo in `itemBuilder`, this gives
              // a true loop where last→first is just one more forward
              // page, not an animated rewind.
              onPageChanged: (i) => setState(() => _tipIndex = i % tips.length),
              itemBuilder: (_, i) =>
                  Text(tips[i % tips.length], style: AppText.bodyMd()),
            ),
          ),
          const SizedBox(height: 12),
          Row(
            mainAxisAlignment: MainAxisAlignment.center,
            children: [
              for (var i = 0; i < tips.length; i++) ...[
                Container(
                  width: 6,
                  height: 6,
                  decoration: BoxDecoration(
                    color: i == _tipIndex
                        ? AppColors.primary
                        : AppColors.mutedFg,
                    shape: BoxShape.circle,
                  ),
                ),
                if (i < tips.length - 1) const SizedBox(width: 6),
              ],
            ],
          ),
        ],
      ),
    );
  }
}
