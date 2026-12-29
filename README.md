<div align="center">

<img src="assets/logo.png" width="96" alt="SwipeWise logo">

# SwipeWise

### The right card, here, now.

**SwipeWise tells you which of your credit cards to use at the store you're in, so you earn the most cashback and points.** Your wallet stays on your phone. No account needed.

<br>

<img src="play_store_listing/cover.png" width="720" alt="SwipeWise">

</div>

---

I built SwipeWise for my own use. It's been useful to me, so I'm sharing it in case it
helps someone else. The card picker is free, and the app and its reward data are open source.

Most rewards apps stop at the category: *"use this card for groceries."* SwipeWise goes one
level deeper, to the **store and the brand**. Walk into Whole Foods and it tells you to tap
your Prime Visa for **5%**, not just "a grocery card."

## Try it

SwipeWise is free on Google Play:

**[Get it on Google Play](https://play.google.com/store/apps/details?id=com.appsoflife.swipewise)**

No account needed, and your wallet lives on your phone. Prefer to build it yourself?
See [Get started](#get-started).

Prefer an APK? Each [GitHub release](https://github.com/jacobceles/swipewise/releases/latest)
from 1.0.50 has the same file Google Play signs, with its checksum. It doesn't update itself, so
Google Play is still the recommended way to install.

## What you get

- **Best card at every store.** Store and brand level, not just categories. Whole Foods:
  Prime Visa (5%). Costco: a card Costco actually takes.
- **A nudge when you arrive.** An optional notification shows your best card as you walk into
  a store, without opening the app.
- **Your bank's offers, added for you.** Connect Chase or U.S. Bank, and every cash-back offer is
  added to your cards and shown at the stores where it works. SwipeWise is not affiliated with
  Chase or U.S. Bank.
- **Your wallet in seconds.** Pick your cards from 400+ US and Canadian credit cards across
  23 issuers. No forms, no card numbers, no account.
- **Every card ranked.** The Advisor ranks every card you own by nearby store, spend category
  or merchant brand, with one search across all three.
- **Private.** Your wallet lives on your phone, and backup is opt-in. More below.

## Screens

<div align="center">
<table>
  <tr>
    <td align="center"><img src="play_store_listing/screenshots/free/1-know-which-card-to-use.png" width="220"><br><sub><b>Know which card to use</b></sub></td>
    <td align="center"><img src="play_store_listing/screenshots/free/2-best-card-every-store.png" width="220"><br><sub><b>Best card, every store</b></sub></td>
    <td align="center"><img src="play_store_listing/screenshots/free/3-bank-offers-added-for-you.png" width="220"><br><sub><b>Bank offers, added for you</b></sub></td>
    <td align="center"><img src="play_store_listing/screenshots/free/4-every-card-ranked.png" width="220"><br><sub><b>Every card, ranked</b></sub></td>
    <td align="center"><img src="play_store_listing/screenshots/free/5-best-card-per-category.png" width="220"><br><sub><b>Best card per category</b></sub></td>
    <td align="center"><img src="play_store_listing/screenshots/free/6-add-your-cards-in-seconds.png" width="220"><br><sub><b>Add your cards in seconds</b></sub></td>
    <td align="center"><img src="play_store_listing/screenshots/free/7-canadian-cards-too.png" width="220"><br><sub><b>Canadian cards too</b></sub></td>
  </tr>
</table>
</div>

## Privacy

What leaves your phone, and what doesn't:

- **The free app doesn't collect your bank login, balances or transactions.** Bank offers is
  optional: you sign in at Chase or U.S. Bank on the bank's own site, opened in the app, and what
  you type goes to the bank. The app reads the offers there, adds them to your cards and keeps
  them on your phone ([how it works](docs/offers.md)).
- **Signing in is optional.** Skip it and the app works the same, keyed to an id made on your
  phone that is never sent anywhere. Signing in creates an account with your email and name;
  backup is separate.
- **Backup is opt-in and off by default.** Unless your account already has an existing server
  backup, nothing is uploaded unless you turn it on. When you do, it carries your cards, your edits
  to them, your bank offers and your preferences, [documented field by field](docs/BACKUP_SCHEMA.md).
- **No tracking, no ads.** Nothing records which cards you're shown or what you tap. Crash
  and diagnostic reports via Firebase Crashlytics (anonymous install ID, session starts); we
  don't attach wallet or location data.
- **Store-alert diagnostics are optional.** Setup asks; once on it works automatically, and
  Profile → Improve store alerts turns it off. Reports carry alert
  timing (including how many minutes apart visits were, never a clock time), coarse
  location-quality buckets, motion-derived outcomes and Android capability states,
  with no coordinates, stores, routes, account IDs, cards or raw logs, and aren't linked to your
  account. Pending data stays on your phone up to 48 h; sent reports expire after 90 days, and you
  can request deletion. See [docs/nearby.md](docs/nearby.md#store-alert-diagnostics).
- **Daily health check (always on).** Once a day, on a fixed schedule and whether or not alert
  reports are shared, the app sends its build, Android version, manufacturer category, the on/off
  state of the permissions and battery settings store alerts need, and whether store areas are
  registered. No location, stores, visits, alerts or their timing, cards or IDs; not tied to your
  account or install; expires 90 days after receipt. See
  [docs/nearby.md](docs/nearby.md#daily-health-check).
- **Location.** Foreign-travel checks use offline US/Canada country polygons where confident;
  uncertain locations may send precise coordinates to the OS geocoder. Nearby-store searches
  send a location rounded to about 11 m through our service to Google Places.
- **Assets and fonts.** Card art may load from issuer CDNs or our catalog service and be cached; fonts (Inter and
  JetBrains Mono) load via Google Fonts at runtime.

Full details: [Privacy Policy](https://jacobcelestine.com/swipewise/privacy_policy.html).

## Built with

Flutter (Material 3), Riverpod, sqflite, Google Places API, native Android geofencing, and a
Cloudflare Worker serving the rewards catalog. Android today; iOS maybe later.

## Open source and contributing

The **app is open source**: fork it, check the privacy claims, build it yourself. The *data*
behind the recommendations is where contributions help most:

- [`assets/vocab/brands.json`](assets/vocab/brands.json) is the store and brand registry the
  app matches against, and **the file to contribute to**. Adding a store is a one-line JSON
  edit (see [docs/classifier-and-brands.md](docs/classifier-and-brands.md)).
- [`assets/catalog/free.json`](assets/catalog/free.json) is the rewards **catalog**: card
  products, earn rules, point values and perks. It is generated by a separate data pipeline,
  so a direct edit gets overwritten on the next publish. Card-data fixes go through the
  pipeline rather than a PR here. The app fetches it from the catalog API, so fixes ship
  without an app release (see [docs/reward-catalog.md](docs/reward-catalog.md)).

Good first contributions: add the stores you shop at. Start with the
[architecture overview](docs/architecture.md) to see how the pieces fit.

**Other code in the repo:** the app also contains bank-linking and transaction features I
use personally. These are not a public bank-sync offering. Provider credentials and the
hosted account-service implementation are not included here. Reusing those integrations
requires your own provider access and credentials, a compatible backend and integration
work; a local UI flag does not grant access to my hosted service. See [setup](docs/setup.md).

## Get started

Requires the Dart SDK 3.14 or later (built with Flutter 3.50, stable channel).

```bash
flutter run --dart-define-from-file=keys.free.json
```

`keys.free.json` is committed: it holds three public URLs and no credential. The Places key
lives in a Cloudflare Worker, and the app talks to that rather than to Google directly.
`tool/verify_release_apk.py` verifies that no Places or bank-aggregator credentials can reach the
APK, and runs as an automated gate on app/workflow pull requests.

> **Local builds:** Live `/places/nearby` calls require Firebase App Check. Local debug builds
> need a registered Firebase debug token; release builds you sign yourself fail Play
> Integrity attestation. See [docs/setup.md](docs/setup.md). Contributed brands in `brands.json`
> reach installed apps after publication to R2.

Full build, release and keys details: [docs/setup.md](docs/setup.md).

## Documentation

| Doc | Covers |
|---|---|
| [Architecture](docs/architecture.md) | How the app, classifier and catalog fit together |
| [Classifier & brands](docs/classifier-and-brands.md) | How a merchant becomes a recommendation |
| [Reward catalog & engine](docs/reward-catalog.md) | Catalog data and the reward engine and ranker |
| Catalog API *(separate private repo)* | The Cloudflare Worker that serves the catalog. Server code lives outside this repo so user-data infrastructure never shares a deploy with the public catalog API; see [what a wallet backup stores](docs/BACKUP_SCHEMA.md) |
| [Nearby & geofences](docs/nearby.md) | Google Places search, tile cache, geofences, notifications |
| [Bank offers](docs/offers.md) | Reading and adding Chase and U.S. Bank offers, and fixing it from the server |
| [Database](docs/database.md) | Full SQLite schema |
| [Setup](docs/setup.md) | Keys, build flags, git hooks, troubleshooting |
| [Privacy](https://jacobcelestine.com/swipewise/privacy_policy.html) | What's collected, where it goes, what's never stored |

## License

[MIT](LICENSE). Use it, fork it, ship it. Attribution and the licence text are the only
conditions.

One thing worth knowing: the recommendations are only as good as the data behind them, the
brand registry and the rewards catalog. Keeping 400+ cards accurate as issuers reword their
terms is the ongoing work. `assets/vocab/brands.json` is the file to send a PR against; card
data goes through the pipeline rather than a direct edit
(see [docs/reward-catalog.md](docs/reward-catalog.md)).
