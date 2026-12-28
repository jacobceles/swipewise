import 'dart:async';
import 'dart:convert';

import '../util/logger.dart';
import 'offer_bank_view.dart';
import 'offer_models.dart';
import 'offer_normalizer.dart';
import 'offer_repository.dart';
import 'offer_settings.dart';

/// A credit card in the wallet that a bank's card could be.
typedef WalletCard = ({String id, String name, String? lastFour});

enum OfferStep {
  /// The bank's page is loading; it may still be signed in.
  opening,

  /// The person is on the bank's page.
  signIn,
  reading,

  /// Waiting for "Which card is this?".
  matching,
  adding,
}

/// One bank card while its offers are added.
class OfferCardProgress {
  OfferCardProgress(this.label, {this.lastFour, this.walletCardId});

  final String label;
  final String? lastFour;
  String? walletCardId;

  /// The bank card's id, once its list was read.
  String? id;

  /// Offers to add in this run, and how many of them are done.
  int total = 0;
  int added = 0;
  bool done = false;
}

/// How a run ended, for the last page.
class OfferRunResult {
  const OfferRunResult(
    this.outcome, {
    this.ready = 0,
    this.cards = 0,
    this.added = 0,
    this.total = 0,
    this.failed = const [],
  });

  final OfferSyncOutcome outcome;

  /// Offers that can be used now, each counted once.
  final int ready;
  final int cards;

  /// Of the [total] offers that weren't on the cards yet.
  final int added;
  final int total;
  final List<BankOffer> failed;
}

class _Stop implements Exception {
  const _Stop(this.outcome);
  final OfferSyncOutcome outcome;
}

/// The page went away, didn't answer, or said it has a problem.
class _PageProblem implements Exception {
  const _PageProblem(this.what);
  final String what;
}

class _Card {
  _Card(this.key, this.label, this.lastFour);

  final int key;
  final String label;
  final String? lastFour;
  late String id;

  /// What the bank said last, by offer id.
  Map<String, ({BankOffer offer, bool added})> offers = {};
  final tries = <String, int>{};

  Iterable<BankOffer> get open =>
      offers.values.where((o) => !o.added).map((o) => o.offer);
}

/// One sync of one bank: sign-in, read, match, add, check.
///
/// Everything is saved as it happens, so a run that is cut short loses nothing
/// and the next one picks up the rest. What counts as added is always the
/// bank's own list, never that a button was pressed.
class OfferRun {
  OfferRun({
    required this.view,
    required this.repository,
    required this.userId,
    required this.bank,
    required this.settings,
    required this.walletCards,
    required this.isOnline,
    required this.onChange,
    this.beat = const Duration(milliseconds: 500),
  });

  final OfferBankView view;
  final OfferRepository repository;
  final String userId;
  final OfferBank bank;
  final OfferBankSettings settings;
  final List<WalletCard> walletCards;
  final Future<bool> Function() isOnline;
  final void Function() onChange;

  /// How often a wait looks around. Every time limit below counts in these.
  final Duration beat;

  static const _maxTries = 2;
  static const _maxFailuresInARow = 3;

  OfferStep step = OfferStep.opening;
  bool offline = false;

  /// Stop was tapped; what is under way finishes first.
  bool stopping = false;
  List<OfferCardProgress> cards = [];
  int current = 0;

  /// The site on screen, for the address line above it.
  String host = '';

  /// The last thing the page wouldn't do, for a report.
  String? problem;

  /// The bank's cards that need an answer, first one first.
  List<OfferBankCard> questions = [];

  int get added => cards.fold(0, (n, c) => n + c.added);
  int get total => cards.fold(0, (n, c) => n + c.total);

  bool _paused = false;
  bool _ended = false;
  bool _pageReady = false;

  /// The page's address is one where the script works.
  bool _atScript = false;
  bool _wantsPerson = false;
  bool _readAll = false;
  _Stop? _abort;
  int _interruptions = 0;
  int _pageLoads = 0;
  bool _loadFailed = false;
  int _asked = 0;
  Completer<Map<String, Object?>>? _answer;

  // --- What the person and the phone do -------------------------------------

  void stop() {
    if (stopping || _abort != null) return;
    // While adding, the group under way is checked and saved first.
    if (step == OfferStep.adding && !offline) {
      stopping = true;
    } else {
      _end(
        step == OfferStep.signIn || step == OfferStep.opening
            ? OfferSyncOutcome.signInNeeded
            : OfferSyncOutcome.stopped,
      );
    }
    onChange();
  }

  /// The app left the screen: Android cuts the page's network then.
  void pause() {
    _paused = true;
    _interruptions++;
  }

  void resume() => _paused = false;

  /// The account it is for left the phone.
  void abandon() => _end(OfferSyncOutcome.interrupted);

  bool get isAdding => !_ended && step == OfferStep.adding;

  /// Answers the first of [questions]. Null [walletCardId] = "another card",
  /// or "ask me again next time" with [skip].
  Future<void> answer(String? walletCardId, {bool skip = false}) async {
    final card = questions.first.matched(walletCardId, skip ? null : 'user');
    await repository.saveBankCards(userId, bank, [card]);
    for (final p in cards) {
      if (p.id == card.id) p.walletCardId = walletCardId;
    }
    // An answer can take the last wallet card another question was about.
    questions = [
      for (final q in questions.skip(1))
        if (_choicesFor(q).isNotEmpty) q,
    ];
    onChange();
  }

  /// The wallet cards the first of [questions] could be.
  List<WalletCard> get choices =>
      questions.isEmpty ? const [] : _choicesFor(questions.first);

  List<WalletCard> _choicesFor(OfferBankCard card) => [
    for (final w in walletCards)
      if (!cards.any((p) => p.walletCardId == w.id) &&
          (w.lastFour == null ||
              card.lastFour == null ||
              w.lastFour == card.lastFour))
        w,
  ];

  void _end(OfferSyncOutcome outcome) {
    _abort ??= _Stop(outcome);
    _fail(_abort!);
  }

  void _fail(Exception e) {
    final answer = _answer;
    _answer = null;
    if (answer != null && !answer.isCompleted) answer.completeError(e);
  }

  // --- What the page does ---------------------------------------------------

  void _onEvent(BankPageEvent event) {
    switch (event) {
      case BankPageMessage(:final json):
        _onMessage(json);
      case BankPageMoved(:final host, :final place, :final loaded):
        _onMoved(host, place, loaded: loaded);
      case BankPageFailed():
        _pageReady = false;
        _loadFailed = true;
        _fail(const _PageProblem('load'));
      case BankPageGone():
        _end(OfferSyncOutcome.interrupted);
    }
  }

  void _onMessage(String text) {
    final Object? json;
    try {
      json = jsonDecode(text);
    } on FormatException {
      return;
    }
    if (json is! Map<String, Object?>) return;
    if (json['hello'] == true) {
      _greet();
      return;
    }
    if (json['here'] == true) {
      _found();
      return;
    }
    if (json['signin'] == true) {
      // The bank's sign-in lies over a page whose address says nothing of it.
      _pageReady = false;
      _wantsPerson = true;
      _interruptions++;
      _fail(const _PageProblem('signed out'));
      return;
    }
    if (json['ready'] == true) {
      // A second one means a new page: the old one can't answer any more.
      _fail(const _PageProblem('new page'));
      _found();
      return;
    }
    if (json['n'] == _asked && _answer != null) {
      final answer = _answer!;
      _answer = null;
      answer.complete(json);
    }
  }

  void _greet() =>
      unawaited(view.send(jsonEncode({'op': 'hello', 'ids': settings.ids})));

  void _found() {
    // The script lives on while the bank moves within its page, say to ask for
    // a code. Only the address tells that it is not the offers' page any more.
    if (!_atScript) return;
    _pageReady = true;
    _wantsPerson = false;
    _pageLoads = 0;
  }

  void _onMoved(String host, String place, {required bool loaded}) {
    if (this.host != host) {
      this.host = host;
      onChange();
    }
    _atScript = bank.hasScriptAt(host, place);
    if (_atScript) {
      // Back without a new page being loaded: the script is there already and
      // doesn't introduce itself again.
      if (!_pageReady) _greet();
      return;
    }
    if (_pageReady) {
      _pageReady = false;
      _fail(const _PageProblem('left'));
    }
    final path = settings.path;
    if (path != null && bank.isSignedInAt(host, place)) {
      // Signed in, on another of the bank's pages. More than a few tries means
      // that it wants something from the person first.
      _wantsPerson = _pageLoads >= 3;
      if (loaded && _pageLoads++ < 3) unawaited(view.load(path));
    } else if (loaded) {
      _wantsPerson = true;
    }
  }

  // --- The run --------------------------------------------------------------

  Future<OfferRunResult> run() async {
    final events = view.events.listen(_onEvent);
    final before = {
      for (final o in await repository.offers(userId))
        if (o.offer.bank == bank) o.offer.id,
    };
    OfferSyncOutcome outcome;
    var failed = <BankOffer>[];
    try {
      await view.open(bank, await repository.profileFor(userId, bank));
      final read = await _readCards();
      await _match(read);
      final open = {for (final c in read) ...c.open.map((o) => o.id)};
      if (settings.add) await _add(read);
      failed = [
        for (final id in {
          for (final c in read)
            for (final o in c.open)
              if (c.tries.containsKey(o.id)) o.id,
        })
          read.firstWhere((c) => c.offers.containsKey(id)).offers[id]!.offer,
      ];
      final all = {for (final c in read) ...c.offers.keys};
      outcome = switch (null) {
        _ when read.isEmpty => OfferSyncOutcome.noEligibleCards,
        _ when all.isEmpty => OfferSyncOutcome.noOffers,
        _ when failed.isNotEmpty => OfferSyncOutcome.someFailed,
        _ when open.isEmpty && before.isNotEmpty && before.containsAll(all) =>
          OfferSyncOutcome.nothingNew,
        _ => OfferSyncOutcome.done,
      };
    } on _Stop catch (s) {
      outcome = s.outcome;
    } catch (e, st) {
      Log.e('offers', 'run failed', e, st);
      outcome = OfferSyncOutcome.unreadable;
    } finally {
      _ended = true;
      await events.cancel();
      await view.close();
    }
    await repository.finish(
      userId,
      bank,
      outcome,
      added: added,
      total: total,
      readAll: _readAll,
    );
    final ready = [
      for (final o in await repository.offers(userId))
        if (o.offer.bank == bank && o.usable.isNotEmpty) o,
    ];
    return OfferRunResult(
      outcome,
      ready: ready.length,
      cards: cards.length,
      added: added,
      total: total,
      failed: failed,
    );
  }

  void _show(OfferStep next) {
    if (step == next) return;
    step = next;
    unawaited(
      view.awake(next == OfferStep.reading || next == OfferStep.adding),
    );
    onChange();
  }

  Future<List<_Card>> _readCards() async {
    final said = await _retry(() => _ask('cards'), OfferStep.reading);
    final read = [
      for (final c in (said['cards'] as List? ?? const []).whereType<Map>())
        if (c['key'] is int && c['label'] is String)
          _Card(c['key'] as int, c['label'] as String, c['last4'] as String?),
    ];
    cards = [
      for (final c in read)
        OfferCardProgress(cleanLabel(c.label), lastFour: c.lastFour),
    ];
    onChange();
    for (final (i, card) in read.indexed) {
      current = i;
      onChange();
      await _retry(() => _read(card, withUsed: true), OfferStep.reading);
    }
    _readAll = true;
    return read;
  }

  /// Reads one card's whole list and saves it.
  Future<void> _read(
    _Card card, {
    bool fresh = false,
    bool withUsed = false,
  }) async {
    final args = {'key': card.key, 'label': card.label};
    var said = await _ask('list', {...args, 'fresh': fresh});
    if (said['reload'] == true) {
      await _reload();
      said = await _ask('list', {...args, 'fresh': false});
    }
    final id = said['card'];
    if (id is! String || said['complete'] != true) {
      throw const _PageProblem('incomplete');
    }
    card.id = id;
    card.offers = {
      for (final raw in (said['offers'] as List? ?? const []).whereType<Map>())
        if (OfferNormalizer.offer(bank, raw) case final offer?)
          offer.id: (offer: offer, added: raw['added'] == true),
    };
    final uses = withUsed ? await _uses(args) : const <_Use>[];
    await repository.saveOffers(
      userId,
      bank,
      id,
      [
        for (final o in card.offers.values)
          (
            offer: o.offer,
            state: o.added ? OfferState.added : OfferState.available,
          ),
      ],
      complete: true,
      used: {for (final u in uses) u.id},
    );
    for (final u in uses) {
      await repository.saveUse(
        userId,
        bank,
        id,
        u.id,
        exhausted: u.exhausted,
        count: u.count,
        lastOn: u.lastOn,
        lastAmount: u.lastAmount,
      );
    }
  }

  /// What the bank lists as used. A bonus: a run goes on without it.
  Future<List<_Use>> _uses(Map<String, Object?> args) async {
    try {
      final said = await _ask('used', args);
      return [
        for (final raw in (said['used'] as List? ?? const []).whereType<Map>())
          ?_Use.read(raw),
      ];
    } on _PageProblem catch (e) {
      if (!_pageReady) rethrow;
      Log.w('offers', '${bank.id}: used offers not read (${e.what})');
      return const [];
    }
  }

  Future<void> _match(List<_Card> read) async {
    final known = {
      for (final c in await repository.bankCards(userId, bank)) c.id: c,
    };
    final found = [
      for (final c in read)
        if (c.id != kAllBankCards)
          OfferBankCard(
            bank: bank,
            id: c.id,
            label: cleanLabel(c.label),
            lastFour: c.lastFour,
          ),
    ];
    final matched = matchCards(found, known, walletCards);
    await repository.saveBankCards(userId, bank, matched);
    for (final (i, c) in matched.indexed) {
      cards[i]
        ..id = c.id
        ..walletCardId = c.walletCardId;
    }
    questions = [
      for (final c in matched)
        // Without offers there is nothing the answer would be for.
        if (c.matchedBy == null &&
            _choicesFor(c).isNotEmpty &&
            read.any((r) => r.id == c.id && r.offers.isNotEmpty))
          c,
    ];
    if (questions.isEmpty) return;
    _show(OfferStep.matching);
    while (questions.isNotEmpty) {
      await _tick();
    }
  }

  Future<void> _add(List<_Card> read) async {
    for (final (i, card) in read.indexed) {
      cards[i].total = card.open.length;
      cards[i].done = card.open.isEmpty;
    }
    if (total == 0) return;
    _show(OfferStep.adding);
    await _saveProgress();
    var failuresInARow = 0;
    // The first group is one offer: nothing more is pressed until the bank's
    // own list says that pressing works.
    var works = false;
    for (final (i, card) in read.indexed) {
      if (cards[i].total == 0) continue;
      current = i;
      onChange();
      // The page shows whatever was read last; the buttons are in the list.
      if (card.id != kAllBankCards) {
        await _retry(() => _read(card), OfferStep.adding);
      }
      final wanted = {for (final o in card.open) o.id};
      var checked = true;
      while (true) {
        final group = [
          for (final o in card.open)
            if (wanted.contains(o.id) && (card.tries[o.id] ?? 0) < _maxTries)
              o.id,
        ].take(works ? settings.group : 1).toList();
        if (group.isEmpty) break;
        if (stopping) throw const _Stop(OfferSyncOutcome.stopped);
        final interruptions = _interruptions;
        Object? kept;
        try {
          final said = await _ask('add', {'offers': group});
          kept = said['added'];
        } on _PageProblem catch (e) {
          Log.w('offers', '${bank.id}: adding stopped (${e.what})');
          await _recover();
        }
        if (kept is List) {
          // This bank's page shows each result; its list is read at the end.
          await _markAdded(card, kept.whereType<String>().toSet());
          checked = false;
        } else {
          await _retry(() => _read(card, fresh: true), OfferStep.adding);
          checked = true;
        }
        final open = {for (final o in card.open) o.id};
        final done = group.where((id) => !open.contains(id)).length;
        if (done > 0) {
          failuresInARow = 0;
          works = true;
        } else if (interruptions == _interruptions) {
          failuresInARow++;
        }
        if (interruptions == _interruptions) {
          for (final id in group.where(open.contains)) {
            card.tries[id] = (card.tries[id] ?? 0) + 1;
          }
        }
        cards[i].added = wanted.length - wanted.where(open.contains).length;
        await _saveProgress();
        onChange();
        if (failuresInARow >= _maxFailuresInARow) {
          throw const _Stop(OfferSyncOutcome.repeatedErrors);
        }
      }
      if (!checked) {
        await _retry(() => _read(card, fresh: true), OfferStep.adding);
      }
      final open = card.open.toList();
      await repository.saveOffers(userId, bank, card.id, [
        for (final offer in open)
          if (card.tries.containsKey(offer.id))
            (offer: offer, state: OfferState.failed),
      ], complete: false);
      final left = open.where((o) => wanted.contains(o.id)).length;
      cards[i].added = wanted.length - left;
      cards[i].done = true;
      onChange();
    }
  }

  Future<void> _markAdded(_Card card, Set<String> ids) async {
    final now = [
      for (final id in ids)
        if (card.offers[id] case final o?) o.offer,
    ];
    for (final offer in now) {
      card.offers[offer.id] = (offer: offer, added: true);
    }
    await repository.saveOffers(userId, bank, card.id, [
      for (final offer in now) (offer: offer, state: OfferState.added),
    ], complete: false);
  }

  /// Written while adding, so an app that is closed leaves the right message.
  Future<void> _saveProgress() => repository.finish(
    userId,
    bank,
    OfferSyncOutcome.interrupted,
    added: added,
    total: total,
    readAll: _readAll,
  );

  // --- Talking to the page --------------------------------------------------

  Future<Map<String, Object?>> _ask(
    String op, [
    Map<String, Object?> args = const {},
  ]) async {
    if (_paused || _abort != null) await _tick();
    await _waitForPage();
    final answer = _answer = Completer<Map<String, Object?>>();
    // Handled below; a second error handler keeps an early one from being
    // reported as uncaught.
    unawaited(answer.future.then((_) {}, onError: (_) {}));
    final sent = await view.send(
      jsonEncode({'n': ++_asked, 'op': op, 'ids': settings.ids, ...args}),
    );
    if (!sent) throw const _PageProblem('no page');
    // Longer than any wait inside the scripts. Not a timer: it stands still
    // while the app is away.
    for (var beats = 0; !answer.isCompleted; beats++) {
      if (beats > 180) {
        _answer = null;
        throw _PageProblem('$op: no answer');
      }
      await Future.any([answer.future.then((_) {}, onError: (_) {}), _tick()]);
    }
    final said = await answer.future;
    if (said['error'] case final String error) throw _PageProblem(error);
    return said;
  }

  /// One wait step: holds while the app is away and ends the run when asked.
  Future<void> _tick() async {
    do {
      if (_abort case final stop?) throw stop;
      await Future<void>.delayed(beat);
    } while (_paused);
    if (_abort case final stop?) throw stop;
  }

  /// Runs [work], and once more after a problem with the page. A problem that
  /// came from outside (left the app, offline, signed out) doesn't count.
  Future<T> _retry<T>(Future<T> Function() work, OfferStep during) async {
    for (var tries = 0; ;) {
      final interruptions = _interruptions;
      try {
        await _waitForPage(during);
        return await work();
      } on _PageProblem catch (e) {
        problem = e.what;
        Log.w('offers', '${bank.id}: ${e.what}');
        await _recover();
        if (interruptions == _interruptions && ++tries >= 2) {
          throw const _Stop(OfferSyncOutcome.unreadable);
        }
      }
    }
  }

  /// Back to a page that works: online, loaded again, signed in.
  Future<void> _recover() async {
    await _tick();
    await _waitOnline();
    if (_pageReady) await _reload();
  }

  Future<void> _waitOnline() async {
    while (!await isOnline()) {
      _interruptions++;
      offline = true;
      onChange();
      for (var i = 0; i < 6; i++) {
        await _tick();
      }
    }
    if (offline) {
      offline = false;
      onChange();
    }
  }

  Future<void> _reload() async {
    _pageReady = false;
    await view.reload();
    await _waitForPage();
  }

  /// Until the script runs in the bank's offers page, with the bank's page in
  /// front as soon as it needs the person.
  Future<void> _waitForPage([OfferStep? then]) async {
    final back = then ?? step;
    var beatsAway = 0;
    var failures = 0;
    while (!_pageReady) {
      await _tick();
      beatsAway++;
      if (_loadFailed) {
        _loadFailed = false;
        beatsAway = 0;
        if (await isOnline() && ++failures > 3) {
          throw const _Stop(OfferSyncOutcome.unreadable);
        }
        await _waitOnline();
        await view.reload();
        continue;
      }
      // A moment, for pages that only pass by.
      if ((_wantsPerson && beatsAway > 4) || beatsAway > 40) {
        if (step != OfferStep.signIn) _interruptions++;
        _show(OfferStep.signIn);
      }
    }
    if (back != OfferStep.signIn && back != OfferStep.opening) _show(back);
  }

  // --- Names ----------------------------------------------------------------

  /// "Freedom Flex (...1234)" as "Freedom Flex".
  static String cleanLabel(String label) =>
      label.replaceFirst(RegExp(r'[\s(.•*x…-]*\d{4}\)?$'), '').trim();

  static String _nameKey(String name) => name
      .toLowerCase()
      .replaceAll(RegExp('[®™℠]'), '')
      .replaceAll(
        RegExp(
          r'\b(chase|u\.?s\.? bank|visa|mastercard|signature|infinite|credit|card)\b',
        ),
        ' ',
      )
      .replaceAll(RegExp('[^a-z0-9]+'), ' ')
      .trim();

  /// Matches the bank's cards to the wallet: by the last four digits, else by
  /// exactly the same name. Anything less sure is left open to be asked.
  /// Earlier answers stay as long as their wallet card exists.
  static List<OfferBankCard> matchCards(
    List<OfferBankCard> found,
    Map<String, OfferBankCard> known,
    List<WalletCard> wallet,
  ) {
    final out = [...found];
    final free = {for (final w in wallet) w.id: w};
    void take(int i, String? cardId, String by) {
      out[i] = out[i].matched(cardId, by);
      free.remove(cardId);
    }

    bool open(int i) => out[i].matchedBy == null;
    for (final (i, c) in found.indexed) {
      final was = known[c.id];
      if (was?.matchedBy != 'user') continue;
      if (was!.walletCardId == null || free.containsKey(was.walletCardId)) {
        take(i, was.walletCardId, 'user');
      }
    }
    void pass(bool Function(OfferBankCard, WalletCard) same) {
      for (final (i, c) in found.indexed) {
        if (!open(i)) continue;
        final hits = free.values.where((w) => same(c, w)).toList();
        final rivals = [
          for (final (j, other) in found.indexed)
            if (j != i && open(j) && hits.any((w) => same(other, w))) other,
        ];
        if (hits.length == 1 && rivals.isEmpty) take(i, hits.single.id, 'auto');
      }
    }

    pass((c, w) => c.lastFour != null && c.lastFour == w.lastFour);
    pass(
      (c, w) =>
          (c.lastFour == null || w.lastFour == null) &&
          _nameKey(c.label).isNotEmpty &&
          _nameKey(c.label) == _nameKey(w.name),
    );
    return out;
  }
}

/// A used offer as the bank lists it. The bank's field names for a use aren't
/// ours to know, so a date and an amount are looked for by what they are.
class _Use {
  _Use(this.id, this.exhausted, this.count, this.lastOn, this.lastAmount);

  final String id;
  final bool exhausted;
  final int count;
  final String? lastOn;
  final double? lastAmount;

  static _Use? read(Map<Object?, Object?> raw) {
    final id = raw['id'];
    if (id is! String) return null;
    final uses = raw['uses'] is List
        ? (raw['uses'] as List)
        : [if (raw['uses'] != null) raw['uses']];
    String? day;
    double? amount;
    void look(Object? value, String name) {
      if (value is Map) {
        value.forEach((k, v) => look(v, '$k'));
      } else if (value is String &&
          RegExp(r'^20\d\d-\d\d-\d\d').hasMatch(value)) {
        final found = value.substring(0, 10);
        if (day == null || found.compareTo(day!) > 0) day = found;
      } else if (value is num &&
          name.toLowerCase().contains('amount') &&
          value > 0) {
        amount ??= value.toDouble();
      }
    }

    for (final use in uses) {
      look(use, '');
    }
    return _Use(id, raw['exhausted'] == true, uses.length, day, amount);
  }
}
