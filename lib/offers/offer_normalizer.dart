import 'offer_models.dart';

/// Turns the raw records the bank scripts read into [BankOffer]s.
///
/// The scripts stay thin and pass the bank's fields through; every rule about
/// what an offer's words mean is here. A record is untrusted input from a web
/// page: anything of the wrong type or out of range drops that record.
class OfferNormalizer {
  const OfferNormalizer._();

  static const _maxText = 20000;

  /// Null for a record that isn't a usable offer.
  static BankOffer? offer(OfferBank bank, Object? raw) {
    if (raw is! Map) return null;
    final id = _string(raw['id'], 200);
    final store = _string(raw['store'], 120);
    final value = _positive(raw['amount']);
    final isPercent = switch (raw['kind']) {
      'percent' => true,
      'dollars' => false,
      _ => null,
    };
    if (id == null || store == null || value == null || isPercent == null) {
      return null;
    }
    if (isPercent && value > 100) return null;
    final reward = plainText(raw['reward']);
    final terms = plainText(raw['terms']);
    final text = '$reward $terms'.trim();
    // Chase lists the Freedom cards' quarterly 5% among its offers. It is that
    // card's reward rate, and its "minimum" is the spending cap.
    if (_quarterly.hasMatch('$store. $text')) return null;

    final endsAt = _date(raw['ends']);
    final types = _strings(raw['types']);
    return BankOffer(
      bank: bank,
      id: id,
      store: store,
      isPercent: isPercent,
      value: value,
      category: _string(raw['category'], 60),
      maxBack: isPercent ? _maxBack(raw['max'], text) : null,
      minSpend: _minSpend(raw['min']) ?? _money(_minimum, text),
      maxUses: _uses(raw['multi'], text),
      startsAt: _date(raw['starts']),
      endsAt: endsAt,
      endsOn: endsAt == null ? null : bankDay(endsAt),
      channel: _channel(_strings(raw['channels']), text),
      subscription:
          types.any(
            (t) => RegExp('subscri|member', caseSensitive: false).hasMatch(t),
          ) ||
          _subscription.hasMatch(text),
      terms: terms.isEmpty ? null : terms,
    );
  }

  static final _quarterly = RegExp(
    r'quarterly categor|combined purchases (?:on|in|at)\b',
    caseSensitive: false,
  );
  static final _subscription = RegExp(
    r'\bsubscription|\bmembership|recurring payment|first (?:\w+ )?payments?\b',
    caseSensitive: false,
  );
  static final _maximum = [
    RegExp(r'\$([\d,]+(?:\.\d+)?) (?:cash ?back )?max', caseSensitive: false),
    RegExp(r'up to (?:a )?\$([\d,]+(?:\.\d+)?) max', caseSensitive: false),
    RegExp(r'cash ?back,? up to \$([\d,]+(?:\.\d+)?)', caseSensitive: false),
    // "Limit of 2 statement credits up to $8 each (total of $16)".
    RegExp(
      r'up to \$([\d,]+(?:\.\d+)?) (?:in statement credit )?(?:on )?each\b',
      caseSensitive: false,
    ),
  ];
  static final _minimum = RegExp(
    r'(?:minimum of|when you spend) \$([\d,]+(?:\.\d+)?)',
    caseSensitive: false,
  );

  /// U.S. Bank gives most offers without a minimum one of $0.20, the least that
  /// earns a cent or two.
  static double? _minSpend(Object? field) {
    final min = _positive(field);
    return min == null || min < 1 ? null : min;
  }

  /// The lower of the field and the text: with several uses Chase's field is
  /// the total and the text is per use.
  static double? _maxBack(Object? field, String text) {
    final said = [
      ?_positive(field),
      for (final re in _maximum) ?_money(re, text),
    ];
    return said.isEmpty ? null : said.reduce((a, b) => a < b ? a : b);
  }

  static const _words = {
    'one': 1,
    'two': 2,
    'three': 3,
    'four': 4,
    'five': 5,
    'six': 6,
    'ten': 10,
  };
  static final _useCounts = [
    RegExp(r'up to (\w+) redemptions', caseSensitive: false),
    RegExp(r'limit of (\w+) statement credits', caseSensitive: false),
    RegExp(
      r'first (\w+) (?:payments|qualifying transaction amounts)',
      caseSensitive: false,
    ),
    RegExp(r'valid (\w+) times?\b', caseSensitive: false),
  ];
  static final _once = RegExp(
    r'first (?:recurring )?(?:payment|purchase) only|one[- ] ?time',
    caseSensitive: false,
  );

  static int? _uses(Object? multi, String text) {
    if (RegExp(
      'over multiple purchases until',
      caseSensitive: false,
    ).hasMatch(text)) {
      return null;
    }
    for (final re in _useCounts) {
      final word = re.firstMatch(text)?.group(1)?.toLowerCase();
      final n = word == null ? null : _words[word] ?? int.tryParse(word);
      if (n != null && n > 0) return n;
    }
    if (_once.hasMatch(text) || multi == false) return 1;
    return null;
  }

  /// Only a sentence saying where the offer is valid counts. "Visit the
  /// merchant website for details" says nothing about where you can pay.
  static final _validSentence = RegExp(
    r'\bvalid(?! for online orders)[^.]*?\b(?:online|in[- ]?(?:store|restaurant|studio|club|person)|app)\b[^.]*',
    caseSensitive: false,
  );
  static final _inPerson = RegExp(
    r'in[- ]?(?:store|restaurant|studio|club|person)',
    caseSensitive: false,
  );
  static final _remote = RegExp(r'\bonline\b|\bapp\b', caseSensitive: false);

  static OfferChannel _channel(List<String> fields, String text) {
    var store = false, online = false;
    for (final m in _validSentence.allMatches(text)) {
      // "Not valid in-store" is a limit, not a place.
      final before = text.substring(m.start < 4 ? 0 : m.start - 4, m.start);
      if (before.toLowerCase() == 'not ') continue;
      store |= _inPerson.hasMatch(m[0]!);
      online |= _remote.hasMatch(m[0]!);
    }
    final said = _place(store, online);
    if (fields.any((f) => f.toLowerCase().contains('pump'))) {
      return OfferChannel.pump;
    }
    final field = _place(
      fields.any((f) => f.toLowerCase().contains('store')),
      fields.any((f) => f.toLowerCase().contains('online')),
    );
    if (field == OfferChannel.unknown) return said;
    if (said == OfferChannel.unknown || said == field) return field;
    return OfferChannel.unknown;
  }

  static OfferChannel _place(bool store, bool online) =>
      switch ((store, online)) {
        (true, true) => OfferChannel.both,
        (true, false) => OfferChannel.inStore,
        (false, true) => OfferChannel.online,
        (false, false) => OfferChannel.unknown,
      };

  /// The date an end time falls on in the US Eastern zone, where both banks
  /// end their offers: `2027-01-01T04:59:59Z` is December 31.
  static String bankDay(DateTime end) {
    final utc = end.toUtc();
    DateTime sunday(int month, int nth) {
      final first = DateTime.utc(utc.year, month);
      return first.add(Duration(days: (7 - first.weekday) % 7 + 7 * (nth - 1)));
    }

    // 2 AM Eastern on the second Sunday of March to the first of November.
    final summer =
        !utc.isBefore(sunday(3, 2).add(const Duration(hours: 7))) &&
        utc.isBefore(sunday(11, 1).add(const Duration(hours: 6)));
    return utc
        .subtract(Duration(hours: summer ? 4 : 5))
        .toIso8601String()
        .substring(0, 10);
  }

  /// Tags and entities out, spaces collapsed.
  static String plainText(Object? html) {
    if (html is! String) return '';
    final cut = html.length > _maxText ? html.substring(0, _maxText) : html;
    return cut
        .replaceAll(RegExp(r'<[^>]*>'), ' ')
        .replaceAll('&nbsp;', ' ')
        .replaceAll('&amp;', '&')
        .replaceAll('&#39;', "'")
        .replaceAll('&rsquo;', '’')
        .replaceAll('&quot;', '"')
        .replaceAll(RegExp(r'\s+'), ' ')
        .trim();
  }

  static String? _string(Object? v, int max) {
    if (v is! String) return null;
    final s = plainText(v);
    return s.isEmpty || s.length > max ? null : s;
  }

  static List<String> _strings(Object? v) =>
      v is List ? v.whereType<String>().take(10).toList() : const [];

  static double? _positive(Object? v) {
    final n = v is num ? v.toDouble() : null;
    return n == null || !n.isFinite || n <= 0 || n > 1000000 ? null : n;
  }

  static double? _money(RegExp re, String text) => _positive(
    double.tryParse(re.firstMatch(text)?.group(1)?.replaceAll(',', '') ?? ''),
  );

  static DateTime? _date(Object? v) {
    final d = v is String ? DateTime.tryParse(v) : null;
    if (d == null || d.year < 2020 || d.year > 2100) return null;
    return d.toUtc();
  }
}
