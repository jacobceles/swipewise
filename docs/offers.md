# Bank offers

Chase and U.S. Bank give cardholders cash-back offers that count only once they are added. The app adds all of them
and shows each one where it helps. Free, on Android, US cards.

## A sync

| Part | Where |
|---|---|
| Bank's page: a WebView in `MainActivity`, one cookie profile per login, `FLAG_SECURE` while it is open | `OfferBankPlugin.kt` |
| Script in that page: reads offers, presses the bank's own buttons | `assets/offers/chase.js`, `usbank.js` (Android assets) |
| Order of a sync, tries, waits and how it ended | `lib/offers/offer_run.dart` |
| What an offer's words mean | `lib/offers/offer_normalizer.dart` |
| Which store it is for | `lib/offers/offer_matcher.dart`, `offer_advice.dart` |
| Going on without the app on screen, with a progress notification | `OfferSyncService.kt`, `OfferSync` in `offer_providers.dart` |
| Every message | `lib/screens/offers/offer_texts.dart` |

- The person signs in on the bank's own page. The app never reads or stores a username, password or code. Saved cookies
  stay in the login's profile; **Disconnect** deletes the profile, the offers, and with the next upload their backup.
- Scripts run only in the pages `OfferSite` names, over https, and send no request of their own. A card leaves the page as
  a hash and its last four digits.
- **The bank's list decides** what is added, never that a button was pressed. Chase takes groups of 10 with a fresh list
  after each; U.S. Bank takes one at a time (10 together added 2).
- An offer that still isn't added at the end is looked up once more before it is called failed; Chase's list can lag.
- One page shows a whole sync: first finding the offers, when nothing is added yet, then each offer as it is added. An offer
  is shown as added only once the bank's list says so.
- A sync goes on when the person leaves the app or locks the phone. It stops and calls them when the bank wants a sign-in or
  the app has a question. Where Android doesn't allow it, the sync pauses until they are back. Swiping the app away ends it;
  the next sync goes on from there.

## More than one login at a bank

A personal and a business sign-in are two `OfferLogin`s, each with its own cookies, cards, list and sync. An offer that
both have is one offer with both cards. Chase names the cards of a login. U.S. Bank doesn't, so the app asks "Which cards
are on this login?" once, only when more than one card is possible, and again when another U.S. Bank card is added to the
wallet. A card that is on no login gets "isn't included yet", which opens the sign-in for another login.

## When a bank changes its page

1. **On the phone:** a whole list is read before anything is saved. If under a quarter of the saved offers are as they were
   (from 10 saved), or none of the cards are, nothing is saved or added until the person chooses "Use the new list". This
   also catches signing in with the other login. A card that is gone at the bank takes its offers along. A new login with the list of an old one is asked about too.
2. **From our server:** a signed `undo` with a time span takes each login that last synced in it back to its last list from
   before. The phone keeps five lists, at most one a day, in `offer_copies`; they are not in the backup. What was marked as
   used stays marked. Offers that were added at the bank stay added there; they cost nothing.

## Traps

- Chase's sign-in form lies in a frame **over the dashboard, at the dashboard's address**. The address alone reads as
  signed in, so the script tells the app when the frame shows.
- A page that knows it is hidden slows its own timers down: about 30 offers a minute instead of 150 (emulator). So the
  WebView isn't told that the app left the screen while `OfferSyncService` runs.
- Chase's offers page needs an `accountId` in its address. The script finds one in the signed-in page.
- The same Chase offer has one id on every card, and is added on each by itself.
- U.S. Bank has one list for all eligible cards and doesn't say which those are.
- An offer is named at a store only when that is certain: the whole name is one brand's, or the names are equal and the
  bank's category fits. Its terms must say it works in person, and the store must take the card.

## What is said about an offer

- **How often it works** (`usesText`: "works once", "up to 3 times"), in the alert, on the store's page and in the lists, when the
  bank says so. The app doesn't say how much of it is left: only the bank knows.
- **Which card to pay with:** of several that have the offer, the one that earns most at that store. `BestCardLookup` and
  `CardPick` carry the order of the cards (`cardOrder`) for it. The ranking itself never counts an offer: it works once or a
  few times, the best card every time.
- **"Above about $75, X earns more"** on the store's page (`OfferComparison.bestFrom`): where the other card's lead has eaten up
  the most the offer gives back. Left out when the offer has no maximum, a rate isn't known, the point is under the offer's minimum
  or over $500, or the other card always earns more.
- **Offers for a whole kind of store:** U.S. Bank has three, named exactly "Dining", "Grocery" and "Home Improvement". The store's page shows
  them with "Should count here. Check the terms.", since the card network decides what a store counts as. They are never in an
  alert or a store list (`OfferIndex.forKind`, apart from `at`).

## Fixing it without an app update

`/offers-config.json` on our API can correct names in a bank's page, make groups smaller, stop adding, or pause a bank
(`offer_settings.dart` has the keys and limits). It is signed (`tool/sign_offers_config.sh`), the public key is in
`OfferSignature`, and a phone takes only a higher version than it has. Anything else needs a release.

## Testing without a bank

`tool/offers_fake/` puts pretend bank pages into a debug build, with a scenario for every way a sync can end. They prove
the app's side only: after a change to a script, also open both real sign-in pages, where nothing needs to be typed.
