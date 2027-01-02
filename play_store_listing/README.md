<div align="center">

<img src="icon_512.png" width="112" alt="SwipeWise app icon">

# SwipeWise — Play Store listing

</div>

The assets that ship on the store listing, and the declarations SwipeWise makes about the data it
handles. The declarations live here, in the public repo, for the same reason
[`docs/BACKUP_SCHEMA.md`](../docs/BACKUP_SCHEMA.md) does — so they can be checked against the code
that produces them.

The store listing, this file and the
[privacy policy](https://jacobcelestine.com/swipewise/privacy_policy.html) have to agree. Change
one, change all three.

## Assets

| Console field | Source | Spec |
|---|---|---|
| App name | — | `SwipeWise` |
| App icon | `icon_512.png` | 512×512, opaque |
| Feature graphic | `cover.png` | 1024×500 |
| Phone screenshots | `screenshots/free/*.png` — all 7 | ≤2:1, 320–3840 px/side |
| Short description | *Which credit card to use at every store — for maximum cashback and points.* | ≤80 |
| Full description | `full_description.txt` | ≤4000 |
| Category / tag | — | Finance / Personal finance |
| Target audience | — | **18+ only** — any younger band triggers Families policy |

⚠️ **Screenshots must match the build being listed.** `screenshots/free/` holds captioned frames around
**real captures of the free build** (`screenshots/raw/`, a demo wallet, no personal data), not wireframes.
The offers and their shops are made up; the alert is a test alert. The `Play Store listing` section of
`../wireframe.pen` is the older set. Free shows three tabs (Cards, Advisor, Profile).

The Cards tab is not in the set: in the free tier it is a plain list of cards until the user types
limits (`Cards, no limits entered` in `../wireframe.pen`).

`screenshots/pro/` holds the four-tab set, kept for when those tabs ship. **Never upload it to the
current listing** — two of them show screens the listed build does not have, which is a misleading
listing regardless of the code being present.

## Data safety

What leaves the device, and under what conditions.

| Category → Type | Collected | Shared | Required? | Purpose | Linked |
|---|---|---|---|---|---|
| Location → Precise location | Yes | **Yes** | Optional | App functionality | No |
| Personal info → Name | Yes | No | Optional | App functionality | **Yes** |
| Personal info → Email address | Yes | No | Optional | App functionality | **Yes** |
| Personal info → User IDs | Yes | No | Optional | App functionality | **Yes** |
| Financial info → User payment info | Yes | No | Optional | App functionality | **Yes** |
| Financial info → Other financial info | Yes | No | Optional | App functionality | **Yes** |
| Health and fitness → Fitness info | Yes | No | Optional | **Analytics** | No |
| App info and performance → Crash logs | Yes | No | **Required** | **Analytics** | No |
| App info and performance → Diagnostics | Yes | No | **Required** | **App functionality**, **Analytics** | No |
| Device or other IDs | Yes | No | **Required** | **Analytics** | No |

Everything else **No**. Nothing is **Ephemeral**.

"Collected" means *transmitted off the device* — to us or to anyone else. It does not mean stored:
everything in `swipewise.db` stays on the phone unless the user signs in and switches backup on.

- **Precise, not Approximate** — the coordinate is rounded to ~11 m, and Google's "approximate"
  means an area of ≥3 km², and the app requests `ACCESS_FINE_LOCATION`.
- **Only location is Shared.** Sharing means transfer to a third party; Google Places is one.
  Firebase and Cloudflare process on our behalf, which is collection, not sharing.
- **Nothing is Ephemeral.** Our own service holds location in memory and stores nothing, but that
  option asserts it about the whole path, and Places' retention is not ours to promise.
- **Crash data is Analytics**, not App functionality — Google's definition is "diagnose and fix bugs
  or crashes". Location stays App functionality; there the data *is* the feature.
- **Crash data, Diagnostics and Device or other IDs are Required, everything else Optional.** Crashlytics and the
  daily health check have no in-app toggle (the store-alert reports do, but they sit under the
  same Required category). Location
  has a permission the user can decline. The Personal info rows need sign-in; the Financial info
  rows need sign-in **and** backup switched on.
- **Financial info is declared** because a backup carries last-four digits and the manual credit
  limit ([`docs/BACKUP_SCHEMA.md`](../docs/BACKUP_SCHEMA.md)), both reachable without a bank via
  `manual_card_flow_screen.dart`.
- **Bank offers (first release that has them) add one row: Financial info → Purchase history**,
  Collected, not Shared, Optional, App functionality, Linked. With backup on, it says which offers
  are used, and an offer used at a named store is a purchase made there. The date, amount and
  number of uses stay on the phone, but Google's definition is any "information about purchases".
  The offers themselves, the bank's name and the cards' last four digits fit the two Financial info
  rows above. Change the form together with that release, not before.
- **What someone types at their bank is not collected.** They sign in on the bank's own site in a
  WebView; the app doesn't read the form, and nothing from the page is sent to us except through
  backup. *Send report*, offered when a sync fails, sends the bank, the step and a fixed error word
  through Crashlytics: inside Crash logs and Diagnostics.
- **Store-alert diagnostics are inside the Diagnostics row.** Optional: setup asks new users (*Share
  alert reports* / *Not now*), installs from before that question default on, and Settings turns
  it off. Reports hold alert timing (each check's rough offset in minutes within one report,
  never dates), coarse location-quality buckets, motion-derived outcomes,
  Android capability states, app build, manufacturer category and Android version, plus optional
  fixed-choice feedback — no coordinates, store names/IDs, routes, account/install/advertising IDs,
  cards, free text or raw logs. Not linked to the user (App Check attestation, not identity);
  encrypted in transit; pending data kept ≤48 h on device, sent reports expire 90 days after
  receipt (+≤1 h cleanup, provider recovery history separate); deletable in-app via *Delete sent
  diagnostics*. Because Crashlytics is required in every distributed version, the Diagnostics row
  stays **Required** — the opt-out does not change the form.
- **The daily health check is inside the Diagnostics row too, and is always on** (1.0.31+). Once a
  day, on a fixed schedule, whether or not *Share alert reports* is on: app build, Android version,
  manufacturer category, the on/off state of notifications, location access, physical activity,
  alarms & reminders, battery saver and battery restrictions, and whether store areas are
  registered. No location, store names, visits, alerts or their timing, cards or IDs. Not linked
  (no account, install or advertising ID; App Check, not identity); not shared; encrypted in
  transit; expires 90 days after receipt; not user-deletable because nothing ties it to a user.
  It makes the row **Required** on its own, and adds the **App functionality** purpose: it
  checks that store alerts can still work. No other row changes. Play Console changes for
  1.0.31, all in App content → Data safety → App info and performance → Diagnostics:
  1. *Is this data collected, shared, or both?* — unchanged: **Collected** only.
  2. *Is this data processed ephemerally?* — unchanged: **No**.
  3. *Is this data required for your app, or can users choose whether it's collected?* —
     unchanged: **Required** (now true of the health check itself, not only of Crashlytics).
  4. *Why is this user data collected?* — **add App functionality**; keep **Analytics**.
  5. Encrypted in transit and the deletion answer stay as they are (deletion covers
     account data and *Delete sent reports*; health checks expire on their own).
- **Fitness info is declared (from 1.0.50)**, although the app has no fitness features: Google's
  Fitness info covers physical activity. The app holds `ACTIVITY_RECOGNITION`, and each check in a
  shared alert report carries the latest reading (still, walking or in a vehicle) with a rough age,
  plus motion-derived outcomes (for example "rejected as moving"). Optional: both the permission
  and *Share alert reports* can be declined. Never write that activity
  information "never leaves the device". Step counts do stay on the phone (arrival policy 17 reads
  the step counter, no report carries it), so they are not collected in the form's sense.
- **1.0.47 (arrival policy 12) changes nothing here.** Its two new report fields, whether an alert
  was withdrawn because the phone drove off and how long the phone stayed in a store area that did
  not alert, are coarse alert outcomes inside the same Diagnostics row; no answer changes.
- **Arrival policy 16 (after 1.0.56) adds one report field**: how the delayed sound of an alert posted
  silently ended, as one of five fixed words, never a time, a store or what the user did with the
  alert. Same Diagnostics row, same purpose and same opt-out as the other alert outcomes.
- **Arrival policy 18 (after 1.0.62) adds four**: what showed the arrival (one of three fixed words), and
  yes or no for steps being readable, activity recognition missing a drive, and the car having rolled in.
  Same row; no answer changes. Steps and activity are deliberately one word, `on_foot`.
- **Arrival policy 19 (after 1.0.63) adds two**: whether a check was the first or second return to a crowded place, and
  what Battery Saver does to the location (one of five fixed words). Same row; no answer changes.

### Security

| Question | Answer |
|---|---|
| Allows account creation? | **Yes — OAuth.** Signing in with Google mints a Firebase Auth user |
| Log in with accounts made outside the app? | Yes |
| Encrypted in transit / at rest | Yes / Yes |
| Data deletion request? | **Yes** — https://jacobcelestine.com/swipewise/delete_account.html; sent diagnostics are separately deletable in-app (*Delete sent reports* in Profile → Improve store alerts), no account needed |
| Deletion *without* deleting the account? | No — turning backup off keeps the stored copy |

Account creation gates the deletion question: answering "no" makes that answer unreachable.
On-device, `swipewise.db` relies on Android's full-disk encryption, not an app-level layer — say so
rather than implying a second one. **Sign-out clears this device's wallet/account data**, but keeps
the remote account and its existing server backup.

## Permission declarations

**Advertising ID — not used.** No `AD_ID` permission, no ads SDK, nothing pulls one transitively.

**Battery optimization exemption — not requested.** No `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`
(1.0.35+). The *Unrestricted battery* switch opens SwipeWise's own page in Android Settings
(Battery → Unrestricted), or the battery optimization list where that page is missing; the app
reads the result from `PowerManager` and shows no exemption dialog.

### ACTIVITY_RECOGNITION

Appears under *Health data permissions*, because Android treats physical activity as
health-adjacent. Answering "no health features" elsewhere stays correct; this is where the
non-health use gets explained.

> SwipeWise notifies users when they arrive at a nearby store where one of their credit cards
> earns extra rewards. It uses activity recognition for one purpose: to tell an actual store
> visit apart from driving past one.
>
> The app subscribes to activity transitions for IN_VEHICLE, STILL and WALKING. When a
> transition fires, the app records only the most recent activity type and the times of the
> latest driving, stopping and walking. While it checks whether the user has arrived, it also
> reads the phone's step counter, for at most two seconds each time. After a drive, a
> notification first waits without a sound; walking, steps since the drive, or having left the
> vehicle shows that the user has arrived, and the notification then sounds. This stops alerts
> at a red light beside a shop the user is not visiting. In busy shopping streets the activity
> is one of the signals that must clear before a notification. The same signals are used to
> defer searching for stores until the user has stopped driving, which avoids doing that work
> mid-journey.
>
> SwipeWise does not provide health or fitness features. The app explains this use and asks the
> user to agree before requesting the permission. Only the most recent readings are kept, in
> local app storage, where the notification logic reads them back; there is no activity or step
> history, and step counts never leave the phone. If the user shares store-alert reports, which
> is optional, each alert check in a report says whether the latest reading was still, walking
> or in a vehicle and roughly how old it was, along with coarse outcomes (for example that an
> alert was deferred because the user appeared to be driving). Reports are not linked to the
> user. The permission is optional; declining it only makes arrival notifications less accurate.

Accurate against `Arrival.kt`, `Steps.kt`, `Looks.kt`, `ActivityState.kt`,
`ActivityTransitionReceiver.kt`, `ArrivalPolicy.kt` and `DwellCheckReceiver.kt` (arrival policy 19,
after 1.0.63): the proofs of arrival, the quiet alert, the dense rules, and SharedPreferences-only
storage. The in-app disclosure (`activityCollect`, `activityPoints`) and the privacy policy say the
same about steps. **If that logic changes, change this.** The
1.0.50 wording replaces a claim that the reading is never transmitted, which was wrong: reports carry
it (`activityState`, `activityAgeBucket`). The owner pastes it into Play Console (App content →
Health apps / Activity recognition declaration).

### FOREGROUND_SERVICE_DATA_SYNC

Declared as **Data sync → Network processing**, and as *user-initiated*. Two services, each only for
something the user started, with a visible progress notification for as long as it runs:

- `LinkSyncForegroundService`, during a bank connection: holds the network open while the app polls
  for one-time-passcode prompts, and stops when the connection ends.
- `OfferSyncService`, during a sync of bank offers: lets the app go on reading the offers and adding
  them to the user's cards. It stops when the sync ends, needs the user, or the app is swiped away.

Nothing syncs by itself: accounts and offers refresh only when the user asks for it.

### ACCESS_BACKGROUND_LOCATION

**App purpose:**

> SwipeWise tells you which of your own credit cards to use at the store you are standing in, so you
> earn the most cashback and points. You add your cards from a built-in catalog; no account, bank
> connection or full card number is needed. SwipeWise compares the reward rates your cards pay at that
> store or brand, shows you the best one, and can alert you when you arrive at a store. Your cards are
> stored on your device unless you sign in and turn on backup.

**Location access** (one feature only):

> Store alerts. SwipeWise registers geofences around nearby stores. When the user arrives at one,
> Android wakes the app and it posts a notification naming their best card, for example "You're near
> Whole Foods Market. Use Prime Visa for 5%". The reminder only helps at the moment of payment, when
> the phone is in a pocket, so it must work when the app is closed or not in use. With foreground-only
> access, the user would have to open the app at every store, and the alert would have no purpose.

**Why foreground-only is insufficient:**

> The alert exists to reach the user as they walk into a shop, when the phone is in their
> pocket. Foreground-only access would require the user to open the app and keep it on screen
> at the moment of arrival — by which point they already know where they are, and the
> recommendation has no value. There is no version of this feature that works while the app is
> in the foreground.

**How location is handled:**

> Detection runs on the device. SwipeWise registers native Android geofences for nearby stores.
> Android wakes the app when the phone enters or leaves one. The app itself then decides on the
> device, from a few short location readings, whether the user has stopped at the store. After the
> phone has driven out of the area whose stores are registered, the app also takes a location
> reading about once a minute until it slows down, to register the stores around it. To find which stores are nearby, a latitude/longitude rounded to four decimal places
> (~11 m) is sent to a stateless SwipeWise lookup service, which forwards it to the Google
> Places API and returns the results; that service exists so the Google API key is held on a
> server rather than inside the app, and it stores and logs nothing it receives. No location
> history is retained anywhere: the only position stored at rest is a single row on the device
> recording where geofences were last registered, overwritten on every refresh and deleted on
> uninstall.

These use Google's own phrase — *"when the app is closed or not in use"* — and match the in-app
disclosure in `NearbyPermissionGate`, which is what reviewers cross-check. From 1.0.50 the app shows
that disclosure before **every** location request, the first ("While using the app") included; Google
rejected the release on 2026-12-21 because Android's prompt came first.

## Regenerating assets

- **Icon** — `magick assets/icon_foreground.png -resize 512x512 -background white -alpha remove -flatten play_store_listing/icon_512.png`
- **Feature graphic** — Gemini, with [`../assets/logo.png`](../assets/logo.png) as the brand
  reference; 1024×500, dark background, no baked-in text.
- **Screenshots** — capture the free build on an emulator with a demo wallet (debug build, so App
  Check passes; `adb shell pm grant` background location and activity recognition, allow alarms and
  unrestricted battery, so no banners show). Bank offers: the pretend bank in `tool/offers_fake/` with
  made-up shops. The store alert is a real notification from Profile's debug-only *Test store alert*;
  `settings put secure lock_screen_notification_minimalism 0` shows it in full on the lock screen. Cut
  the top 132 px (status bar and DEBUG ribbon) off each capture except the lock screen, save them in
  `screenshots/raw/` and run `python3 screenshots/frame.py path/to/Inter.ttf`.
