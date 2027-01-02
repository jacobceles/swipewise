import 'package:flutter_test/flutter_test.dart';
import 'package:swipewise/offers/offer_models.dart';
import 'package:swipewise/offers/offer_run.dart';
import 'package:swipewise/offers/offer_settings.dart';
import 'package:swipewise/screens/offers/offer_texts.dart';

import 'offer_samples.dart';

void main() {
  final now = DateTime(2027, 1, 9, 9, 41);

  test('every way a sync ends says something', () {
    for (final bank in OfferBank.values) {
      for (final outcome in OfferSyncOutcome.values) {
        final m = syncMessage(
          bank,
          OfferRunResult(outcome, ready: 58, cards: 3, added: 52, total: 96),
        );
        expect(m.title, isNotEmpty, reason: '$outcome');
        // Nothing left to press means the text itself must say what is up.
        expect(m.body != null || m.action != null, isTrue, reason: '$outcome');
      }
    }
  });

  test('the numbers in the messages', () {
    (String, String?) say(OfferRunResult r, [OfferBank b = OfferBank.chase]) {
      final m = syncMessage(b, r);
      return (m.title, m.body);
    }

    expect(
      say(
        const OfferRunResult(
          OfferSyncOutcome.done,
          ready: 58,
          cards: 3,
          added: 58,
          total: 58,
        ),
      ),
      ('58 offers ready', 'Added to 3 Chase cards.'),
    );
    expect(
      say(const OfferRunResult(OfferSyncOutcome.done, ready: 1, cards: 1)),
      ('1 offer ready', 'They were already on your cards.'),
    );
    expect(
      say(const OfferRunResult(OfferSyncOutcome.stopped, added: 52, total: 96)),
      ('Stopped', '52 of 96 added.'),
    );
    expect(
      say(
        const OfferRunResult(
          OfferSyncOutcome.repeatedErrors,
          added: 40,
          total: 96,
        ),
      ),
      ('Stopped after repeated errors', '40 added, 56 left. Try again later.'),
    );
    // Reading works, adding is switched off.
    expect(
      say(const OfferRunResult(OfferSyncOutcome.done, cards: 1)).$1,
      'Adding offers is paused',
    );
  });

  test("a bank's row on Cards", () {
    OfferRowText row(OfferConnection? c, {int saved = 0, bool read = true}) =>
        bankRowText(
          OfferBank.chase,
          c,
          saved: saved,
          settings: OfferBankSettings(read: read, group: 1, ids: const {}),
          now: now,
        );
    OfferConnection c(
      OfferSyncOutcome? last, {
      String? profile = 'p',
      int? added,
      int? total,
    }) => OfferConnection(
      login: OfferLogin.first(OfferBank.chase),
      profile: profile,
      connectedAt: now,
      lastSyncedAt: now.subtract(const Duration(days: 6)),
      lastOutcome: last,
      addedCount: added,
      totalCount: total,
    );

    expect(row(null).button, 'Connect');
    final good = row(c(OfferSyncOutcome.done), saved: 58);
    expect(
      (good.title, good.body, good.button),
      ('58 offers', 'Synced 6 days ago', 'Sync'),
    );
    final restored = row(c(null, profile: null), saved: 58);
    expect(
      (restored.title, restored.button),
      ('Sign in to update offers', 'Sign in'),
    );
    final cut = row(
      c(OfferSyncOutcome.interrupted, added: 52, total: 96),
      saved: 52,
    );
    expect(
      (cut.title, cut.body, cut.button),
      ("We didn't finish", '52 of 96 added', 'Continue'),
    );
    expect(row(c(OfferSyncOutcome.unreadable)).button, 'Try again');
    final off = row(c(OfferSyncOutcome.done), saved: 31, read: false);
    expect((off.title, off.button), ('Syncing is paused', null));
    expect(off.body, contains('31 saved offers'));
  });

  test('the end of an offer', () {
    String? ends(String? on) => endsText(sampleOffer('A', endsOn: on), now);
    expect(ends('2027-01-09'), 'Last day');
    expect(ends('2027-01-10'), '1 day');
    expect(ends('2027-01-12'), '3 days');
    expect(ends('2027-01-13'), 'Jan 13');
    expect(ends('2027-10-31'), 'Oct 31');
    expect(ends('2028-02-10'), 'Feb 2028');
    expect(ends(null), isNull);
    expect(endsSoon(sampleOffer('A', endsOn: '2027-01-16'), now), isTrue);
    expect(endsSoon(sampleOffer('A', endsOn: '2027-01-17'), now), isFalse);
    expect(
      endsInFull(sampleOffer('A', endsOn: '2027-02-10'), now),
      'February 10',
    );
    expect(
      endsInFull(sampleOffer('A', endsOn: '2028-02-10'), now),
      'February 10, 2028',
    );
  });

  test('one line under a store', () {
    final flex = sampleCard('f', 'Freedom Flex', lastFour: '1234');
    String line(BankOffer o, {bool all = false}) =>
        storeLine(onCards(o, all ? const [] : [flex]), {'f': flex});
    expect(line(sampleOffer('A')), '10% back on Freedom Flex');
    final slate = sampleCard('s', 'Slate');
    expect(
      storeLine(
        onCards(sampleOffer('A'), [flex, slate]),
        {'f': flex, 's': slate},
        cardOrder: ['s', 'f'],
      ),
      '10% back on Slate',
    );
    expect(
      line(sampleOffer('A', isPercent: false, minSpend: 50)),
      '\$10 back if you spend \$50',
    );
    expect(
      line(
        sampleOffer(
          'A',
          value: 5,
          bank: OfferBank.usBank,
          channel: OfferChannel.pump,
        ),
        all: true,
      ),
      '5% back at the pump, U.S. Bank',
    );
  });
}
