import 'package:cached_network_image/cached_network_image.dart';
import 'package:material_ui/material_ui.dart';
import 'package:flutter/services.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:go_router/go_router.dart';
import 'package:intl/intl.dart';
import 'package:lucide_icons_flutter/lucide_icons.dart';

import '../../models/card.dart';
import '../../models/insights.dart';
import '../../models/reward_category.dart';
import '../../api/catalog_repository.dart';
import '../../api/reward_engine.dart';
import '../../api/types.dart';
import '../../providers/entitlement_provider.dart';
import '../../providers/auth_provider.dart';
import '../../providers/data_providers.dart';
import '../../providers/settings_provider.dart';
import '../../providers/bank_sync_provider.dart';
import '../../sync/sync_progress_event.dart';
import '../../notifications/payment_reminder_service.dart';
import '../../offers/offer_models.dart';
import '../../offers/offer_providers.dart';
import '../../theme/app_theme.dart';
import '../bonus_category_picker_screen.dart';
import '../due_date_sheet.dart';
import '../offers/offer_bank_row.dart';
import '../offers/offer_widgets.dart';
import '../../util/logger.dart';
import '../../widgets/empty_state.dart';
import '../../widgets/error_state.dart';
import '../../widgets/async_action_button.dart';
import '../../widgets/bank_sync_progress_banner.dart';
import '../../widgets/identify_card_sheet.dart';
import '../../widgets/round_icon_button.dart';
import '../../widgets/first_sync_body.dart';

part 'bank_section.dart';
part 'card_row.dart';
part 'card_sheet.dart';
part 'card_tabs.dart';
part 'state_widgets.dart';

/// Wireframe `iDYBq` - Cards tab. Bank sections + per-card rows with card
/// art, utilization bar, and a Card Details sheet on tap.
class CardsScreen extends ConsumerStatefulWidget {
  const CardsScreen({super.key});

  @override
  ConsumerState<CardsScreen> createState() => _CardsScreenState();
}

class _CardsScreenState extends ConsumerState<CardsScreen> {
  String _query = '';

  @override
  Widget build(BuildContext context) {
    final palette = AppPalette.of(context);
    final cardsAsync = ref.watch(cardsProvider);
    // Honor "Include Debit Accounts" - when off, hide checking/savings
    // rows even if they're still in the DB from a previous sync round
    // before the user flipped the toggle off. Without this the Cards
    // screen and the filter-by-cards sheet can disagree.
    final includeDebit = ref.watch(includeDebitAccountsProvider);

    final syncState = ref.watch(bankSyncProvider);
    // First-sync detection: empty DB + sync currently running (either
    // AsyncLoading state OR progress events flowing but no end-result yet).
    final syncInProgress =
        syncState.isLoading ||
        (syncState.hasValue &&
            syncState.value!.lastProgress != null &&
            syncState.value!.lastProgress is! SyncCompleted);

    return Scaffold(
      backgroundColor: AppColors.background,
      body: SafeArea(
        bottom: false,
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            _TopBar(),
            Expanded(
              child: cardsAsync.when(
                loading: () => _LoadingBody(palette: palette),
                error: (e, st) {
                  Log.e('cards-screen', 'cards failed to load', e, st);
                  return ErrorState(
                    title: 'Could not load cards',
                    icon: LucideIcons.triangleAlert,
                    onRetry: () => ref.invalidate(cardsProvider),
                  );
                },
                data: (cards) {
                  final visible = includeDebit
                      ? cards
                      : cards.where((c) => !c.isDepositAccount).toList();
                  if (visible.isEmpty) {
                    if (syncInProgress) return const FirstSyncBody();
                    // A first sync that threw leaves the DB empty AND
                    // bankSyncProvider in error. Without this branch that
                    // falls through to _EmptyBody ("No banks linked yet") —
                    // wrong (they did link) and with no retry. Show the
                    // failure with a Retry that re-runs the sync.
                    if (syncState.hasError) {
                      return _SyncFailedBody(
                        onRetry: () =>
                            ref.read(bankSyncProvider.notifier).runSync(),
                      );
                    }
                    return const _EmptyBody();
                  }
                  // Banner is only shown when the user has cards to look
                  // at. The empty-DB first-sync path renders FirstSyncBody
                  // which owns the whole body — stacking the banner on
                  // top of it would just duplicate the progress UI.
                  return Column(
                    crossAxisAlignment: CrossAxisAlignment.stretch,
                    children: [
                      const BankSyncProgressBanner(),
                      Expanded(
                        child: _Body(
                          cards: visible,
                          query: _query,
                          onQueryChanged: (v) => setState(() => _query = v),
                        ),
                      ),
                    ],
                  );
                },
              ),
            ),
          ],
        ),
      ),
    );
  }
}

class _TopBar extends ConsumerWidget {
  @override
  Widget build(BuildContext context, WidgetRef ref) {
    final isPro = ref.watch(proEntitlementProvider);
    // 6 dp less on each edge than the design: RoundIconButton's 48 dp target
    // carries 6 dp of margin around its 36 px circle.
    return Padding(
      padding: const EdgeInsets.fromLTRB(20, 6, 14, 2),
      child: Row(
        children: [
          Expanded(
            child: Text(
              'Cards',
              style: AppText.displayLg().copyWith(fontSize: 28),
            ),
          ),
          RoundIconButton(
            icon: LucideIcons.plus,
            tooltip: isPro ? 'Add bank' : 'Add cards',
            onPressed: () {
              if (!isPro) {
                context.push('/add-cards');
              } else if (_canLinkBank(context)) {
                context.push('/add-bank');
              }
            },
          ),
        ],
      ),
    );
  }
}

class _Body extends ConsumerWidget {
  const _Body({
    required this.cards,
    required this.query,
    required this.onQueryChanged,
  });

  final List<CardSummary> cards;
  final String query;
  final ValueChanged<String> onQueryChanged;

  @override
  Widget build(BuildContext context, WidgetRef ref) {
    final palette = AppPalette.of(context);
    final credit = cards.where((c) => c.isCreditCard).toList();
    final totalBalance = credit.fold<double>(0, (a, c) => a + c.balance);
    final limitedCC = credit.where((c) => c.creditLimit != null);
    final totalLimit = limitedCC.fold<double>(0, (a, c) => a + c.creditLimit!);
    final available = limitedCC
        .fold<double>(
          0,
          (a, c) => a + (c.creditAvailable ?? (c.creditLimit! - c.balance)),
        )
        .clamp(0, double.infinity)
        .toDouble();

    final filtered = query.isEmpty
        ? cards
        : cards
              .where(
                (c) =>
                    c.name.toLowerCase().contains(query.toLowerCase()) ||
                    (c.lastFour?.contains(query) ?? false),
              )
              .toList();

    // Group by `institution_id` (stable across renames/case drift), with
    // a legacy "manual" bucket for manual cards added before per-issuer
    // grouping existed (no institution at all). Manual cards added since
    // carry a synthetic `CardRepository.manualInstitutionId` per issuer
    // (e.g. "manual:chase") — never a real Sophtron id — so they group
    // together under their own issuer section instead of a single flat
    // "Manual" bucket, and never merge into a live bank connection's
    // section for the same issuer. Two logins at one bank are two
    // sections (see [sectionKeyFor]). The display label per group falls
    // back through: live connection's `institution_name` → first card's
    // `provider` → "Previous link".
    final connsByInst =
        ref.watch(bankConnectionsByInstitutionIdProvider).value ??
        const <String, List<BankConnectionRow>>{};
    final groups = <String, List<CardSummary>>{};
    for (final c in filtered) {
      groups
          .putIfAbsent(sectionKeyFor(c, connsByInst[c.institutionId]), () => [])
          .add(c);
    }
    // "Automatic 2" is a login's place among its bank's logins that have
    // cards, taken before search filtering so it never changes while typing.
    final loginsWithCards = <String, List<String>>{};
    for (final c in cards) {
      final conns = connsByInst[c.institutionId] ?? const [];
      if (conns.length > 1 && sectionKeyFor(c, conns).contains('#')) {
        final id = sectionKeyFor(c, conns).split('#').last;
        final list = loginsWithCards.putIfAbsent(c.institutionId!, () => []);
        if (!list.contains(id)) list.add(id);
      }
    }
    BankConnectionRow? connOf(String key) {
      final inst = key.split('#').first;
      final conns = connsByInst[inst];
      if (conns == null || conns.isEmpty) return null;
      if (!key.contains('#')) return conns.length == 1 ? conns.single : null;
      final id = key.split('#').last;
      return conns.where((c) => c.userInstitutionId == id).firstOrNull;
    }

    bool isManualGroup(List<CardSummary> groupCards) =>
        groupCards.isNotEmpty && groupCards.every((c) => c.source == 'manual');

    String labelFor(String key, List<CardSummary> groupCards) {
      if (key == manualSectionKey) return 'Manual';
      if (isManualGroup(groupCards)) {
        final cardProvider = groupCards.first.provider;
        // `provider` is the catalog's issuer key ("Capitalone", "Amex").
        return (cardProvider != null && cardProvider.isNotEmpty)
            ? issuerDisplayName(cardProvider)
            : 'Manual';
      }
      final connName = connOf(key)?.institutionName;
      if (connName != null && connName.isNotEmpty) return connName;
      final cardProvider = groupCards.firstOrNull?.provider;
      if (cardProvider != null && cardProvider.isNotEmpty) return cardProvider;
      return 'Previous link';
    }

    String subtitleFor(String key, List<CardSummary> groupCards) {
      final count = groupCards.length == 1
          ? '1 card'
          : '${groupCards.length} cards';
      if (key == manualSectionKey || isManualGroup(groupCards)) {
        return 'Manual · $count';
      }
      final logins = loginsWithCards[key.split('#').first];
      final n = logins == null || !key.contains('#')
          ? 1
          : logins.indexOf(key.split('#').last) + 1;
      return n <= 1 ? 'Automatic · $count' : 'Automatic $n · $count';
    }

    // Sort: broken (last_sync_status='failed') → orphan (no connection)
    // → normal, then alphabetical inside each band, then oldest login first.
    int sortBand(String key) {
      if (key == manualSectionKey) return 2; // always at the end
      final conn = connOf(key);
      if (conn == null) return 1; // orphan
      if (conn.lastSyncStatus == 'failed') return 0; // broken first
      return 1;
    }

    final keys = groups.keys.toList()
      ..sort((a, b) {
        final byBand = sortBand(a).compareTo(sortBand(b));
        if (byBand != 0) return byBand;
        final byLabel = labelFor(
          a,
          groups[a]!,
        ).toLowerCase().compareTo(labelFor(b, groups[b]!).toLowerCase());
        if (byLabel != 0) return byLabel;
        return (connOf(a)?.createdAt ?? '').compareTo(
          connOf(b)?.createdAt ?? '',
        );
      });

    // One offers row per bank, also when it has a linked and a manual group.
    final offerBankOf = <String, OfferBank>{};
    for (final key in keys) {
      final bank = groups[key]!
          .where((c) => c.isCreditCard)
          .map((c) => OfferBank.forIssuer(c.provider))
          .nonNulls
          .firstOrNull;
      if (bank != null && !offerBankOf.containsValue(bank)) {
        offerBankOf[key] = bank;
      }
    }

    // Free has no bank data: Used is always $0 and Available would repeat
    // the limit, so free shows only the limits the user typed (wireframe
    // "Cards, no limits entered").
    final isPro = ref.watch(proEntitlementProvider);

    return ListView(
      padding: const EdgeInsets.fromLTRB(20, 4, 20, 120),
      children: [
        if (!isPro) ...[
          if (limitedCC.isNotEmpty) ...[
            _RollupTile(label: 'Total limit', value: _money(totalLimit)),
            const SizedBox(height: 16),
          ],
        ] else ...[
          Row(
            children: [
              Expanded(
                child: _RollupTile(label: 'Used', value: _money(totalBalance)),
              ),
              const SizedBox(width: 10),
              Expanded(
                child: _RollupTile(label: 'Limit', value: _money(totalLimit)),
              ),
              const SizedBox(width: 10),
              Expanded(
                child: _RollupTile(
                  label: 'Available',
                  value: _money(available),
                  valueColor: palette.green,
                ),
              ),
            ],
          ),
          const SizedBox(height: 16),
        ],
        Container(
          padding: const EdgeInsets.symmetric(horizontal: 16),
          height: 44,
          decoration: BoxDecoration(
            color: palette.secondary,
            borderRadius: BorderRadius.circular(kRadiusPill),
          ),
          child: Row(
            children: [
              Icon(LucideIcons.search, size: 18, color: palette.muted),
              const SizedBox(width: 10),
              Expanded(
                child: TextField(
                  onChanged: onQueryChanged,
                  decoration: InputDecoration(
                    hintText: 'Search cards…',
                    border: InputBorder.none,
                    enabledBorder: InputBorder.none,
                    focusedBorder: InputBorder.none,
                    filled: false,
                    contentPadding: EdgeInsets.zero,
                    isDense: true,
                    hintStyle: AppText.bodyMd(color: palette.muted),
                  ),
                  style: AppText.bodyMd(),
                ),
              ),
            ],
          ),
        ),
        const SizedBox(height: 20),
        if (filtered.isEmpty)
          _FilteredEmpty(palette: palette)
        else
          for (var i = 0; i < keys.length; i++) ...[
            _BankSection(
              groupKey: keys[i],
              label: labelFor(keys[i], groups[keys[i]]!),
              subtitle: subtitleFor(keys[i], groups[keys[i]]!),
              institutionId: keys[i] == manualSectionKey
                  ? null
                  : keys[i].split('#').first,
              connection: connOf(keys[i]),
              cards: groups[keys[i]]!,
              autoExpand: keys.length == 1,
              offerBank: offerBankOf[keys[i]],
            ),
            if (i < keys.length - 1) const SizedBox(height: 20),
          ],
      ],
    );
  }
}

/// Group key of the legacy flat "Manual" bucket (cards with no institution).
@visibleForTesting
const manualSectionKey = '__manual__';

/// The Cards-screen section a card belongs to: its `institution_id`, plus
/// `#<member>` when that bank has several logins, so each login is its own
/// section. A card not yet claimed by a login joins the oldest one, and so
/// does one whose login is gone (its re-link rewrites it) — neither may
/// become an "orphan" section whose Remove would wipe the whole bank.
@visibleForTesting
String sectionKeyFor(CardSummary c, List<BankConnectionRow>? conns) {
  final inst = c.institutionId;
  if (inst == null) return manualSectionKey;
  if (c.source == 'manual' || conns == null || conns.length < 2) return inst;
  final owner = conns.any((x) => x.userInstitutionId == c.memberId)
      ? c.memberId!
      : conns.first.userInstitutionId;
  return '$inst#$owner';
}

class _RollupTile extends StatelessWidget {
  const _RollupTile({
    required this.label,
    required this.value,
    this.valueColor,
  });

  final String label;
  final String value;
  final Color? valueColor;

  @override
  Widget build(BuildContext context) {
    final palette = AppPalette.of(context);
    return Container(
      padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 12),
      decoration: BoxDecoration(
        color: AppColors.card,
        borderRadius: BorderRadius.circular(kRadiusM),
        border: Border.all(color: palette.border),
      ),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Text(label, style: AppText.labelSm().copyWith(fontSize: 11)),
          const SizedBox(height: 4),
          FittedBox(
            fit: BoxFit.scaleDown,
            alignment: Alignment.centerLeft,
            child: Text(
              value,
              style: AppText.monoLg(color: valueColor ?? AppColors.foreground)
                  .copyWith(fontSize: 18, fontWeight: FontWeight.w700),
            ),
          ),
        ],
      ),
    );
  }
}

String _money(double? v) {
  if (v == null) return '-';
  return NumberFormat.simpleCurrency(decimalDigits: 0).format(v);
}

String _formatRate(double amount, String currency) {
  // 'USD' is the catalog's cash-back bucket (CAD included); the rest are the
  // old seed's spellings. Only checking those printed cash back as "5x".
  if (currency == 'USD' ||
      currency == 'PERCENT' ||
      currency == '%' ||
      currency.isEmpty) {
    return '${amount.toStringAsFixed(amount.truncateToDouble() == amount ? 0 : 1)}%';
  }
  return '${amount.toStringAsFixed(amount.truncateToDouble() == amount ? 0 : 1)}x';
}
