import 'dart:async';

import 'package:flutter/services.dart';

import 'offer_models.dart';

/// What the bank's page does, as the native side sees it.
sealed class BankPageEvent {
  const BankPageEvent();
}

/// The address changed. [place] is `path#page`, without queries.
class BankPageMoved extends BankPageEvent {
  const BankPageMoved(this.host, this.place, {required this.loaded});
  final String host;
  final String place;
  final bool loaded;
}

/// The script in the page said something. Untrusted.
class BankPageMessage extends BankPageEvent {
  const BankPageMessage(this.json);
  final String json;
}

/// The page couldn't be loaded.
class BankPageFailed extends BankPageEvent {
  const BankPageFailed();
}

/// Android took the page away, for example for memory.
class BankPageGone extends BankPageEvent {
  const BankPageGone();
}

/// What the notification of a sync under way says. [cutOff] takes its place when
/// the app is closed midway.
typedef OfferSyncNote = ({
  String title,
  String body,
  int done,
  int total,
  String? cutOff,
});

/// The bank's own site beside the app's screen (`OfferBankPlugin.kt`).
class OfferBankView {
  OfferBankView() {
    _channel.setMethodCallHandler((call) async {
      final args = call.arguments;
      final event = switch (call.method) {
        'page' when args is Map => BankPageMoved(
          args['host'] as String? ?? '',
          args['place'] as String? ?? '',
          loaded: args['loaded'] == true,
        ),
        'message' when args is String => BankPageMessage(args),
        'failed' => const BankPageFailed(),
        'gone' => const BankPageGone(),
        _ => null,
      };
      if (event != null) _events.add(event);
    });
  }

  static const _channel = MethodChannel('com.appsoflife/offers');
  final _events = StreamController<BankPageEvent>.broadcast(sync: true);

  Stream<BankPageEvent> get events => _events.stream;

  /// False on a phone whose WebView can't keep a bank's cookies apart.
  Future<bool> supported() async {
    try {
      return await _channel.invokeMethod<bool>('supported') ?? false;
    } on MissingPluginException {
      return false;
    }
  }

  /// Whether [payload] carries our signature (base64, ECDSA P-256).
  Future<bool> isSigned(String payload, String signature) async =>
      await _channel.invokeMethod<bool>('isSigned', {
        'payload': payload,
        'signature': signature,
      }) ??
      false;

  Future<void> open(OfferBank bank, String profile) =>
      _channel.invokeMethod('open', {'bank': bank.id, 'profile': profile});

  Future<void> load(String path) =>
      _channel.invokeMethod('load', {'path': path});

  Future<void> reload() => _channel.invokeMethod('reload');

  /// Shows the bank's page at [at], in physical pixels, or behind the app's
  /// screen when null. It goes on working there.
  Future<void> place(Rect? at) => _channel.invokeMethod(
    'place',
    at == null
        ? null
        : {
            'left': at.left.round(),
            'top': at.top.round(),
            'width': at.width.round(),
            'height': at.height.round(),
          },
  );

  /// Keeps the screen on while the script works.
  Future<void> awake(bool on) => _channel.invokeMethod('awake', on);

  /// Lets the page and the app go on when the person leaves, with a notification
  /// that says how far it is. Asked again with every step.
  Future<void> work(OfferSyncNote note) => _channel.invokeMethod('work', {
    'title': note.title,
    'body': note.body,
    'done': note.done,
    'total': note.total,
    'cutOff': note.cutOff,
  });

  /// Nothing to go on with until the person has done something.
  Future<void> rest() => _channel.invokeMethod('rest');

  /// Whether Android lets the sync go on without the app on screen.
  Future<bool> isWorking() async =>
      await _channel.invokeMethod<bool>('isWorking') ?? false;

  /// One page back at the bank. False when there is none.
  Future<bool> back() async =>
      await _channel.invokeMethod<bool>('back') ?? false;

  Future<bool> send(String json) async =>
      await _channel.invokeMethod<bool>('send', json) ?? false;

  Future<void> close() => _channel.invokeMethod('close');

  /// Erases every bank sign-in on this phone but the [profiles] named.
  static Future<void> eraseAllBut(Iterable<String> profiles) async {
    try {
      await _channel.invokeMethod('keepOnly', profiles.toList());
    } on MissingPluginException {
      // Android only.
    }
  }
}
