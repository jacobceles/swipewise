import 'package:swipewise/offers/offer_providers.dart';

/// A phone without bank offers, for screens whose tests are about other
/// things: the offers would ask for an account and its database.
final noOffers = [
  offersSupportedProvider.overrideWith((_) async => false),
  offersProvider.overrideWith((_) async => const []),
  offerLoginCardsProvider.overrideWith((_) async => const {}),
  offerConnectionsProvider.overrideWith((_) async => const []),
];
