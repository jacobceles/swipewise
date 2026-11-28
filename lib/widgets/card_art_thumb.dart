import 'package:cached_network_image/cached_network_image.dart';
import 'package:material_ui/material_ui.dart';

import '../models/card.dart';
import '../theme/app_theme.dart';

/// A small card-art rectangle: the catalog image, else the bank's logo (the
/// only bank-specific art a debit/unidentified card ever has), else a
/// name-derived gradient — the same preference order as the Cards screen.
class CardArtThumb extends StatelessWidget {
  const CardArtThumb({
    super.key,
    required this.card,
    this.width = 44,
    this.height = 28,
  });

  final CardSummary card;
  final double width;
  final double height;

  @override
  Widget build(BuildContext context) {
    final art = card.imageUrl?.trim().isNotEmpty == true
        ? card.imageUrl
        : (card.institutionLogo?.trim().isNotEmpty == true
              ? card.institutionLogo
              : null);
    final gradient = LinearGradient(
      colors: _gradientFor(card.name),
      begin: Alignment.topLeft,
      end: Alignment.bottomRight,
    );
    return Container(
      width: width,
      height: height,
      clipBehavior: Clip.antiAlias,
      decoration: BoxDecoration(
        borderRadius: BorderRadius.circular(6),
        gradient: art != null ? null : gradient,
      ),
      child: art != null
          ? CachedNetworkImage(
              imageUrl: art,
              fit: BoxFit.cover,
              errorWidget: (_, _, _) =>
                  DecoratedBox(decoration: BoxDecoration(gradient: gradient)),
            )
          : null,
    );
  }

  static List<Color> _gradientFor(String name) {
    final n = name.toLowerCase();
    if (n.contains('platinum')) {
      return AppColors.cardArtPlatinum;
    }
    if (n.contains('sapphire')) {
      return AppColors.cardArtSapphire;
    }
    if (n.contains('gold')) {
      return AppColors.cardArtGold;
    }
    if (n.contains('venture') || n.contains('capital one')) {
      return AppColors.cardArtVenture;
    }
    if (n.contains('discover')) {
      return AppColors.cardArtDiscover;
    }
    if (n.contains('freedom')) {
      return AppColors.cardArtFreedom;
    }
    if (n.contains('costco') || n.contains('visa')) {
      return AppColors.cardArtCostco;
    }
    return [AppColors.primary, AppColors.primary.withValues(alpha: 0.7)];
  }
}
