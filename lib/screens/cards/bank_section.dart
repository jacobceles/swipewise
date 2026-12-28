part of 'cards_screen.dart';

class _BankSection extends ConsumerStatefulWidget {
  const _BankSection({
    required this.groupKey,
    required this.label,
    required this.subtitle,
    required this.institutionId,
    required this.connection,
    required this.cards,
    required this.autoExpand,
    this.offerBank,
  });

  /// The bank whose offers row this section carries.
  final OfferBank? offerBank;

  /// Stable group identity (institution_id for Sophtron-sourced banks,
  /// the manual sentinel for the Manual bucket). Drives connection
  /// lookup; never displayed.
  final String groupKey;

  /// Human-visible bank name in the section header.
  final String label;

  /// "Automatic · 3 cards", "Automatic 2 · 1 card", "Manual · 2 cards".
  final String subtitle;

  /// The one login this section is (status, Reconnect, Disconnect act on
  /// it alone). Null for manual groups and for a bank with no live login.
  final BankConnectionRow? connection;

  /// `null` for the Manual group; the Sophtron `InstitutionID` otherwise.
  final String? institutionId;

  final List<CardSummary> cards;
  final bool autoExpand;

  @override
  ConsumerState<_BankSection> createState() => _BankSectionState();
}

class _BankSectionState extends ConsumerState<_BankSection> {
  late bool _expanded = widget.autoExpand;

  @override
  Widget build(BuildContext context) {
    final palette = AppPalette.of(context);
    final conn = widget.connection;
    // A manual group is either the legacy bucket (no institution at all) or
    // one whose cards are all `source='manual'`. The second half matters:
    // manually-added cards carry a synthetic `manual:<issuer>` institution id,
    // so testing only for a null id classified every one of them as a bank —
    // and then, finding no connection row, as an *orphaned* bank. The whole
    // wallet rendered under "This bank isn't linked anymore" with a Reconnect
    // button, which in a free build points at a route that doesn't exist.
    final isManual =
        widget.institutionId == null ||
        widget.cards.every((c) => c.source == 'manual');
    // Both states are bank-connection states, and both branches render a
    // button offering to reconnect a bank. Without Pro neither state can
    // arise (every card is manual, and there are no `bank_connections` rows),
    // but that is a runtime invariant several files away — anchoring on
    // entitlement makes the whole branch fail closed instead.
    final isPro = ref.watch(proEntitlementProvider);
    final isBroken = isPro && conn?.lastSyncStatus == 'failed';
    // The last sync couldn't refresh from the bank and replayed old data.
    // Informational only: syncing carries on and the next good refresh clears it.
    final isStale = isPro && conn?.lastSyncStatus == 'stale';
    // Orphan: cards present + non-Manual + no live connection row. The
    // user disconnected, or the bank was wiped server-side.
    final isOrphan = isPro && !isManual && conn == null;
    final memberId = conn?.userInstitutionId;
    final lastSyncedAt = conn?.lastSyncedAt;

    final credit = widget.cards.where((c) => c.isCreditCard);
    final totalBalance = credit.fold<double>(0, (a, c) => a + c.balance);
    final totalLimit = credit
        .where((c) => c.creditLimit != null)
        .fold<double>(0, (a, c) => a + c.creditLimit!);
    final available = credit
        .where((c) => c.creditLimit != null)
        .fold<double>(
          0,
          (a, c) => a + (c.creditAvailable ?? (c.creditLimit! - c.balance)),
        )
        .clamp(0, double.infinity)
        .toDouble();

    // Prefer the institution_logo from bank_connections (link-time
    // URL or v1-lookup refresh) over the per-card copy, since not every
    // card row has it populated.
    final logoUrl =
        conn?.institutionLogo ??
        widget.cards
            .where(
              (c) => c.institutionLogo != null && c.institutionLogo!.isNotEmpty,
            )
            .firstOrNull
            ?.institutionLogo;

    final dimCards = isBroken || isOrphan;

    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        Padding(
          padding: const EdgeInsets.symmetric(vertical: 4),
          child: Row(
            children: [
              // Header tap zone (logo + name + count) → bank info sheet.
              // The chevron is a separate tap target for expand/collapse.
              Expanded(
                child: GestureDetector(
                  behavior: HitTestBehavior.opaque,
                  // Manual groups get the delete confirmation instead of the
                  // bank sheet: Reconnect and sync metadata mean nothing for a
                  // wallet the user typed in, but "remove all of these" is the
                  // same need Disconnect serves for a linked bank.
                  onTap: isManual
                      ? () => _confirmDeleteManualGroup(
                          context,
                          ref,
                          widget.label,
                          widget.cards,
                        )
                      : isOrphan
                      ? null
                      : () => _openBankInfoSheet(
                          context: context,
                          ref: ref,
                          bank: widget.label,
                          logoUrl: logoUrl,
                          memberId: memberId,
                          institutionId: widget.institutionId,
                          lastSyncedAt: lastSyncedAt,
                        ),
                  child: Row(
                    children: [
                      _BankLogo(bank: widget.label, logoUrl: logoUrl),
                      const SizedBox(width: 12),
                      Expanded(
                        child: Column(
                          crossAxisAlignment: CrossAxisAlignment.start,
                          children: [
                            Text(widget.label, style: AppText.titleMd()),
                            const SizedBox(height: 2),
                            Text(widget.subtitle, style: AppText.bodySm()),
                          ],
                        ),
                      ),
                    ],
                  ),
                ),
              ),
              GestureDetector(
                onTap: () => setState(() => _expanded = !_expanded),
                child: Container(
                  width: 36,
                  height: 36,
                  alignment: Alignment.center,
                  child: Icon(
                    _expanded ? LucideIcons.chevronUp : LucideIcons.chevronDown,
                    size: 24,
                    color: palette.muted,
                  ),
                ),
              ),
            ],
          ),
        ),
        const SizedBox(height: 12),
        if (isOrphan) ...[
          _OrphanBanner(palette: palette),
          const SizedBox(height: 10),
          SizedBox(
            height: 44,
            width: double.infinity,
            child: ElevatedButton(
              onPressed: () {
                if (_canLinkBank(context)) context.push('/add-bank');
              },
              child: const Text('Reconnect bank'),
            ),
          ),
          const SizedBox(height: 10),
          SizedBox(
            height: 44,
            width: double.infinity,
            child: OutlinedButton(
              onPressed: () => _confirmRemoveOrphan(
                context: context,
                ref: ref,
                bank: widget.label,
                institutionId: widget.institutionId!,
              ),
              style: OutlinedButton.styleFrom(
                foregroundColor: palette.red,
                side: BorderSide(color: palette.red),
              ),
              child: const Text('Remove cards'),
            ),
          ),
        ] else if (isBroken) ...[
          // Broken state replaces (not overlays) the normal stats row.
          // Goal: impossible to miss - a small icon was too easy to skip.
          _BrokenBanner(palette: palette),
          const SizedBox(height: 10),
          _ReconnectButton(
            bank: widget.label,
            institutionId: widget.institutionId,
            memberId: memberId,
            logoUrl: logoUrl,
          ),
          if (lastSyncedAt != null) ...[
            const SizedBox(height: 8),
            Text(
              'Last synced ${_relativeDate(lastSyncedAt)}',
              style: AppText.bodySm(color: palette.muted),
            ),
          ],
        ] else if (isPro) ...[
          Row(
            children: [
              Expanded(
                child: _MiniStat(label: 'Used', value: _money(totalBalance)),
              ),
              const SizedBox(width: 8),
              Expanded(
                child: _MiniStat(label: 'Limit', value: _money(totalLimit)),
              ),
              const SizedBox(width: 8),
              Expanded(
                child: _MiniStat(
                  label: 'Available',
                  value: _money(available),
                  valueColor: palette.green,
                ),
              ),
            ],
          ),
          if (isStale) ...[
            const SizedBox(height: 8),
            Row(
              children: [
                Icon(LucideIcons.triangleAlert, size: 14, color: palette.amber),
                const SizedBox(width: 6),
                Expanded(
                  child: Text(
                    lastSyncedAt == null
                        ? "Couldn't update from ${widget.label}"
                        : "Couldn't update from ${widget.label} · showing data "
                              'from ${_relativeDate(lastSyncedAt)}',
                    style: AppText.bodySm(color: palette.amber),
                  ),
                ),
              ],
            ),
          ],
        ],
        if (widget.offerBank case final bank?) OfferBankRow(bank),
        if (_expanded) ...[
          const SizedBox(height: 12),
          for (final c in widget.cards)
            Padding(
              padding: const EdgeInsets.only(bottom: 12),
              child: Opacity(
                opacity: dimCards ? 0.5 : 1.0,
                child: _CardRow(card: c, hideUtilization: isOrphan),
              ),
            ),
        ],
      ],
    );
  }
}

class _OrphanBanner extends StatelessWidget {
  const _OrphanBanner({required this.palette});
  final AppPalette palette;

  @override
  Widget build(BuildContext context) {
    return Container(
      padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 12),
      decoration: BoxDecoration(
        color: AppColors.card,
        borderRadius: BorderRadius.circular(kRadiusS),
        border: Border.all(color: palette.border),
      ),
      child: Row(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Icon(LucideIcons.unlink, size: 18, color: palette.muted),
          const SizedBox(width: 10),
          Expanded(
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Text(
                  'Not connected',
                  style: AppText.bodyMd().copyWith(fontWeight: FontWeight.w600),
                ),
                const SizedBox(height: 2),
                Text(
                  "This bank isn't linked anymore. Reconnect to resume "
                  'syncing or remove the leftover cards.',
                  style: AppText.bodySm(color: palette.muted),
                ),
              ],
            ),
          ),
        ],
      ),
    );
  }
}

Future<void> _confirmRemoveOrphan({
  required BuildContext context,
  required WidgetRef ref,
  required String bank,
  required String institutionId,
}) async {
  final palette = AppPalette.of(context);
  final messenger = ScaffoldMessenger.of(context);
  final container = ProviderScope.containerOf(context, listen: false);
  final confirmed = await showDialog<bool>(
    context: context,
    builder: (ctx) => AlertDialog(
      backgroundColor: palette.sheet,
      title: Text('Remove $bank cards?'),
      content: Text(
        'This deletes the locally stored cards and transactions for '
        '$bank. The bank is already disconnected at the aggregator - '
        'nothing is removed there. You can re-add the bank anytime.',
        style: AppText.bodyMd(),
      ),
      actions: [
        TextButton(
          onPressed: () => Navigator.pop(ctx, false),
          child: const Text('Cancel'),
        ),
        TextButton(
          onPressed: () => Navigator.pop(ctx, true),
          style: TextButton.styleFrom(foregroundColor: palette.red),
          child: const Text('Remove'),
        ),
      ],
    ),
  );
  if (confirmed != true) return;
  final userId = ref.read(authProvider).userId;
  if (userId == null) return;
  try {
    final txCount = await container
        .read(dataRepositoryProvider)
        .deleteOrphanCardsByInstitution(
          userId: userId,
          institutionId: institutionId,
        );
    container.read(walletGenerationProvider.notifier).bump();
    messenger.showSnackBar(
      SnackBar(
        content: Text(
          txCount == 0
              ? 'Removed $bank'
              : 'Removed $bank · $txCount transactions cleared',
        ),
      ),
    );
  } catch (e, st) {
    Log.e('cards-screen', 'orphan remove failed for $institutionId', e, st);
    messenger.showSnackBar(
      SnackBar(content: Text("Couldn't remove $bank. Try again.")),
    );
  }
}

class _BrokenBanner extends StatelessWidget {
  const _BrokenBanner({required this.palette});
  final AppPalette palette;

  @override
  Widget build(BuildContext context) {
    return Container(
      padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 10),
      decoration: BoxDecoration(
        color: palette.redBg,
        borderRadius: BorderRadius.circular(kRadiusS),
      ),
      child: Row(
        children: [
          Icon(LucideIcons.triangleAlert, size: 18, color: palette.red),
          const SizedBox(width: 10),
          Expanded(
            child: Text(
              'Connection lost',
              style: AppText.bodyMd(color: palette.red)
                  .copyWith(fontWeight: FontWeight.w600),
            ),
          ),
        ],
      ),
    );
  }
}

class _ReconnectButton extends StatelessWidget {
  const _ReconnectButton({
    required this.bank,
    required this.institutionId,
    required this.memberId,
    required this.logoUrl,
  });
  final String bank;
  final String? institutionId;
  final String? memberId;
  final String? logoUrl;

  @override
  Widget build(BuildContext context) {
    return SizedBox(
      height: 44,
      width: double.infinity,
      child: ElevatedButton(
        onPressed: institutionId == null
            ? null
            : () => _navigateToReconnect(
                context: context,
                bank: bank,
                institutionId: institutionId!,
                memberId: memberId,
                logoUrl: logoUrl,
                // Broken-section button only renders when
                // last_sync_status='failed' - the "credentials expired"
                // copy in the form is accurate here.
                wasBroken: true,
              ),
        child: const Text('Reconnect'),
      ),
    );
  }
}

/// Human-readable elapsed time for the last-synced timestamp on a broken
/// bank row. Same shape across the bank section + bank info sheet.
String _relativeDate(String iso) {
  final dt = DateTime.tryParse(iso);
  if (dt == null) return iso;
  final diff = DateTime.now().toUtc().difference(dt.toUtc());
  if (diff.inMinutes < 60) return '${diff.inMinutes}m ago';
  if (diff.inHours < 24) return '${diff.inHours}h ago';
  if (diff.inDays < 7) return '${diff.inDays}d ago';
  return DateFormat('MMM d, y').format(dt.toLocal());
}

/// Guards the bank-link entry points on having a Google identity.
///
/// The account service resolves the aggregator Customer from the signed-in
/// Google account, so linking a bank needs one. Signing in is optional in both
/// tiers now, which means a Pro user can reach these buttons without one; the
/// link flow would then run all the way through and sync nothing, because
/// `runSync` bails without a signed-in email. Say it up front instead.
///
/// Returns true when linking may proceed, and otherwise explains why not.
bool _canLinkBank(BuildContext context) {
  final container = ProviderScope.containerOf(context, listen: false);
  if (container.read(authProvider).hasSession) return true;
  ScaffoldMessenger.of(context).showSnackBar(
    const SnackBar(
      content: Text(
        'Sign in from Profile first — a bank link is tied to your account.',
      ),
    ),
  );
  return false;
}

/// Reconnect from the broken bank section (or the bank info sheet) routes
/// into the existing Connect Bank Account flow with the institution
/// pre-selected so the user skips the picker.
///
/// `wasBroken` is true only when the user is coming from a connection
/// that's actually flagged `last_sync_status='failed'` - i.e. the red
/// "Connection lost" banner in the bank section. In that case the
/// credentials form shows an amber "your connection has expired" banner
/// to explain why we're asking for credentials again. Reconnect from the
/// bank info sheet (where the bank is working fine and the user just
/// wants to re-link, e.g. to update credentials) passes false so we
/// don't lie about the connection's state.
void _navigateToReconnect({
  required BuildContext context,
  required String bank,
  required String institutionId,
  required String? memberId,
  required String? logoUrl,
  required bool wasBroken,
}) {
  if (!_canLinkBank(context)) return;
  final uri = Uri(
    path: '/add-bank',
    queryParameters: {
      'mode': 'reconnect',
      'institutionId': institutionId,
      'institutionName': bank,
      // Which login, when the bank has several; the flow replaces only it.
      'memberId': ?memberId,
      if (logoUrl != null && logoUrl.isNotEmpty) 'institutionLogo': logoUrl,
      if (wasBroken) 'wasBroken': '1',
    },
  );
  context.push(uri.toString());
}

class _BankLogo extends StatelessWidget {
  const _BankLogo({required this.bank, this.logoUrl, this.size = 36});
  final String bank;
  final String? logoUrl;
  final double size;

  @override
  Widget build(BuildContext context) {
    if (logoUrl != null && logoUrl!.isNotEmpty) {
      return Container(
        width: size,
        height: size,
        decoration: const BoxDecoration(
          color: AppColors.bankLogoTile,
          shape: BoxShape.circle,
        ),
        clipBehavior: Clip.antiAlias,
        child: CachedNetworkImage(
          imageUrl: logoUrl!,
          width: size,
          height: size,
          fit: BoxFit.contain,
          errorWidget: (_, _, _) => _BankLetterTile(bank: bank, size: size),
        ),
      );
    }
    return _BankLetterTile(bank: bank, size: size);
  }
}

/// Last-resort fallback when neither Sophtron's link-time logo nor the
/// v1 institution lookup gives us a URL. Just shows the first letter on
/// the same neutral tile so visual rhythm stays consistent.
class _BankLetterTile extends StatelessWidget {
  const _BankLetterTile({required this.bank, this.size = 36});
  final String bank;
  final double size;

  @override
  Widget build(BuildContext context) {
    return Container(
      width: size,
      height: size,
      alignment: Alignment.center,
      decoration: const BoxDecoration(
        color: AppColors.bankLogoTile,
        shape: BoxShape.circle,
      ),
      child: Text(
        bank.isEmpty ? '?' : bank.substring(0, 1).toUpperCase(),
        style: AppText.titleMd().copyWith(
          fontWeight: FontWeight.w700,
          color: AppColors.background,
        ),
      ),
    );
  }
}

/// Bottom sheet that opens when the user taps a bank header (not the
/// expand chevron). Shows bank metadata + Reconnect / Disconnect.
/// Reconnect = pre-select institution and reuse credentials form.
/// Disconnect = AlertDialog confirmation, then `client.deleteMember` +
/// local DB wipe scoped to this member.
void _openBankInfoSheet({
  required BuildContext context,
  required WidgetRef ref,
  required String bank,
  required String? logoUrl,
  required String? memberId,
  required String? institutionId,
  required String? lastSyncedAt,
}) {
  showModalBottomSheet<void>(
    context: context,
    isScrollControlled: true,
    backgroundColor: AppPalette.of(context).sheet,
    builder: (sheetCtx) => _BankInfoSheet(
      bank: bank,
      logoUrl: logoUrl,
      memberId: memberId,
      institutionId: institutionId,
      lastSyncedAt: lastSyncedAt,
    ),
  );
}

class _BankInfoSheet extends ConsumerStatefulWidget {
  const _BankInfoSheet({
    required this.bank,
    required this.logoUrl,
    required this.memberId,
    required this.institutionId,
    required this.lastSyncedAt,
  });

  final String bank;
  final String? logoUrl;
  final String? memberId;
  final String? institutionId;
  final String? lastSyncedAt;

  @override
  ConsumerState<_BankInfoSheet> createState() => _BankInfoSheetState();
}

class _BankInfoSheetState extends ConsumerState<_BankInfoSheet> {
  // Set true once the user confirms Disconnect and the async work is
  // in flight. While true the sheet stays open with the
  // `AsyncActionButton` showing its spinner-prefixed loading state, and
  // PopScope blocks system back so the user can't escape mid-call and
  // wonder whether the action actually happened.
  bool _isDisconnecting = false;

  @override
  Widget build(BuildContext context) {
    final palette = AppPalette.of(context);
    final bank = widget.bank;
    final logoUrl = widget.logoUrl;
    final memberId = widget.memberId;
    final institutionId = widget.institutionId;
    final lastSyncedAt = widget.lastSyncedAt;
    return PopScope(
      // System back is blocked while a disconnect is mid-flight; the
      // user gets the in-place loading affordance instead. Re-enables
      // the moment the future settles (success or failure).
      canPop: !_isDisconnecting,
      child: Padding(
        padding: const EdgeInsets.fromLTRB(20, 12, 20, 32),
        child: Column(
          mainAxisSize: MainAxisSize.min,
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            // Drag handle.
            Center(
              child: Container(
                width: 36,
                height: 4,
                decoration: BoxDecoration(
                  color: palette.muted,
                  borderRadius: BorderRadius.circular(2),
                ),
              ),
            ),
            const SizedBox(height: 12),
            Center(
              child: _BankLogo(bank: bank, logoUrl: logoUrl, size: 56),
            ),
            const SizedBox(height: 12),
            Center(
              child: Text(
                bank,
                style: AppText.titleLg().copyWith(fontWeight: FontWeight.w700),
              ),
            ),
            if (lastSyncedAt != null) ...[
              const SizedBox(height: 4),
              Center(
                child: Text(
                  'Last synced ${_relativeDate(lastSyncedAt)}',
                  style: AppText.bodySm(color: palette.muted),
                ),
              ),
            ],
            const SizedBox(height: 20),
            SizedBox(
              height: 48,
              child: ElevatedButton(
                // Reconnect is disabled while a disconnect is mid-flight —
                // can't kick off two opposing state mutations on the same
                // bank at the same time.
                onPressed: (institutionId == null || _isDisconnecting)
                    ? null
                    : () {
                        Navigator.of(context).pop();
                        _navigateToReconnect(
                          context: context,
                          bank: bank,
                          institutionId: institutionId,
                          memberId: memberId,
                          logoUrl: logoUrl,
                          // Sheet is reached from a working bank header -
                          // user is re-linking proactively, not because
                          // we flagged the connection broken.
                          wasBroken: false,
                        );
                      },
                child: const Text('Reconnect'),
              ),
            ),
            const SizedBox(height: 10),
            SizedBox(
              height: 48,
              child: AsyncActionButton(
                outlined: true,
                style: OutlinedButton.styleFrom(
                  foregroundColor: palette.red,
                  side: BorderSide(color: palette.red),
                ),
                onPressed: memberId == null
                    ? null
                    : () => _runDisconnect(
                        context: context,
                        ref: ref,
                        bank: bank,
                        memberId: memberId,
                        onStart: () => setState(() => _isDisconnecting = true),
                        onSettled: () {
                          if (mounted) {
                            setState(() => _isDisconnecting = false);
                          }
                        },
                      ),
                loadingChild: const Row(
                  mainAxisAlignment: MainAxisAlignment.center,
                  mainAxisSize: MainAxisSize.min,
                  children: [
                    SizedBox(
                      width: 16,
                      height: 16,
                      child: CircularProgressIndicator(strokeWidth: 2),
                    ),
                    SizedBox(width: 10),
                    Text('Disconnecting…'),
                  ],
                ),
                child: const Text('Disconnect'),
              ),
            ),
            const SizedBox(height: 12),
            Text(
              'Disconnecting removes this bank from SwipeWise and the data '
              'aggregator, and deletes synced transactions for it.',
              style: AppText.bodySm(color: palette.muted),
              textAlign: TextAlign.center,
            ),
          ],
        ),
      ),
    );
  }
}

/// Reworked disconnect path. Differences vs the previous
/// `_confirmDisconnect`:
///
/// 1. The bank-info sheet **stays open** while the async work runs. The
///    [AsyncActionButton] inside the sheet drives the visible loading
///    state ("Disconnecting…" + spinner) so the latency is attributable
///    instead of disappearing into a snackbar 1-2 seconds later.
/// 2. The sheet only pops on **success**; on failure it stays open with
///    an error snackbar so the user can retry without re-navigating to
///    the bank header.
/// 3. The caller wires `onStart` / `onSettled` into the sheet's local
///    state so `PopScope(canPop: !_isDisconnecting)` blocks system back
///    while the request is mid-flight (matches the "stay locked" UX
///    decision documented in the audit follow-through).
///
/// The container is captured BEFORE the async work because the post-
/// success pop unmounts the sheet's `ref` — `ref.invalidate` after a
/// pop throws "Using ref when a widget is about to or has been unmounted
/// is unsafe." Messenger and palette are captured for the same reason.
Future<void> _runDisconnect({
  required BuildContext context,
  required WidgetRef ref,
  required String bank,
  required String memberId,
  required VoidCallback onStart,
  required VoidCallback onSettled,
}) async {
  if (!_canLinkBank(context)) {
    // The open sheet would cover the message.
    Navigator.of(context).pop();
    return;
  }
  final palette = AppPalette.of(context);
  final messenger = ScaffoldMessenger.of(context);
  final container = ProviderScope.containerOf(context, listen: false);
  final confirmed = await showDialog<bool>(
    context: context,
    builder: (ctx) => AlertDialog(
      backgroundColor: palette.sheet,
      title: Text('Disconnect $bank?'),
      content: Text(
        'This will remove $bank from SwipeWise and delete all synced '
        'transactions. The bank link will also be removed from the data '
        'aggregator. This cannot be undone.',
        style: AppText.bodyMd(),
      ),
      actions: [
        TextButton(
          onPressed: () => Navigator.pop(ctx, false),
          child: const Text('Cancel'),
        ),
        TextButton(
          onPressed: () => Navigator.pop(ctx, true),
          style: TextButton.styleFrom(foregroundColor: palette.red),
          child: const Text('Disconnect'),
        ),
      ],
    ),
  );
  if (confirmed != true) return;

  final auth = ref.read(authProvider);
  final userId = auth.userId;
  if (userId == null || !auth.hasSession) return;

  onStart();
  try {
    // Order: Sophtron API first, then local wipe. If the remote call
    // fails we leave local intact so the user can retry — better than
    // telling them it's gone when the link is still live at Sophtron.
    //
    // Compile-time gated even though free can never reach this sheet (it has
    // Guarded on entitlement even though a non-Pro user can never open this
    // sheet (they have no bank connections): the call would fail at the
    // aggregator anyway, and failing here keeps the reason legible.
    if (ref.read(proEntitlementProvider)) {
      final client = container.read(bankClientProvider);
      final customerId = await client.resolveCustomerId();
      await client.deleteMember(customerId: customerId, memberId: memberId);
    }
    await container
        .read(dataRepositoryProvider)
        .deleteMemberData(userId: userId, userInstitutionId: memberId);
    // Refresh sync-derived providers so the Cards screen drops the
    // disconnected bank without waiting for the next sync. Use the
    // captured container, not `ref` — the sheet pop below unmounts it.
    container.read(walletGenerationProvider.notifier).bump();
    // Mark settled BEFORE the pop so PopScope (canPop = !_isDisconnecting)
    // doesn't block the success pop.
    onSettled();
    if (context.mounted) Navigator.of(context).pop();
    messenger.showSnackBar(SnackBar(content: Text('Disconnected $bank')));
  } catch (e, st) {
    Log.e('cards-screen', 'disconnect failed for $memberId', e, st);
    onSettled();
    messenger.showSnackBar(
      SnackBar(content: Text("Couldn't disconnect $bank. Try again.")),
    );
  }
}
