import 'package:material_ui/material_ui.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:go_router/go_router.dart';
import 'package:lucide_icons_flutter/lucide_icons.dart';

import '../models/card.dart';
import '../models/insights.dart';
import '../models/reward_category.dart';
import '../nearby/merchant.dart';
import '../offers/offer_advice.dart';
import '../offers/offer_models.dart';
import '../offers/offer_providers.dart';
import '../providers/data_providers.dart';
import '../providers/nearby_providers.dart';
import '../providers/settings_provider.dart';
import '../theme/app_theme.dart';
import '../util/logger.dart';
import '../widgets/error_state.dart';
import '../widgets/round_icon_button.dart';
import 'offers/offer_bank_row.dart';
import 'offers/offer_list.dart';
import 'offers/offer_widgets.dart';
import 'profile/store_filter_sheet.dart';
import 'profile/profile_ui.dart';
import 'reward_ranking_sheet.dart';
import 'widgets/nearby_stores_view.dart';
import '../util/units.dart';

/// Wireframe `dngVk` / `N86r3` - best card by nearby store, by reward
/// category, or by merchant brand. Three views toggled by a pill segmented
/// control; the search box runs one global lookup across all three (stores,
/// categories, brands). The tune button (Stores mode only) pushes the Nearby
/// Categories filter screen.
/// Brings Advisor to one of its lists: Stores for the alert sheet's "Not
/// listed?", Offers for the weekly reminder. [n] makes every request a new one.
class AdvisorRequest extends Notifier<({int n, AdvisorView view})> {
  @override
  ({int n, AdvisorView view}) build() => (n: 0, view: AdvisorView.stores);

  void show(AdvisorView view) => state = (n: state.n + 1, view: view);
}

final advisorRequestProvider =
    NotifierProvider<AdvisorRequest, ({int n, AdvisorView view})>(
      AdvisorRequest.new,
    );

class AdvisorScreen extends ConsumerStatefulWidget {
  const AdvisorScreen({super.key});

  @override
  ConsumerState<AdvisorScreen> createState() => _AdvisorScreenState();
}

class _AdvisorScreenState extends ConsumerState<AdvisorScreen> {
  String _query = '';
  bool _searchOpen = false;
  AdvisorView? _viewOverride;
  late final TextEditingController _searchController = TextEditingController();

  @override
  void dispose() {
    _searchController.dispose();
    super.dispose();
  }

  Future<void> _onRefresh(AdvisorView view) async {
    switch (view) {
      case AdvisorView.stores:
        // Pull-to-refresh is an explicit user retry - skip the saved list and
        // bypass the circuit breaker so we genuinely hit Google Places again.
        await ref.read(merchantSearchProvider).resetCircuitBreaker();
        try {
          final found = ref.read(foundStoresProvider.notifier)
            ..refresh(search: true);
          await ref.read(nearbyMerchantsProvider.future);
          if (found.refreshFailed && mounted) {
            ScaffoldMessenger.of(context).showSnackBar(
              const SnackBar(
                content: Text("Couldn't refresh. Showing the saved stores."),
              ),
            );
          }
        } catch (_) {}
      case AdvisorView.categories:
        _recheckCountry();
        try {
          final newFuture = ref.refresh(categoryTilesProvider.future);
          await newFuture;
        } catch (_) {}
      case AdvisorView.brands:
        _recheckCountry();
        try {
          final newFuture = ref.refresh(brandTilesProvider.future);
          await newFuture;
        } catch (_) {}
      case AdvisorView.offers:
        // New ones come only from a sync, which needs the bank's page.
        ref.read(offerGenerationProvider.notifier).bump();
    }
  }

  /// Looks again where the user is. The rates on screen don't wait for it: a
  /// new country ranks them again. A new position only for someone who uses the
  /// Stores list; anyone else gets Android's last-known one.
  void _recheckCountry() {
    recheckCountry(ref);
    if (!ref.read(nearbyEnabledProvider) ||
        !(ref.read(cardsProvider).value?.isNotEmpty ?? false)) {
      return;
    }
    ref
        .read(locationServiceProvider)
        .getOneShot()
        .then((_) {}, onError: (_) {});
  }

  @override
  Widget build(BuildContext context) {
    final palette = AppPalette.of(context);
    ref.listen(advisorRequestProvider, (_, request) {
      setState(() {
        _viewOverride = request.view;
        _searchOpen = false;
        _query = '';
        _searchController.clear();
      });
    });
    // Kept mounted off-screen in Home's IndexedStack. No sync watch needed:
    // the tile providers watch walletGenerationProvider, which a sync bumps.
    final tilesAsync = ref.watch(categoryTilesProvider);
    final views = ref.watch(advisorViewsProvider);
    final AdvisorView wanted = _viewOverride ?? ref.watch(advisorViewProvider);
    final view = views.contains(wanted) ? wanted : AdvisorView.stores;

    return Scaffold(
      backgroundColor: AppColors.background,
      body: SafeArea(
        bottom: false,
        child: Column(
          children: [
            _TopBar(
              showTune: view == AdvisorView.stores,
              searchOpen: _searchOpen,
              // The same sheet Profile opens: one home for every Nearby setting,
              // reachable from where the user is looking at stores.
              onTune: () => showProfileSheet(context, const StoreFilterSheet()),
              onToggleSearch: () => setState(() {
                _searchOpen = !_searchOpen;
                if (!_searchOpen) {
                  _query = '';
                  _searchController.clear();
                }
              }),
            ),
            if (_searchOpen)
              Padding(
                padding: const EdgeInsets.fromLTRB(20, 8, 20, 8),
                child: TextField(
                  controller: _searchController,
                  autofocus: true,
                  onChanged: (v) => setState(() => _query = v),
                  style: AppText.bodyMd(),
                  decoration: InputDecoration(
                    hintText: 'Search store, category, card…',
                    prefixIcon: Icon(
                      LucideIcons.search,
                      size: 18,
                      color: palette.muted,
                    ),
                    isDense: true,
                  ),
                ),
              ),
            Padding(
              padding: const EdgeInsets.fromLTRB(20, 12 - _targetMargin, 20, 0),
              child: _ViewToggle(
                views: views,
                selected: view,
                onChanged: (v) => setState(() => _viewOverride = v),
              ),
            ),
            const _ForeignTravelBanner(),
            const SizedBox(height: 18 - _targetMargin),
            Expanded(
              child: RefreshIndicator(
                onRefresh: () => _onRefresh(view),
                child: _query.trim().isNotEmpty
                    ? _GlobalSearchResults(query: _query, view: view)
                    : switch (view) {
                        AdvisorView.stores => ListView(
                          physics: const AlwaysScrollableScrollPhysics(),
                          padding: const EdgeInsets.fromLTRB(20, 0, 20, 120),
                          children: [
                            _StoresCaption(),
                            const SizedBox(height: 12),
                            const NearbyStoresView(),
                          ],
                        ),
                        AdvisorView.categories => ListView(
                          physics: const AlwaysScrollableScrollPhysics(),
                          padding: const EdgeInsets.fromLTRB(20, 0, 20, 120),
                          children: [
                            tilesAsync.when(
                              // A new fix or a sync ranks again: keep the
                              // tiles, and the scroll position, until then.
                              skipLoadingOnReload: true,
                              loading: () => const Padding(
                                padding: EdgeInsets.symmetric(vertical: 40),
                                child: Center(
                                  child: CircularProgressIndicator(),
                                ),
                              ),
                              error: (e, st) {
                                Log.e('advisor', 'categories failed', e, st);
                                return ErrorState(
                                  title: 'Could not load categories',
                                  onRetry: () =>
                                      ref.invalidate(categoryTilesProvider),
                                );
                              },
                              data: (tiles) => _CategoryGrid(tiles: tiles),
                            ),
                          ],
                        ),
                        AdvisorView.brands => const _BrandsView(),
                        AdvisorView.offers => const _OffersView(),
                      },
              ),
            ),
          ],
        ),
      ),
    );
  }
}

class _TopBar extends StatelessWidget {
  const _TopBar({
    required this.showTune,
    required this.searchOpen,
    required this.onTune,
    required this.onToggleSearch,
  });

  final bool showTune;
  final bool searchOpen;
  final VoidCallback onTune;
  final VoidCallback onToggleSearch;

  @override
  Widget build(BuildContext context) {
    // 6 dp less on each edge than the design: RoundIconButton's 48 dp target
    // carries 6 dp of margin around its 36 px circle.
    return Padding(
      padding: const EdgeInsets.fromLTRB(20, 6, 14, 2),
      child: Row(
        mainAxisAlignment: MainAxisAlignment.spaceBetween,
        children: [
          Flexible(child: Text('Card Advisor', style: AppText.titleLg())),
          Row(
            children: [
              if (showTune)
                RoundIconButton(
                  icon: LucideIcons.slidersHorizontal,
                  tooltip: 'Store filters',
                  onPressed: onTune,
                ),
              RoundIconButton(
                icon: searchOpen ? LucideIcons.x : LucideIcons.search,
                tooltip: searchOpen ? 'Close search' : 'Search',
                onPressed: onToggleSearch,
                background: searchOpen
                    ? AppColors.primary
                    : AppColors.secondary,
                foreground: searchOpen
                    ? AppColors.onPrimary
                    : AppColors.foreground,
              ),
            ],
          ),
        ],
      ),
    );
  }
}

class _ViewToggle extends StatelessWidget {
  const _ViewToggle({
    required this.views,
    required this.selected,
    required this.onChanged,
  });

  final List<AdvisorView> views;
  final AdvisorView selected;
  final ValueChanged<AdvisorView> onChanged;

  @override
  Widget build(BuildContext context) {
    final palette = AppPalette.of(context);
    // Large text needs more than the screen has per view.
    final largeText = MediaQuery.textScalerOf(context).scale(10) > 11;
    Widget segment(AdvisorView v) => _ToggleSeg(
      label: advisorViewLabel(v),
      selected: selected == v,
      padding: largeText ? 12 : 0,
      onTap: () => onChanged(v),
    );
    // Taps count up to [_targetMargin] above and below what is drawn.
    return Stack(
      children: [
        Positioned.fill(
          top: _targetMargin,
          bottom: _targetMargin,
          child: DecoratedBox(
            decoration: BoxDecoration(
              color: palette.secondary,
              borderRadius: BorderRadius.circular(kRadiusPill),
            ),
          ),
        ),
        Padding(
          padding: const EdgeInsets.symmetric(horizontal: _pillInset),
          child: largeText
              ? ClipRRect(
                  borderRadius: BorderRadius.circular(kRadiusPill),
                  child: LayoutBuilder(
                    builder: (context, constraints) => SingleChildScrollView(
                      scrollDirection: Axis.horizontal,
                      child: ConstrainedBox(
                        constraints: BoxConstraints(
                          minWidth: constraints.maxWidth,
                        ),
                        child: Row(
                          mainAxisAlignment: MainAxisAlignment.spaceBetween,
                          children: [for (final v in views) segment(v)],
                        ),
                      ),
                    ),
                  ),
                )
              : Row(
                  children: [
                    for (final v in views)
                      Expanded(
                        // A longer word gets more room: four equal parts are
                        // too narrow for "Categories".
                        flex: views.length < 4
                            ? 1
                            : advisorViewLabel(v).length + 3,
                        child: segment(v),
                      ),
                  ],
                ),
        ),
      ],
    );
  }
}

/// The switch is drawn 40 dp high; 48 dp is what a finger needs. Its
/// neighbours leave these 4 dp out of their distance.
const _targetMargin = 4.0;

/// Between the switch's edge and its segments.
const _pillInset = 3.0;

class _ToggleSeg extends StatefulWidget {
  const _ToggleSeg({
    required this.label,
    required this.selected,
    required this.padding,
    required this.onTap,
  });

  final String label;
  final bool selected;
  final double padding;
  final VoidCallback onTap;

  @override
  State<_ToggleSeg> createState() => _ToggleSegState();
}

class _ToggleSegState extends State<_ToggleSeg> {
  @override
  void initState() {
    super.initState();
    if (widget.selected) _scrollIntoSight();
  }

  @override
  void didUpdateWidget(_ToggleSeg old) {
    super.didUpdateWidget(old);
    if (widget.selected && !old.selected) _scrollIntoSight();
  }

  /// Only with large text does the switch scroll.
  void _scrollIntoSight() => WidgetsBinding.instance.addPostFrameCallback((_) {
    if (mounted) Scrollable.ensureVisible(context, alignment: 0.5);
  });

  @override
  Widget build(BuildContext context) {
    final palette = AppPalette.of(context);
    final selected = widget.selected;
    return Semantics(
      button: true,
      selected: selected,
      child: GestureDetector(
        behavior: HitTestBehavior.opaque,
        onTap: widget.onTap,
        child: Padding(
          padding: const EdgeInsets.symmetric(
            vertical: _pillInset + _targetMargin,
          ),
          child: Container(
            alignment: Alignment.center,
            // Taller only when large text needs it.
            constraints: const BoxConstraints(minHeight: 34),
            padding: EdgeInsets.symmetric(
              horizontal: widget.padding,
              vertical: 4,
            ),
            decoration: BoxDecoration(
              color: selected ? AppColors.foreground : Colors.transparent,
              borderRadius: BorderRadius.circular(kRadiusPill),
            ),
            child: Text(
              widget.label,
              style:
                  AppText.bodyMd(
                    color: selected ? AppColors.background : palette.muted,
                  ).copyWith(
                    fontWeight: selected ? FontWeight.w600 : FontWeight.w500,
                    fontSize: 14,
                  ),
            ),
          ),
        ),
      ),
    );
  }
}

class _StoresCaption extends ConsumerWidget {
  @override
  Widget build(BuildContext context, WidgetRef ref) {
    final palette = AppPalette.of(context);
    final radiusMi = ref.watch(nearbyRadiusProvider);
    final stores = ref.watch(nearbyMerchantsProvider);
    // Counts the list on screen: the saved one while the new one loads.
    final shown = ref.watch(storesToShowProvider);
    final waiting = stores.isLoading && (shown?.isEmpty ?? true);
    final count =
        (waiting ? ref.watch(savedStoresProvider).value : shown)?.length;
    final caption = count == null
        ? 'within ${formatRadiusMi(radiusMi)}'
        : '$count within ${formatRadiusMi(radiusMi)}';
    return Text(
      caption,
      textAlign: TextAlign.center,
      style: AppText.bodySm(color: palette.muted),
    );
  }
}

class _CategoryGrid extends ConsumerWidget {
  const _CategoryGrid({required this.tiles});

  final List<CategoryTileData> tiles;

  @override
  Widget build(BuildContext context, WidgetRef ref) {
    final palette = AppPalette.of(context);
    // The grid shows EVERY category once the wallet can price one of them.
    // Filtering to bonus-only categories made a wallet with no travel card look
    // like SwipeWise had never heard of travel; the honest answer is "nothing
    // you hold pays extra here, and this is your best everyday rate". Tiles the
    // wallet cannot price at all stay in, rendered as "No card offers this".
    final earning = tiles.where((t) => !t.earnsNothing).toList();

    if (earning.isEmpty && tiles.isEmpty) {
      // Distinguish three states so the copy isn't a lie:
      //   - No cards yet → "link a bank" (the original "sync your wallet"
      //     case).
      //   - Cards present but the bundled reward seed couldn't fuzzy-match
      //     them to a catalog entry → "we don't have rewards for these
      //     cards" (no amount of refreshing will fix it client-side).
      //   - Cards present and matched, but rewards genuinely empty → fall
      //     into the second bucket as the closest truthful copy.
      final hasCards = (ref.watch(cardsProvider).value ?? const []).isNotEmpty;
      final (icon, message) = hasCards
          ? (
              LucideIcons.gift,
              "We don't have rewards data for your cards yet. "
                  'Pull down to refresh - if the issue persists, the card '
                  "may not be in our catalog.",
            )
          : (LucideIcons.wallet, 'Add a card to see recommendations.');
      return Padding(
        padding: EdgeInsets.symmetric(
          vertical: MediaQuery.of(context).size.height * 0.2,
        ),
        child: Center(
          child: Column(
            mainAxisSize: MainAxisSize.min,
            children: [
              Icon(icon, size: 48, color: palette.muted),
              const SizedBox(height: 12),
              SizedBox(
                width: 320,
                child: Text(
                  message,
                  textAlign: TextAlign.center,
                  style: AppText.bodyMd(color: palette.muted)
                      .copyWith(fontSize: 16),
                ),
              ),
              if (!hasCards) ...[
                const SizedBox(height: 16),
                ElevatedButton(
                  onPressed: () => context.push('/add-cards'),
                  child: const Text('Add cards'),
                ),
              ],
            ],
          ),
        ),
      );
    }

    final matching = [...tiles];
    // Wins first, then everyday rates, then the unpriced tail — the same
    // ordering the Brands tab uses. Enum order alone would bury a wallet's
    // three bonus categories among 29 baseline ones. `List.sort` is NOT
    // stable in Dart, so declared order is carried explicitly as the final
    // tie-break rather than assumed.
    final order = {
      for (var i = 0; i < matching.length; i++) matching[i].category: i,
    };
    matching.sort((a, b) {
      if (a.wins != b.wins) return a.wins ? -1 : 1;
      if (a.earnsNothing != b.earnsNothing) return a.earnsNothing ? 1 : -1;
      return order[a.category]!.compareTo(order[b.category]!);
    });
    // Very large text needs the whole width, as on Stores and Brands: half of
    // it breaks words.
    final perRow = MediaQuery.textScalerOf(context).scale(10) > 15 ? 1 : 2;
    return Column(
      children: [
        for (var i = 0; i < matching.length; i += perRow)
          Padding(
            padding: EdgeInsets.only(top: i == 0 ? 0 : 12),
            child: IntrinsicHeight(
              child: Row(
                crossAxisAlignment: CrossAxisAlignment.stretch,
                children: [
                  Expanded(child: _CategoryTile(tile: matching[i])),
                  if (perRow == 2) ...[
                    const SizedBox(width: 12),
                    Expanded(
                      child: i + 1 < matching.length
                          ? _CategoryTile(tile: matching[i + 1])
                          : const SizedBox.shrink(),
                    ),
                  ],
                ],
              ),
            ),
          ),
      ],
    );
  }
}

class _CategoryTile extends StatelessWidget {
  const _CategoryTile({required this.tile});
  final CategoryTileData tile;

  @override
  Widget build(BuildContext context) {
    final palette = AppPalette.of(context);
    final tint = _tintFor(tile.category);
    // Nothing in the wallet prices this category, so there is no ranking to
    // open — the sheet would be an empty list. Dimmed and inert rather than
    // hidden: the category still exists, the user just cannot earn on it.
    final unpriced = tile.earnsNothing;
    final cost = tile.bestCost;
    final unrated = !unpriced && tile.bestRate == null;
    return Material(
      color: AppColors.card,
      borderRadius: BorderRadius.circular(kRadiusM),
      child: InkWell(
        borderRadius: BorderRadius.circular(kRadiusM),
        onTap: () => showRewardRankingSheet(context, category: tile.category),
        child: Container(
          padding: const EdgeInsets.all(14),
          decoration: BoxDecoration(
            borderRadius: BorderRadius.circular(kRadiusM),
            border: Border.all(color: palette.border),
          ),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            mainAxisSize: MainAxisSize.min,
            children: [
              Row(
                mainAxisAlignment: MainAxisAlignment.spaceBetween,
                children: [
                  Container(
                    width: 40,
                    height: 40,
                    alignment: Alignment.center,
                    decoration: BoxDecoration(
                      color: tint,
                      shape: BoxShape.circle,
                    ),
                    child: Icon(
                      tile.category.icon,
                      size: 18,
                      color: AppColors.foreground,
                    ),
                  ),
                  // Only a long rate in large text shrinks: it can't wrap.
                  Flexible(
                    child: FittedBox(
                      fit: BoxFit.scaleDown,
                      child: Text(
                        unrated
                            ? ''
                            : cost != null
                            ? '-${_rateText(cost, 'USD')}'
                            : _rateText(tile.bestRate, tile.currency),
                        style: AppText.titleLg(
                          // Only a real bonus gets the accent colour. A
                          // baseline fallback in primary would read as "5% at
                          // grocery" when it is just the everyday rate.
                          color: tile.wins ? AppColors.primary : palette.muted,
                        ).copyWith(fontWeight: FontWeight.w800, fontSize: 22),
                      ),
                    ),
                  ),
                ],
              ),
              const SizedBox(height: 10),
              Text(
                tile.category.label,
                maxLines: 1,
                overflow: TextOverflow.ellipsis,
                style: AppText.titleMd().copyWith(fontSize: 14),
              ),
              const SizedBox(height: 4),
              Text(
                unpriced
                    ? 'No card earns rewards here'
                    : unrated
                    ? unratedLine(tile.bestCardName!, null, cost)!
                    : cost != null
                    ? 'Lowest cost: ${tile.bestCardName!}'
                    : tile.isBonus
                    ? tile.bestCardName!
                    : '${tile.bestCardName!} · everyday rate',
                maxLines: 1,
                overflow: TextOverflow.ellipsis,
                style: AppText.bodySm(color: unpriced ? palette.muted : null),
              ),
              if (tile.brandBonusCount > 0) ...[
                const SizedBox(height: 8),
                _BrandBonusPill(count: tile.brandBonusCount),
              ],
              const Spacer(),
              const SizedBox(height: 10),
              Row(
                children: [
                  // Large text wraps.
                  Flexible(
                    child: Text(
                      'Compare cards',
                      style: AppText.bodySm(
                        color: unpriced ? palette.muted : null,
                      ).copyWith(fontSize: 11),
                    ),
                  ),
                  Icon(LucideIcons.arrowRight, size: 12, color: palette.muted),
                ],
              ),
            ],
          ),
        ),
      ),
    );
  }

  String _rateText(double? rate, String currency) {
    // 0 renders as "0%", not "-". A no-rewards card (secured, balance-transfer,
    // credit-builder — 118 of the catalog's 410 products) really does earn
    // nothing, and a dash reads as missing data rather than as the answer.
    final s = (rate ?? 0) % 1 == 0
        ? (rate ?? 0).toInt().toString()
        : rate!.toStringAsFixed(1);
    return currency == 'USD' ? '$s%' : '${s}x';
  }

  Color _tintFor(RewardCategory c) {
    switch (c) {
      case RewardCategory.dining:
        return const Color(0xFF4E2E12);
      case RewardCategory.coffee:
        return const Color(0xFF3D2F1E);
      case RewardCategory.grocery:
      case RewardCategory.onlineGrocery:
      case RewardCategory.wholesale:
        return const Color(0xFF143E27);
      case RewardCategory.gas:
      case RewardCategory.evCharging:
        return const Color(0xFF1F2A33);
      case RewardCategory.travel:
      case RewardCategory.airlines:
        return const Color(0xFF143452);
      case RewardCategory.transit:
        return const Color(0xFF12384B);
      case RewardCategory.hotels:
        return const Color(0xFF2A1A52);
      case RewardCategory.carRentals:
        return const Color(0xFF12404B);
      case RewardCategory.streaming:
      case RewardCategory.entertainment:
      case RewardCategory.movieTheaters:
        return const Color(0xFF4B1A1F);
      case RewardCategory.onlineShopping:
      case RewardCategory.departmentStores:
      case RewardCategory.apparel:
      case RewardCategory.electronics:
        return const Color(0xFF4B1A39);
      case RewardCategory.phoneAndInternet:
      case RewardCategory.advertising:
        return const Color(0xFF1F1F4B);
      case RewardCategory.officeSupply:
      case RewardCategory.shipping:
        return const Color(0xFF24333A);
      case RewardCategory.homeImprovement:
      case RewardCategory.rent:
        return const Color(0xFF3A2A12);
      case RewardCategory.fitness:
      case RewardCategory.sportingGoods:
        return const Color(0xFF143E34);
      case RewardCategory.drugStores:
      case RewardCategory.pets:
      case RewardCategory.medical:
        return const Color(0xFF381A4B);
      case RewardCategory.utilities:
        return const Color(0xFF333312);
      case RewardCategory.other:
        return const Color(0xFF2E2E2E);
    }
  }
}

class _BrandBonusPill extends StatelessWidget {
  const _BrandBonusPill({required this.count});
  final int count;

  @override
  Widget build(BuildContext context) {
    final palette = AppPalette.of(context);
    return Container(
      padding: const EdgeInsets.symmetric(horizontal: 8, vertical: 3),
      decoration: BoxDecoration(
        color: palette.secondary,
        borderRadius: BorderRadius.circular(kRadiusPill),
      ),
      child: Row(
        mainAxisSize: MainAxisSize.min,
        children: [
          const Icon(LucideIcons.sparkles, size: 10, color: AppColors.primary),
          const SizedBox(width: 4),
          Flexible(
            child: Text(
              '$count Brand ${count == 1 ? 'Bonus' : 'Bonuses'}',
              style: AppText.labelSm(color: AppColors.primary)
                  .copyWith(fontSize: 10),
            ),
          ),
        ],
      ),
    );
  }
}

/// Renders a raw multiplier as "5%" for cashback or "5x" for points/miles.
String _formatRate(double? rate, {String currency = 'USD'}) {
  if (rate == null || rate == 0) return '-';
  final s = rate % 1 == 0 ? rate.toInt().toString() : rate.toStringAsFixed(1);
  return currency == 'USD' ? '$s%' : '${s}x';
}

/// "Card · 5%", or its [unratedLine].
String _pickLine(
  String cardName,
  double? rate,
  double? cost, {
  String currency = 'USD',
}) =>
    unratedLine(cardName, rate, cost) ??
    '$cardName · ${_formatRate(rate, currency: currency)}';

/// Uppercase muted section label shared by the Brands tab and global search.
class _SectionLabel extends StatelessWidget {
  const _SectionLabel(this.label);
  final String label;

  @override
  Widget build(BuildContext context) {
    return Text(label.toUpperCase(), style: AppText.labelSm());
  }
}

/// A merchant/category/store result row: icon, title, "card · rate" subtitle.
/// Shared by the Brands tab and the global search overlay.
class _ResultRow extends StatelessWidget {
  const _ResultRow({
    required this.icon,
    required this.title,
    required this.subtitle,
    required this.onTap,
  });

  final IconData icon;
  final String title;
  final String subtitle;
  final VoidCallback? onTap;

  @override
  Widget build(BuildContext context) {
    final palette = AppPalette.of(context);
    return Padding(
      padding: const EdgeInsets.only(bottom: 8),
      child: Material(
        color: AppColors.card,
        borderRadius: BorderRadius.circular(kRadiusM),
        child: InkWell(
          borderRadius: BorderRadius.circular(kRadiusM),
          onTap: onTap,
          child: Container(
            padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 12),
            decoration: BoxDecoration(
              borderRadius: BorderRadius.circular(kRadiusM),
              border: Border.all(color: palette.border),
            ),
            child: Row(
              children: [
                Container(
                  width: 40,
                  height: 40,
                  alignment: Alignment.center,
                  decoration: BoxDecoration(
                    color: palette.secondary,
                    shape: BoxShape.circle,
                  ),
                  child: Icon(icon, size: 18, color: AppColors.foreground),
                ),
                const SizedBox(width: 12),
                Expanded(
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      Text(
                        title,
                        style: AppText.titleMd().copyWith(fontSize: 14),
                        maxLines: 1,
                        overflow: TextOverflow.ellipsis,
                      ),
                      const SizedBox(height: 2),
                      Text(
                        subtitle,
                        style: AppText.bodySm(
                          color: AppColors.primary,
                        ).copyWith(fontSize: 12, fontWeight: FontWeight.w600),
                        maxLines: 1,
                        overflow: TextOverflow.ellipsis,
                      ),
                    ],
                  ),
                ),
              ],
            ),
          ),
        ),
      ),
    );
  }
}

void _openBrandSheet(BuildContext context, BrandPick pick) =>
    showRewardRankingSheet(
      context,
      category: pick.category,
      merchantName: pick.displayName,
      brandId: pick.brandId,
      primary: RewardRankingPrimary.brand,
    );

enum _BrandItemKind { header, row, tailHeader }

/// Lightweight descriptor for one row of the Brands tab's lazy list, so the
/// list can mix a section header, brand rows, and the collapsible tail header
/// without building every widget eagerly.
class _BrandItem {
  const _BrandItem.header(this.header)
    : kind = _BrandItemKind.header,
      pick = null,
      tailCount = 0,
      tailLine = '',
      expanded = false;
  const _BrandItem.row(this.pick)
    : kind = _BrandItemKind.row,
      header = null,
      tailCount = 0,
      tailLine = '',
      expanded = false;
  const _BrandItem.tailHeader({
    required int count,
    required String line,
    required this.expanded,
  }) : kind = _BrandItemKind.tailHeader,
       header = null,
       pick = null,
       tailCount = count,
       tailLine = line;

  final _BrandItemKind kind;
  final String? header;
  final BrandPick? pick;
  final int tailCount;
  final String tailLine;
  final bool expanded;
}

/// Advisor "Brands" tab: every registered merchant resolved to the user's best
/// card. Wins (rate above baseline) list on top; the flat-rate tail — which all
/// resolves to the same catch-all card — sits behind a collapsed header, with
/// any bonus whose card costs more than it earns. Uses a
/// lazy `ListView.builder` since the full registry is ~700 merchants.
class _BrandsView extends ConsumerStatefulWidget {
  const _BrandsView();

  @override
  ConsumerState<_BrandsView> createState() => _BrandsViewState();
}

class _BrandsViewState extends ConsumerState<_BrandsView> {
  bool _tailExpanded = false;

  Widget _scrollable(List<Widget> children) => ListView(
    physics: const AlwaysScrollableScrollPhysics(),
    padding: const EdgeInsets.fromLTRB(20, 0, 20, 120),
    children: children,
  );

  @override
  Widget build(BuildContext context) {
    final picksAsync = ref.watch(brandTilesProvider);

    return picksAsync.when(
      skipLoadingOnReload: true,
      loading: () => _scrollable(const [
        Padding(
          padding: EdgeInsets.symmetric(vertical: 40),
          child: Center(child: CircularProgressIndicator()),
        ),
      ]),
      error: (e, st) {
        Log.e('advisor', 'brands failed', e, st);
        return _scrollable([
          ErrorState(
            title: 'Could not load brands',
            onRetry: () => ref.invalidate(brandTilesProvider),
          ),
        ]);
      },
      data: (picks) {
        if (picks.isEmpty) {
          final hasCards =
              (ref.watch(cardsProvider).value ?? const []).isNotEmpty;
          return _scrollable([_BrandsEmpty(hasCards: hasCards)]);
        }
        final wins = [
          for (final p in picks)
            if (p.wins) p,
        ];
        final tail = [
          for (final p in picks)
            if (!p.wins) p,
        ];

        final items = <_BrandItem>[];
        if (wins.isNotEmpty) {
          items.add(const _BrandItem.header('Where your cards win'));
          items.addAll(wins.map(_BrandItem.row));
        }
        if (tail.isNotEmpty) {
          // The everyday card, past any bonus that is no win.
          final p = tail.firstWhere(
            (p) => !p.isBonus,
            orElse: () => tail.first,
          );
          final rate = _formatRate(p.rate, currency: p.currency);
          items.add(
            _BrandItem.tailHeader(
              count: tail.length,
              line:
                  unratedLine(p.cardName, p.rate, p.cost) ??
                  'Your ${p.cardName} earns $rate everywhere else',
              expanded: _tailExpanded,
            ),
          );
          if (_tailExpanded) items.addAll(tail.map(_BrandItem.row));
        }

        return ListView.builder(
          physics: const AlwaysScrollableScrollPhysics(),
          padding: const EdgeInsets.fromLTRB(20, 0, 20, 120),
          itemCount: items.length,
          itemBuilder: (context, i) => _buildItem(items[i]),
        );
      },
    );
  }

  Widget _buildItem(_BrandItem item) {
    switch (item.kind) {
      case _BrandItemKind.header:
        return Padding(
          padding: const EdgeInsets.only(bottom: 10),
          child: _SectionLabel(item.header!),
        );
      case _BrandItemKind.row:
        final p = item.pick!;
        return _ResultRow(
          icon: p.category.icon,
          title: p.displayName,
          subtitle: _pickLine(p.cardName, p.rate, p.cost, currency: p.currency),
          onTap: () => _openBrandSheet(context, p),
        );
      case _BrandItemKind.tailHeader:
        return _BrandTailHeader(
          count: item.tailCount,
          line: item.tailLine,
          expanded: item.expanded,
          onTap: () => setState(() => _tailExpanded = !_tailExpanded),
        );
    }
  }
}

/// Collapsible header for the flat-rate brand tail. All tail brands resolve to
/// the same catch-all card, so the subtitle can name it once.
class _BrandTailHeader extends StatelessWidget {
  const _BrandTailHeader({
    required this.count,
    required this.line,
    required this.expanded,
    required this.onTap,
  });

  final int count;
  final String line;
  final bool expanded;
  final VoidCallback onTap;

  @override
  Widget build(BuildContext context) {
    final palette = AppPalette.of(context);
    return Padding(
      padding: const EdgeInsets.only(bottom: 8, top: 4),
      child: Material(
        color: AppColors.card,
        borderRadius: BorderRadius.circular(kRadiusM),
        child: InkWell(
          borderRadius: BorderRadius.circular(kRadiusM),
          onTap: onTap,
          child: Container(
            padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 12),
            decoration: BoxDecoration(
              borderRadius: BorderRadius.circular(kRadiusM),
              border: Border.all(color: palette.border),
            ),
            child: Row(
              children: [
                Expanded(
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      Text(
                        'All other brands ($count)',
                        style: AppText.titleMd().copyWith(fontSize: 14),
                      ),
                      const SizedBox(height: 2),
                      Text(
                        line,
                        style: AppText.bodySm(color: palette.muted),
                        maxLines: 1,
                        overflow: TextOverflow.ellipsis,
                      ),
                    ],
                  ),
                ),
                Icon(
                  expanded ? LucideIcons.chevronUp : LucideIcons.chevronDown,
                  size: 18,
                  color: palette.muted,
                ),
              ],
            ),
          ),
        ),
      ),
    );
  }
}

class _BrandsEmpty extends StatelessWidget {
  const _BrandsEmpty({required this.hasCards});
  final bool hasCards;

  @override
  Widget build(BuildContext context) {
    final palette = AppPalette.of(context);
    final (icon, message) = hasCards
        ? (
            LucideIcons.gift,
            "We don't have rewards data for your cards yet. "
                'Pull down to refresh - if the issue persists, the card '
                "may not be in our catalog.",
          )
        : (LucideIcons.wallet, 'Add a card to see recommendations.');
    return Padding(
      padding: EdgeInsets.symmetric(
        vertical: MediaQuery.of(context).size.height * 0.2,
      ),
      child: Center(
        child: Column(
          mainAxisSize: MainAxisSize.min,
          children: [
            Icon(icon, size: 48, color: palette.muted),
            const SizedBox(height: 12),
            SizedBox(
              width: 320,
              child: Text(
                message,
                textAlign: TextAlign.center,
                style: AppText.bodyMd(color: palette.muted)
                    .copyWith(fontSize: 16),
              ),
            ),
            if (!hasCards) ...[
              const SizedBox(height: 16),
              ElevatedButton(
                onPressed: () => context.push('/add-cards'),
                child: const Text('Add cards'),
              ),
            ],
          ],
        ),
      ),
    );
  }
}

class _MoreHits extends StatelessWidget {
  const _MoreHits(this.count);
  final int count;

  @override
  Widget build(BuildContext context) => Padding(
    padding: const EdgeInsets.only(top: 2),
    child: Text(
      '+$count more — refine your search',
      style: AppText.bodySm(color: AppPalette.of(context).muted),
    ),
  );
}

/// Every bank's offers in one list, then a row per bank to connect or sync.
class _OffersView extends ConsumerWidget {
  const _OffersView();

  @override
  Widget build(BuildContext context, WidgetRef ref) {
    final offers = ref.watch(offersProvider);
    if (offers.isLoading && !offers.hasValue) {
      return ListView(
        children: const [
          Padding(
            padding: EdgeInsets.symmetric(vertical: 40),
            child: Center(child: CircularProgressIndicator()),
          ),
        ],
      );
    }
    final list = offers.value ?? const <OfferWithCards>[];
    final banks = ref.watch(offerBanksProvider);
    final rows = [
      for (final bank in banks)
        Padding(
          padding: const EdgeInsets.only(bottom: 8),
          child: OfferBankRow(bank, named: true),
        ),
    ];
    if (list.isNotEmpty) {
      return OfferList(
        list,
        padding: const EdgeInsets.fromLTRB(20, 0, 20, 120),
        bottom: [const SizedBox(height: 16), ...rows],
      );
    }
    return ListView(
      physics: const AlwaysScrollableScrollPhysics(),
      padding: const EdgeInsets.fromLTRB(20, 48, 20, 120),
      children: [
        Center(
          child: Container(
            width: 60,
            height: 60,
            decoration: const BoxDecoration(
              color: AppColors.offerBg,
              shape: BoxShape.circle,
            ),
            child: const Icon(
              LucideIcons.tag,
              size: 28,
              color: AppColors.offer,
            ),
          ),
        ),
        const SizedBox(height: 14),
        Text(
          'Get money back at stores you visit',
          textAlign: TextAlign.center,
          style: AppText.titleLg(),
        ),
        const SizedBox(height: 8),
        Text(
          rows.isEmpty
              ? 'SwipeWise can add the cash-back offers of Chase and U.S. Bank. '
                    'Add one of their credit cards first.'
              : 'Your bank has cash-back offers. SwipeWise adds them all and '
                    'reminds you to use them.',
          textAlign: TextAlign.center,
          style: AppText.bodyMd(color: AppColors.mutedFg),
        ),
        const SizedBox(height: 26),
        ...rows,
      ],
    );
  }
}

/// Unified search results across nearby stores, reward categories, and brands.
/// Shown in place of the active tab whenever the search box has a query, so the
/// one bar searches everything — the user doesn't pick a tab first.
class _GlobalSearchResults extends ConsumerWidget {
  const _GlobalSearchResults({required this.query, required this.view});
  final String query;
  final AdvisorView view;

  static const int _maxBrandHits = 40;

  @override
  Widget build(BuildContext context, WidgetRef ref) {
    final palette = AppPalette.of(context);
    final q = query.trim().toLowerCase();

    final tiles = ref.watch(categoryTilesProvider).value ?? const [];
    final catHits = [
      for (final t in tiles)
        if (t.bestRate != 0 &&
            (t.bestCardName ?? '').isNotEmpty &&
            (t.category.label.toLowerCase().contains(q) ||
                (t.bestCardName ?? '').toLowerCase().contains(q)))
          t,
    ];

    final picks = ref.watch(brandTilesProvider).value ?? const <BrandPick>[];
    final brandHits = [
      for (final p in picks)
        if (p.displayName.toLowerCase().contains(q) ||
            p.cardName.toLowerCase().contains(q))
          p,
    ];

    // Looking for a store is using the list: it loads, as on the Stores view.
    final nearbyOn = ref.watch(nearbyEnabledProvider);
    final stores = nearbyOn
        ? ref.watch(storesToShowProvider) ?? const <NearbyMerchantWithReward>[]
        : const <NearbyMerchantWithReward>[];
    final storeHits = [
      for (final m in stores)
        if (m.name.toLowerCase().contains(q) ||
            (m.resolvedLabel ?? '').toLowerCase().contains(q))
          m,
    ];

    final offers = ref.watch(offersProvider).value ?? <OfferWithCards>[];
    final wallet = offers.isEmpty
        ? const <String, CardSummary>{}
        : ref.watch(offerWalletProvider);
    final offerHits = [
      for (final o in offers)
        if (o.offer.store.toLowerCase().contains(q) ||
            (o.offer.category ?? '').toLowerCase().contains(q) ||
            o.offer.bank.label.toLowerCase().contains(q) ||
            o.cardsToUse(wallet).any((c) => c.name.toLowerCase().contains(q)))
          o,
    ];
    final offerSection = [
      if (offerHits.isNotEmpty) ...[
        const _SectionLabel('Offers'),
        const SizedBox(height: 10),
        for (final o in offerHits.take(_maxBrandHits)) OfferRow(o),
        if (offerHits.length > _maxBrandHits)
          _MoreHits(offerHits.length - _maxBrandHits),
        const SizedBox(height: 14),
      ],
    ];

    if (catHits.isEmpty &&
        brandHits.isEmpty &&
        storeHits.isEmpty &&
        offerHits.isEmpty) {
      return ListView(
        physics: const AlwaysScrollableScrollPhysics(),
        padding: const EdgeInsets.fromLTRB(20, 8, 20, 120),
        children: [
          Padding(
            padding: const EdgeInsets.symmetric(vertical: 40),
            child: Center(
              child: Text(
                'No matches for "${query.trim()}"',
                textAlign: TextAlign.center,
                style: AppText.bodySm(color: palette.muted),
              ),
            ),
          ),
        ],
      );
    }

    final brandShown = brandHits.length > _maxBrandHits
        ? brandHits.sublist(0, _maxBrandHits)
        : brandHits;

    return ListView(
      physics: const AlwaysScrollableScrollPhysics(),
      padding: const EdgeInsets.fromLTRB(20, 8, 20, 120),
      children: [
        // The list someone searches from comes first.
        if (view == AdvisorView.offers) ...offerSection,
        if (storeHits.isNotEmpty) ...[
          const _SectionLabel('Nearby stores'),
          const SizedBox(height: 10),
          for (final m in storeHits)
            _ResultRow(
              icon: LucideIcons.store,
              title: m.name,
              subtitle: _storeSubtitle(m),
              onTap: (m.resolvedLabel == null || m.resolvedLabel!.isEmpty)
                  ? null
                  : () => showRewardRankingSheetForLabel(
                      context,
                      label: m.resolvedLabel!,
                      merchantName: m.name,
                      primary: RewardRankingPrimary.brand,
                    ),
            ),
          const SizedBox(height: 14),
        ],
        if (view != AdvisorView.offers) ...offerSection,
        if (catHits.isNotEmpty) ...[
          const _SectionLabel('Categories'),
          const SizedBox(height: 10),
          for (final t in catHits)
            _ResultRow(
              icon: t.category.icon,
              title: t.category.label,
              subtitle: _pickLine(
                t.bestCardName!,
                t.bestRate,
                t.bestCost,
                currency: t.currency,
              ),
              onTap: () =>
                  showRewardRankingSheet(context, category: t.category),
            ),
          const SizedBox(height: 14),
        ],
        if (brandHits.isNotEmpty) ...[
          const _SectionLabel('Brands'),
          const SizedBox(height: 10),
          for (final p in brandShown)
            _ResultRow(
              icon: p.category.icon,
              title: p.displayName,
              subtitle: _pickLine(
                p.cardName,
                p.rate,
                p.cost,
                currency: p.currency,
              ),
              onTap: () => _openBrandSheet(context, p),
            ),
          if (brandHits.length > brandShown.length)
            _MoreHits(brandHits.length - brandShown.length),
        ],
      ],
    );
  }

  String _storeSubtitle(NearbyMerchantWithReward m) {
    if (m.bestCardName == null || m.bestCardName!.isEmpty) {
      return m.noCardReason ?? 'No matched card';
    }
    final unrated = unratedLine(m.bestCardName!, m.bestRate, m.bestCost);
    if (unrated != null) return unrated;
    final r = _formatRate(m.bestRate, currency: m.bestCurrency ?? 'USD');
    return r == '-'
        ? 'Best: ${m.bestCardName}'
        : 'Best: ${m.bestCardName} · $r';
  }
}

/// Shown only when the user is abroad (N7): a compact reminder of which of their
/// cards charge no foreign-transaction fee, right where they check which card to
/// use. Renders nothing at home, or abroad with no fee-free card to name.
class _ForeignTravelBanner extends ConsumerWidget {
  const _ForeignTravelBanner();

  @override
  Widget build(BuildContext context, WidgetRef ref) {
    final isForeign = ref.watch(travelIsForeignProvider).value ?? false;
    if (!isForeign) return const SizedBox.shrink();
    final cards = ref.watch(noForeignFeeCardsProvider).value ?? const [];
    if (cards.isEmpty) return const SizedBox.shrink();

    final palette = AppPalette.of(context);
    final names = cards.map((c) => c.cardName).join(' · ');
    return Padding(
      padding: const EdgeInsets.fromLTRB(
        20,
        12 - _targetMargin,
        20,
        _targetMargin,
      ),
      child: Container(
        padding: const EdgeInsets.all(12),
        decoration: BoxDecoration(
          color: palette.amberBg,
          borderRadius: BorderRadius.circular(kRadiusM),
          border: Border.all(color: palette.border),
        ),
        child: Row(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Icon(LucideIcons.plane, size: 16, color: palette.amber),
            const SizedBox(width: 10),
            Expanded(
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Text(
                    "You're abroad — skip foreign fees",
                    style: AppText.labelSm(color: palette.amber)
                        .copyWith(fontWeight: FontWeight.w700),
                  ),
                  const SizedBox(height: 2),
                  Text(
                    'No-fee cards: $names',
                    style: AppText.bodySm(),
                    maxLines: 2,
                    overflow: TextOverflow.ellipsis,
                  ),
                ],
              ),
            ),
          ],
        ),
      ),
    );
  }
}
