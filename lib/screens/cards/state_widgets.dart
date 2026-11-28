part of 'cards_screen.dart';

class _LoadingBody extends StatelessWidget {
  const _LoadingBody({required this.palette});
  final AppPalette palette;

  @override
  Widget build(BuildContext context) {
    return ListView(
      padding: const EdgeInsets.all(20),
      children: [
        Row(
          children: [
            Expanded(child: _skel(palette, h: 64)),
            const SizedBox(width: 10),
            Expanded(child: _skel(palette, h: 64)),
            const SizedBox(width: 10),
            Expanded(child: _skel(palette, h: 64)),
          ],
        ),
        const SizedBox(height: 16),
        _skel(palette, h: 44),
        const SizedBox(height: 20),
        for (var i = 0; i < 3; i++) ...[
          _skel(palette, h: 120),
          const SizedBox(height: 12),
        ],
      ],
    );
  }

  Widget _skel(AppPalette palette, {required double h}) {
    return Container(
      height: h,
      decoration: BoxDecoration(
        color: palette.secondary,
        borderRadius: BorderRadius.circular(kRadiusS),
      ),
    );
  }
}

class _EmptyBody extends ConsumerWidget {
  const _EmptyBody({required this.palette});
  final AppPalette palette;

  @override
  Widget build(BuildContext context, WidgetRef ref) {
    final isPro = ref.watch(proEntitlementProvider);
    return Center(
      child: Padding(
        padding: const EdgeInsets.symmetric(horizontal: 32),
        child: Column(
          mainAxisSize: MainAxisSize.min,
          children: [
            Icon(
              LucideIcons.creditCard,
              size: 56,
              color: palette.muted.withValues(alpha: 0.5),
            ),
            const SizedBox(height: 16),
            Text(
              isPro ? 'No banks linked yet' : 'No cards yet',
              style: AppText.titleMd(),
            ),
            const SizedBox(height: 8),
            Text(
              isPro
                  ? 'Connect a bank or add a card manually to get started.'
                  : 'Add the cards you carry and we’ll tell you which one to '
                        'use at every store.',
              style: AppText.bodySm(),
              textAlign: TextAlign.center,
            ),
            const SizedBox(height: 16),
            SizedBox(
              width: 200,
              child: ElevatedButton.icon(
                onPressed: () {
                  if (!isPro) {
                    context.push('/add-cards');
                  } else if (_canLinkBank(context, ref)) {
                    context.push('/add-bank');
                  }
                },
                icon: const Icon(LucideIcons.plus, size: 18),
                label: Text(isPro ? 'Add bank' : 'Add cards'),
              ),
            ),
          ],
        ),
      ),
    );
  }
}

class _SyncFailedBody extends StatelessWidget {
  const _SyncFailedBody({required this.palette, required this.onRetry});
  final AppPalette palette;
  final VoidCallback onRetry;

  @override
  Widget build(BuildContext context) {
    return Center(
      child: Padding(
        padding: const EdgeInsets.symmetric(horizontal: 32),
        child: Column(
          mainAxisSize: MainAxisSize.min,
          children: [
            Icon(
              LucideIcons.triangleAlert,
              size: 56,
              color: palette.muted.withValues(alpha: 0.5),
            ),
            const SizedBox(height: 16),
            Text("We couldn't finish setting up", style: AppText.titleMd()),
            const SizedBox(height: 8),
            Text(
              'Your bank linked, but the sync ran into a problem. '
              'Check your connection and try again.',
              style: AppText.bodySm(),
              textAlign: TextAlign.center,
            ),
            const SizedBox(height: 16),
            SizedBox(
              width: 200,
              child: ElevatedButton.icon(
                onPressed: onRetry,
                icon: const Icon(LucideIcons.refreshCw, size: 18),
                label: const Text('Try again'),
              ),
            ),
          ],
        ),
      ),
    );
  }
}

class _FilteredEmpty extends StatelessWidget {
  const _FilteredEmpty({required this.palette});
  final AppPalette palette;

  @override
  Widget build(BuildContext context) {
    return Padding(
      padding: const EdgeInsets.symmetric(vertical: 40),
      child: Column(
        children: [
          Icon(
            LucideIcons.searchX,
            size: 36,
            color: palette.muted.withValues(alpha: 0.5),
          ),
          const SizedBox(height: 8),
          Text('No cards match', style: AppText.bodyMd(color: palette.muted)),
        ],
      ),
    );
  }
}
