import 'package:swipewise/providers/entitlement_provider.dart';

/// Entitlement fixed at Pro, for `proEntitlementProvider.overrideWith(ProUser.new)`.
class ProUser extends ProEntitlementNotifier {
  @override
  bool build() => true;
}

/// Entitlement fixed at free.
class FreeUser extends ProEntitlementNotifier {
  @override
  bool build() => false;
}
