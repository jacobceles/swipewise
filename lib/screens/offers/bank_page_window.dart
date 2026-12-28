import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:material_ui/material_ui.dart';

import '../../offers/offer_bank_view.dart';
import '../../offers/offer_providers.dart';

/// The hole in the app's screen that the bank's own page is laid over.
///
/// The page is an Android view on top of Flutter's, so it would cover anything
/// the app opens here: it steps back while another route is on top, and while
/// this one is still sliding in.
class BankPageWindow extends ConsumerStatefulWidget {
  const BankPageWindow({super.key});

  @override
  ConsumerState<BankPageWindow> createState() => _BankPageWindowState();
}

class _BankPageWindowState extends ConsumerState<BankPageWindow> {
  late final OfferBankView _view = ref.read(offerBankViewProvider);
  Rect? _placed;

  void _place(bool visible, double pixelRatio) {
    if (!mounted) return;
    final box = context.findRenderObject() as RenderBox?;
    Rect? at;
    if (visible && box != null && box.hasSize && !box.size.isEmpty) {
      final logical = box.localToGlobal(Offset.zero) & box.size;
      at = Rect.fromLTRB(
        logical.left * pixelRatio,
        logical.top * pixelRatio,
        logical.right * pixelRatio,
        logical.bottom * pixelRatio,
      );
    }
    if (at == _placed) return;
    _placed = at;
    _view.place(at);
  }

  @override
  void dispose() {
    if (_placed != null) _view.place(null);
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final route = ModalRoute.of(context);
    final isCurrent = route?.isCurrent ?? true;
    final ratio = MediaQuery.devicePixelRatioOf(context);
    return AnimatedBuilder(
      animation: route?.animation ?? kAlwaysCompleteAnimation,
      // Again with every new size: the keyboard makes this smaller.
      builder: (context, _) => LayoutBuilder(
        builder: (context, _) {
          final settled = route?.animation?.isCompleted ?? true;
          WidgetsBinding.instance.addPostFrameCallback(
            (_) => _place(isCurrent && settled, ratio),
          );
          return const SizedBox.expand();
        },
      ),
    );
  }
}
