# Bank offers

Chase and U.S. Bank give cardholders cash-back offers that count only once they are added. The app adds all of them
and shows each one where it helps. Free, on Android, US cards.

## A sync

| Part | Where |
|---|---|
| Bank's page: a WebView in `MainActivity`, one cookie profile per bank, `FLAG_SECURE` while it is open | `OfferBankPlugin.kt` |
| Script in that page: reads offers, presses the bank's own buttons | `assets/offers/chase.js`, `usbank.js` (Android assets) |
| Order of a sync, tries, waits and how it ended | `lib/offers/offer_run.dart` |
| What an offer's words mean | `lib/offers/offer_normalizer.dart` |
| Which store it is for | `lib/offers/offer_matcher.dart`, `offer_advice.dart` |
| Every message | `lib/screens/offers/offer_texts.dart` |

- The person signs in on the bank's own page. The app never reads or stores a username, password or code. Saved cookies
  stay in the bank's profile; **Disconnect** deletes the profile, the offers, and with the next upload their backup.
- Scripts run only in the pages `OfferSite` names, over https, and send no request of their own. A card leaves the page as
  a hash and its last four digits.
- **The bank's list decides** what is added, never that a button was pressed. Chase takes groups of 10 with a fresh list
  after each; U.S. Bank takes one at a time (10 together added 2).
- A sync runs only while its screen is open. Leaving pauses it, with a notification; a closed app goes on from there.

## Traps

- Chase's sign-in form lies in a frame **over the dashboard, at the dashboard's address**. The address alone reads as
  signed in, so the script tells the app when the frame shows.
- Chase's offers page needs an `accountId` in its address. The script finds one in the signed-in page.
- The same Chase offer has one id on every card, and is added on each by itself.
- U.S. Bank has one list for all eligible cards and doesn't say which those are.
- An offer is named at a store only when that is certain: the whole name is one brand's, or the names are equal and the
  bank's category fits. Its terms must say it works in person, and the store must take the card.

## Fixing it without an app update

`/offers-config.json` on our API can correct names in a bank's page, make groups smaller, stop adding, or pause a bank
(`offer_settings.dart` has the keys and limits). It is signed (`tool/sign_offers_config.sh`), the public key is in
`OfferSignature`, and a phone takes only a higher version than it has. Anything else needs a release.

## Testing without a bank

`tool/offers_fake/` puts pretend bank pages into a debug build, with a scenario for every way a sync can end. They prove
the app's side only: after a change to a script, also open both real sign-in pages, where nothing needs to be typed.
