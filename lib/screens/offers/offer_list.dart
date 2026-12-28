import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:material_ui/material_ui.dart';

import '../../offers/offer_models.dart';
import '../../theme/app_theme.dart';
import 'offer_texts.dart';
import 'offer_widgets.dart';

enum _Filter { all, inStore, online, endingSoon }

/// Offers with their filters, the used ones closed at the end.
class OfferList extends ConsumerStatefulWidget {
  const OfferList(
    this.offers, {
    super.key,
    required this.padding,
    this.top = const [],
    this.bottom = const [],
  });

  final List<OfferWithCards> offers;
  final EdgeInsets padding;
  final List<Widget> top;
  final List<Widget> bottom;

  @override
  ConsumerState<OfferList> createState() => _OfferListState();
}

class _OfferListState extends ConsumerState<OfferList> {
  _Filter _filter = _Filter.all;

  bool _shows(OfferWithCards o, DateTime now) => switch (_filter) {
    _Filter.all => true,
    _Filter.inStore =>
      o.offer.channel == OfferChannel.inStore ||
          o.offer.channel == OfferChannel.both ||
          o.offer.channel == OfferChannel.pump,
    _Filter.online =>
      o.offer.channel == OfferChannel.online ||
          o.offer.channel == OfferChannel.both,
    _Filter.endingSoon => endsSoon(o.offer, now),
  };

  @override
  Widget build(BuildContext context) {
    final now = DateTime.now();
    final open = [
      for (final o in widget.offers)
        if (!o.isUsed) o,
    ];
    final used = [
      for (final o in widget.offers)
        if (o.isUsed) o,
    ];
    final shown = [
      for (final o in open)
        if (_shows(o, now)) o,
    ];
    return CustomScrollView(
      physics: const AlwaysScrollableScrollPhysics(),
      slivers: [
        SliverPadding(
          padding: widget.padding.copyWith(bottom: 0),
          sliver: SliverList.list(
            children: [
              ...widget.top,
              if (open.isNotEmpty) ...[
                SingleChildScrollView(
                  scrollDirection: Axis.horizontal,
                  child: Row(
                    children: [
                      for (final f in _Filter.values)
                        Padding(
                          padding: const EdgeInsets.only(right: 6),
                          child: ChoiceChip(
                            label: Text(switch (f) {
                              _Filter.all => 'All ${open.length}',
                              _Filter.inStore => 'In store',
                              _Filter.online => 'Online',
                              _Filter.endingSoon => 'Ending soon',
                            }),
                            showCheckmark: false,
                            selected: _filter == f,
                            onSelected: (_) => setState(() => _filter = f),
                          ),
                        ),
                    ],
                  ),
                ),
                const SizedBox(height: 10),
                if (shown.isEmpty)
                  Padding(
                    padding: const EdgeInsets.symmetric(vertical: 32),
                    child: Text(
                      'No offers here right now',
                      textAlign: TextAlign.center,
                      style: AppText.bodySm(),
                    ),
                  ),
              ],
            ],
          ),
        ),
        SliverPadding(
          padding: EdgeInsets.symmetric(horizontal: widget.padding.left),
          sliver: SliverList.builder(
            itemCount: shown.length,
            itemBuilder: (_, i) => OfferRow(shown[i]),
          ),
        ),
        SliverPadding(
          padding: widget.padding.copyWith(top: 0),
          sliver: SliverList.list(
            children: [UsedOffers(used), ...widget.bottom],
          ),
        ),
      ],
    );
  }
}
