# Nearby stores

Google Places discovers potential purchase locations; Android geofences wake a bounded
arrival verifier. A nearby pin, elapsed timer, missing location or silent activity feed is
**not** proof of arrival. Recommendations use the same classifier and ranker as the Advisor.

## Fetch + tile cache

[`google_places_provider.dart`](../lib/nearby/google_places_provider.dart) calls
`places:searchNearby`, normally through the authenticated Places proxy. The field mask is
`id`, `displayName`, `location`, `primaryType` and `businessStatus`. Coordinates sent to the
service, including refinement centres, are rounded to four decimals (roughly 11 m).

- Requests contain at most 50 types and return at most 20 nearest results, with no next page.
  Base batches interleave the selected types. Any batch proves coverage only to its farthest
  result, and an empty one proves none: Google has returned short replies in towns with many
  more matching places. A failed batch proves none for its types.
- Dense searches split saturated type batches into halves, breadth-first: every base batch
  is split before any half, and within a level the smallest coverage goes first. Both halves
  are requested in parallel, up to `maxRefinementRequests` (six) extra requests per search.
  Sparse searches incur none. A partial search proves zero coverage. Extra requests cost API
  quota; the budget is deliberately finite, not an exhaustive-city guarantee.
- `NearbySearchResult` separates known merchants, a conservative covered circle (the shortest
  reach of any reply), partial failure and the **cap reach**: the shortest reach of a reply
  that hit the 20-place cap, or none. A cap reach under 150 m is the only evidence of a dense
  area, whichever reply set the coverage; when the cap reach is the coverage, the search is
  cap-limited. A store takes the newest search that covered it, or a dense one within 150 m. One that no
  search judged (in a city, most of the saved ones, because a search is made where the phone was) counts as
  dense when the nearest search within 300 m is dense and no sparse one covered it; it is never made sparse this way. A partial result can provide useful fences but must remain retryable.
- [`tile_cache.dart`](../lib/nearby/tile_cache.dart) stores bounded snapshots in
  `merchant_search_cache` (DB v22; cap reach since v26): seven-day TTL, 200 cells and at
  most 18 footprints per approximately 1 km cell (a block walked with a search at every
  rounded point keeps every footprint within 150 m); the oldest replies make room. The query identity includes selected types and radius.
- A normal cache hit requires 150 m of coverage remaining. Successful cap-limited searches
  can also be reused at the **same coarse centre**, without claiming adequate coverage:
  recovery still checks location, but does not repeatedly buy the identical capped query
  while stationary. Partial failures and short replies are not reused this way: a short reply
  may come back fuller.
- Fresh matching snapshots in the 3×3 neighbourhood contribute known merchants, deduplicated
  and sorted by current distance. Their union is never declared one complete circle.
- **A known store disappears only when Google says it closed for good (`CLOSED_PERMANENTLY`), or when the
  list that told of it expires.** A reply that leaves a store out says nothing: an uncapped reply can still
  be short (see above), and a rule by covered area hid real stores, for alerts too. One reported closed goes
  from every saved list, whatever that list was looking for. The newest word wins, by the order of the replies
  and not the clock: reported open again, it is back. A new list for the same point takes the older one's valid
  stores over, each with its own age. The Stores list and the background registration both use what
  `TileCache.write` returns, so they follow the same rule. Lists saved before 1.0.59 hold no closed places: a
  store that closed since stays in them until a reply says so or they expire.
- Stale fallback returns nearby known merchants with **zero proven coverage**. Merchant
  distances cannot manufacture completeness. The old tile cache is disposable during the
  v21→v22 migration; wallets, mutes, picks and account settings are preserved.
- A pull to refresh on Stores skips the list saved for here, and saved lists stay until its search
  succeeded. The pull is over once it was answered: by a search, a saved list, or the error after its last
  retry (`FoundStoresNotifier` retries by itself, twice). One that something newer replaced is passed on, not
  lost. No pull deletes a list (until 1.0.58 it erased them all, in 1.0.59
  those up to about 2 km away): they are still valid, and all there is to show there offline. A partial
  reply adds its stores to a complete list and leaves that list's coverage alone. Changing the kinds of places erases nothing.
- After a move the open list and the registration of store alerts look around the same place at once. They run
  in the same isolate, so the second waits for the first one's reply and takes it if it reaches far enough
  (`GooglePlacesProvider.nearbyCovered`). The background worker has its own isolate and can't share a running
  search, only the saved list after it; that would take a claim in the database that the other one waits for.
- Network failures leave the shared circuit breaker alone. Upstream failures feed its
  three-failure/five-minute backoff. Authentication enforcement is not disabled for recovery.

## Place roots

[`place_roots.dart`](../lib/nearby/place_roots.dart) defines selectable groups of Google
types. The selection lives in `settings.nearby_place_type_ids` and affects both manual
search and automatic fencing. Google may return a more specific `primaryType` than the
parent type requested; downstream category mappings must retain those specific types.

Passive alerts exclude ATMs, roadside bus stops, generic `lodging`, apartment buildings
and apartment complexes. These remain available to manual search. Explicit hotel types
and train/subway/transit/bus stations remain eligible: a station is a potential ticket
purchase location, not evidence that the person intends to buy tickets. Generic native
Transit/Hotels metadata without a precise type stays suppressed until registration refreshes it.
Eligibility is enforced in Dart and native parsing/resolution, including cached results.

Travel ranking uses bundled public-domain US/Canada polygons for confident interiors,
with a conservative 40 km edge-uncertainty margin. Uncertain points geocode in the
background; foreground ranking does not wait for the OS geocoder. New searches still
need location and network access. The geocoder needs data too: without its answer the country of
the mobile network the phone is on decides (`TelephonyManager.getNetworkCountryIso`, no permission,
also in background registration). It comes last, because near a border the tower can stand on the
other side. In airplane mode it is empty.
While a new place is looked up, or without an answer, the last known country still counts within 40 km
of where it was known (`_KnownCountry`); only without one is the country unknown (home rates).

In the open app one position (`hereProvider`) decides the country for everything (stores, tiles,
brands, search, the ranking sheet, the travel banner) and whether a store list still counts: the newer
of the app's own last fix (`ownFixProvider`, fed by every fix `locationServiceProvider` gets) and
Android's last-known one. The own fix has no age limit; a last-known one alone counts for five minutes.
How old a fix is comes from `LocationService.fixAge` alone, and `LocationService.newer` compares two by
it: a time in the future (a phone clock that is behind or was set back) is no age, so such a last-known
fix is not used and the app's own counts as measured now.

A store list carries the place it was found for (`StoreList.place`). Once a newer position lies more
than 150 m plus its own inaccuracy from there (`leftPlace`), the list is no longer shown, not even
while the new one loads (`storesToShowProvider`), and `foundStoresProvider` looks again around that
position, without asking for another; one over a minute old only hides the list, and a new one is
taken. A list saved there comes first, so a move costs at most one paid search, and only when Stores
is on screen or the search box is used: until then nothing is looked up. Finding
stores (`foundStoresProvider`) is separate from ranking them (`nearbyMerchantsProvider`), so a new
country only ranks again: no second fix or search. Pulling to refresh Categories or Brands takes a
new fix too when nearby stores are on and there is a card, without holding the rates for it.

## Category labels

[`category_label_resolver.dart`](../lib/nearby/category_label_resolver.dart) and
[`google_place_type_map.dart`](../lib/nearby/google_place_type_map.dart) provide display
labels, with name heuristics as fallback. Reward classification also uses the catalog's
place-type/category registry and brand resolver; a display label alone is not an MCC
guarantee. EV charging is distinct from gas.

## Location & permissions

### Store-alert diagnostics

Profile → **Improve store alerts** → **Share alert reports** controls minimized, optional diagnostics, used
only to fix and improve store alerts. Setup asks new users (**Share alert reports** / **Not
now**); installations set up before that question default on with no prompt. While on, it
records and uploads automatically; switching it off stops new recording and uploads. The
explicit on/off choice travels in the wallet backup. Signing out clears pending content; an off
choice survives. Store alerts work with diagnostics on or off. When what a report holds
changes (disclosure version 2 added each check's rough timing), no one is asked again:
sharing that was on stays on under the new version, and an off choice stays off. Content
collected under the old version is discarded.

- **Collected:** alert timing, coarse location-quality buckets, motion-derived outcomes
  (including, as rough time ranges, how long before a check the phone last moved at vehicle
  speed and how soon after an alert it did, how long after an alert it stayed, whether an alert
  was withdrawn because the phone drove off, how the delayed sound of an alert posted quietly
  ended, how long it stayed in a store area that did not alert, and whether it moved toward a
  store between two checks; never a raw speed or distance),
  Android capability states (notifications, permissions, battery/background restrictions),
  app build, manufacturer category, Android version and optional fixed-choice feedback. Each
  visit in a report also carries how many whole minutes before the report was packaged it
  started. That orders visits within one report but is never a clock time.
- **Excluded:** coordinates, store/place names or IDs, routes, account/install/advertising IDs,
  cards/rewards, free text and raw logs.
- **Retention:** pending content stays on the device up to 48 hours. Sent reports expire 90
  days after server receipt; normal cleanup can take up to one more hour. Cloud-provider
  recovery history may retain deleted data separately and is never restored into normal service.
- **Transport:** uploads are authorized by App Check attestation, not identity; reports are
  not linked to the account. **Delete sent reports** works while sharing is off or signed
  out; bytes already transmitted cannot be unsent, and deletion is processed by the server.
- **Uploads:** one background run at a time. Each run packages everything waiting into as
  few reports as fit 128 KiB each (usually one) and sends them all in that run. After an
  update, checks the old version recorded go in a report of their own under that version. There is
  no daily limit on the phone; the server rate-limits per IP. Offline, server, attestation and "server too old" failures keep the report and retry with
  backoff until it expires; the 6-hour periodic run picks up anything left.
- **Send reports now** (shown while sharing is on) starts the upload at once instead of
  waiting for the 6-hour periodic run. It adds no feedback label. The row shows what is
  waiting, "Sending…" until the run really ends, then "All reports sent" or why it couldn't
  send (tap to retry). It is disabled while paused or when nothing is waiting.
- **Alert feedback:** while sharing is on, a store alert carries two buttons: **Wrong store**
  (**None of these** on a list), labelled `unwanted_wrong_place`, and **Just passing** (driving
  by, stopped in traffic), labelled `unwanted_passing`. Pressing one replaces the alert with a
  10 s **Undo** and labels that alert's report; the label is sent only after the 10 s, each in
  its own report with its own alert, and Undo brings the alert back silently. It never changes
  how alerts work (no mute, pick, cooldown or visit change). Missed alerts have no button.

#### Daily health check

Separately from alert reports, the app sends one health check a day: whether the phone is
still set up so that store alerts can work. It is **always on**: sent whether or not *Share
alert reports* is on, before setup's question, and signed out. Only the build's diagnostics
origin gates it. It holds the app build, Android version, manufacturer category, the on/off
state of notifications (app and alert channel), location access (while using / all the time,
precise / approximate), physical activity, alarms & reminders, battery saver, background
restriction and battery-optimization exemption, and whether store areas are currently
registered. It never holds location, store names or how many store areas there are, visits,
alerts or their timing, cards, account/installation/advertising IDs or anything typed. Its
only ID is random per check; it has no deletion capability, nothing is kept for it on the
phone but the time of the last acknowledged check, and the server expires it 90 days after
receipt.

The 6-hour periodic run sends it once 24 hours (wall clock) have passed since the last
acknowledged check, so a fresh install sends its first on its first periodic run; a failed
check waits for the next periodic run. Alerts and **Send reports now**
never trigger one. The app never shows it: it is in no count, status, "What's in a report"
or **Delete sent reports**. Native code: `DiagnosticsWorker.run` (after the shown upload
state is final), `DiagnosticsUploader.sendHealthCheck`, `DiagnosticsEnvironment.healthCheck`.

Wire format, limits and deletion semantics:
[`tool/diagnostics_protocol/v1/README.md`](../tool/diagnostics_protocol/v1/README.md) (frozen, still
accepted) and [`tool/diagnostics_protocol/v2/README.md`](../tool/diagnostics_protocol/v2/README.md)
(what the app sends now). General
Crashlytics crash reporting is separate and unchanged; arrival-specific Crashlytics beacons
were removed. Arrival text log files (`walkin.txt`, `walkin.log`, `arrival-diagnostics.log`)
are no longer written and there is no log-folder picker; old captures are left untouched.

[`location_service.dart`](../lib/nearby/location_service.dart) obtains an area-level
Geolocator fix (medium accuracy, ten-second timeout). Its registration-only timeout
fallback permits last-known positions up to 60 seconds old, otherwise retries with
high accuracy for thirty seconds. A registration also retries, once, a fix rougher than 100 m
(or without an accuracy) and keeps the sharper of the two; the Stores list takes the first.
This is **not** the arrival verifier's freshness policy.

While the Stores list waits for that fix it shows the saved stores around the last-known
position (`savedStoresProvider`, at most five minutes old) in place of the loading circle. That
only reads the cache; it never searches, so it costs no extra Places request. The new fix then
replaces the list, or its error card does. An area with no saved list still shows the circle.
**Where the phone is has one answer, `hereProvider`:** the newer of the app's own newest fix and Android's
last-known position. The country and the Stores list both follow it; asking for a location only gives it
something newer. Coming back to the app reads it again, and until it answers (milliseconds, 2 s at most) no list is
shown: the phone may be in another city by now. The page keeps its place, without a spinner. `LocationService` alone reads what Android leaves open: a time more than 5 s ahead of the
phone's clock can't be trusted (a fix just measured then counts as measured now), an accuracy of 0 is unknown.
When the search fails, or no new fix comes, the stores saved for here stay on screen, whatever their
age, with distances from here; after a pull a short message says they are not new. "Here" is the new
fix, or without one the last known position. If nothing is saved for here, another place's list never
stays: the error shows instead.
A failed search shows the error card with **Retry**, never "No nearby stores found". Retry closes the
circuit breaker first, as a pull does; coming back to the app searches again too. Nothing polls.

The setup flow explains and asks notifications, foreground location and background
location separately, then offers physical activity, exact alarms and unrestricted battery.
The battery switch says what to tap, then opens SwipeWise's battery page in Android Settings (the
app no longer requests the battery-optimization exemption directly); its state is read from
`PowerManager`. That page is an undocumented Settings action, so the app page and then the battery
optimization list are the fallbacks. The page with "Unrestricted" itself is private to Android.
Location permission is requested through Geolocator rather than competing plugins.

Battery Saver keeps the location from closed apps on some phones, a Pixel among them: then checks get no fix and no store
is noticed, unrestricted battery or not. The Store alerts card on Profile says alerts are paused while that lasts, and opens
Battery Saver's page (`batterySaverStopsLocation`, Android 9 and later). It sends no notification.

Google Play requires a prominent disclosure immediately before every location request, so
[`nearby_permission_gate.dart`](../lib/nearby/nearby_permission_gate.dart) is the only file that
asks Android for a permission, and it shows the disclosure first, every time: before "While
using the app", before "Allow all the time", and before Settings when Android won't ask again.
On setup's location screens the disclosure is the screen and **Agree** is the consent; everywhere
else (Stores tab, Profile) it is a dialog. **Not now** and Back ask nothing. Physical activity
and steps, which share one permission, are explained the same way. `test/nearby/permission_requests_test.dart` fails if another file
asks or skips it. The wording must match the hosted privacy policy and the Data safety form.
Denied/blocked grants lead to explicit UI/Settings paths. Empty wallets neither request
location nor register recommendation fences. Background paths never show permission dialogs.

Exact-alarm permission controls scheduling precision, not correctness. Inexact alarms and
WorkManager can run late, so without it no alert waits quietly (see **Has the phone arrived?**). Battery exemption does not prove timely location or AR delivery.
Activity subscriptions are reasserted on permission enablement and every successful
registration, and on boot, app resume and worker startup while alerts are on (a registered
boundary); they are removed on sign-out and when alerts are turned
off. A failed subscription gets one bounded five-second retry, not perpetual polling.
Vendor-specific battery management on certain devices (e.g. non-standard background process
termination) can delay or batch background broadcast delivery until the screen turns on.
Production App Check attestation similarly relies on Google Play Integrity via Play-signed
store distribution, while local development and automated qualification use isolated fixtures.

## Geofence registration

[`geofence_manager.dart`](../lib/nearby/geofence_manager.dart) reads location and cache,
searches if needed, ranks merchants and calls native `registerSet`.

- Merchants within 50 m share a stable place-ID-anchored cluster. Up to 50 closest clusters
  are registered. Each option retains its own position and mute flag.
- Merchant fences default to 100 m; big-box footprints add 80 m, or 25 m in a dense cluster.
  A mall's own pin adds its footprint only when no store shares its cluster.
  Big-box is physical: a big-box place type (department, warehouse, hypermarket, mall), or
  the main floor of a big-format brand (`GeofenceManager.bigBoxBrandIds`: Walmart, Target,
  Costco, Home Depot, Lowe's …; its fuel or pharmacy counter is not). A reward category is
  not: "department stores" also holds dollar stores and small chains. Supermarket,
  discount-store and home-improvement place types alone are not big-box (Google types
  chimney sweeps and contractors as home improvement, 2026-12-21). Resolution measures to the
  estimated footprint edge rather than blindly comparing pins. The cluster uses the shortest
  wait among its stores. Waits are fixed per kind (`SettingsRepository.defaultDwellSeconds`:
  10 s for every kind from 1.0.47; Department Stores/Wholesale take the Big-box entry); there
  is no user setting.
  An app update forces a full re-add, as a boot does: Play services may drop the fences on
  update, so an unchanged payload must not be skipped. Fences also pick up the current waits.
- A boundary tripwire is the searched coverage, clamped to 150 m–10 km, centred on the fix
  rounded to 4 decimals (~11 m); coverage is measured from that same centre and against the
  merchant cap. The minimum is for practical geofencing, **not a claim of 150 m search
  completeness**. Small coverage is not a reason to search again: leaving it is the boundary
  EXIT. Only a partial or failed search, or one around a rough fix, leaves recovery owed.
- **A rough fix** (over 100 m after its retry) does not move the fences unless it shows the phone
  left the stored boundary (distance minus accuracy past its radius). Otherwise the same area is
  registered again from its stored centre, normally from the cache: same fences, today's cards
  and mutes, and no gap after a reboot. With no stored boundary, or clearly elsewhere, it
  registers around the rough fix so the phone is never without fences. A search stays owed
  either way (from 1.0.54: on 2026-12-23 a 300 m fix moved the search and dropped a store's
  fence for five minutes).
- App/settings/sync changes, boundary exits, boot and periodic validation can register fences.
  Merchant fences use `INITIAL_TRIGGER_ENTER` so arrival verification starts when already
  inside a newly added fence; the boundary uses `INITIAL_TRIGGER_EXIT` so a user who left the
  area during the search re-registers at once. Fences are added with no responsiveness delay.
- Native registration is serialized across engines and awaits OS add results. Identical
  merchant geometry keeps OS merchant fences even if only the boundary changes; metadata
  no-ops preserve arrival attempts, and an unchanged set still applies advice and mute
  updates. New merchant fences get their metadata before the add, so an initial ENTER that
  beats the add callback still arms a dwell; dropped ids, kept-fence updates, the boundary and
  the signatures follow only after the OS accepted the set; a set without a boundary drops the
  stored one. A failed add that had removed the merchant fences also removes whatever half of
  the add succeeded and clears the metadata; with kept merchant fences it keeps their metadata
  and clears only the signatures and the boundary.
  `GEOFENCE_NOT_AVAILABLE` forces OS registration recovery.
- Disable/empty-wallet/logout paths invalidate in-flight work and cancel arrival advice.
  Sign-out clears all native account state at once, also behind a running registration; only the
  fence removal at Play services waits its turn, and without stored data those fences alert nobody.
  Account epochs reject older searches and callbacks finishing after those transitions; a
  registration re-checks the epoch before adding fences and when the add completes.

### Recovery deadlines

Pending recovery has a persisted generation, boot identity and monotonic deadline.
Repeated requests preserve the earliest deadline. An older registration can satisfy only its
own generation. The fallback alarm leaves work owed while an engine runs and re-arms until
success; it does not depend on an AR transition or a look. WorkManager `KEEP` coalesces workers
and only one engine runs at a time; a worker never asks WorkManager to retry: a failed or stopped
run stays owed to the fallback alarm. Late execution remains an OS limitation.

A partial or failed search, and a failed worker, retry after 5, then 15, then 60 minutes, and no
search runs sooner. Looks still register from the saved list meanwhile, which is free; settling on
foot waits, since the failed run tried this place's saved stores too. A healthy registration, a boundary EXIT, a look at car speed or leaving
a vehicle resets that backoff. A request made after the failure does not shorten it, one made while
the failed run was still going keeps its own time.

**Two kinds of run.** A run that may search costs money, so receivers ask for one at most every
5 min (`SearchLimit`; Dart reports whether it really searched, and gives the wait back when not).
A run on the **saved list** never searches, needs no network and is free; runs are only 60 s apart.
Where the saved stores don't cover the place it changes nothing: old fences, deadline and backoff stay.

| State ([`Arrival`](#has-the-phone-arrived)) when a boundary is left or the fallback alarm fires | Registers |
|---|---|
| On wheels | nothing yet: a **look** every 60 s |
| Paused | from the saved list, around the slow fix; a look decides about a search |
| Arrived | with a search; from the saved list within 5 min of the last one |

**Looks** ([`Looks.kt`](../android/app/src/main/kotlin/com/appsoflife/swipewise/Looks.kt)) run
whenever a boundary is left on wheels, whatever was searched before and whether or not activity
recognition works. Each is an exact alarm that reads the step counter and takes one fresh fix
(≤ 15 s, ≤ 50 m, newer than the last). The first look counts 60 s from when the EXIT fix was taken, so
one delivered late, of a car that has parked since, is looked at soon.

- The first look below 8 m/s registers the saved stores around it: a store is fenced while the car
  turns in (on 2026-12-26 a stop at a saved store had none, because the search waited for a stop).
- If they don't cover the place, the next look comes after 20 s and may search: the phone is still
  slow, was proven on foot, or has no fix any more (went indoors), and then around the slow fix.
- A look at car speed forgets the slow fix, so a red light that turned green buys nothing.
- They end when the stores are registered, after ten looks in a row without a car speed, or after
  two hours; the fallback alarm still owes the stores and starts them again until the phone has
  arrived. It never searches without that proof: it may fire at a red light.
- Under Battery Saver they are 2 min apart, unless battery use is unrestricted. Android then allows
  72 alarms an hour and holds each further one back until an hour after the 72nd last, so on a long
  drive about a minute each. A look a minute uses 60; the arrival at the end needs up to 9 (three
  checks, six ticks). Every 2 min uses 30.
- Activity recognition runs the same step earlier. It never stops the looks.

A boundary EXIT on foot whose own fix is over 100 m can't show the phone left. It asks for a
search in 60 s through the fallback alarm, without resetting the backoff; one already owed keeps
its deadline.

Each look's fix also feeds departure, motion and diagnostics like any other. The state belongs to
one boot and account and is cleared on sign-out. The cost: one fix a minute while driving away from
the registered area.

Partial empty results retain old fences and schedule recovery; complete empty results can
register an empty merchant set **with a current boundary**, avoiding a stranded tripwire.

## Dwell detection

[`DwellAlarms.kt`](../android/app/src/main/kotlin/com/appsoflife/swipewise/DwellAlarms.kt)
and `DwellCheckReceiver.kt` implement bounded ENTER→verification episodes:

1. ENTER arms the fence's dwell (10 s, dense or not). Android
   detection/delivery may be later than the physical arrival. A repeated ENTER preserves the
   token/deadline, including while a location request is in flight. A fresh ENTER location
   may seed a baseline observation.
2. A reliable EXIT (a fresh fix whose accuracy circle lies wholly outside the fence, newer than the entry
   evidence) cancels
   the pending episode; an uncertain EXIT only quarantines it, so the check needs fresh
   evidence before posting. Tokens, phase, account epoch, metadata
   revision, boot count and in-flight process ownership guard late callbacks and retries.
   Each alarm carries the index of the check it was armed for (first, recheck, second recheck or
   look), so a replayed earlier alarm never runs a later check. An overdue episode is discarded. The
   deadline covers every recheck the fence may arm plus 120 s for late alarms, and is never
   shorter than before 1.0.47. The looks of an arrival on its way (point 4) don't extend it: none
   is armed that would not fit.
3. Every check makes one location acquisition with an eight-second budget
   (`FreshLocationAcquisition`): a high-accuracy current-location request (2.5 s) that may
   return a cached fix up to the check's maximum age, then live high-accuracy updates (1 s,
   no cached age) for the rest of the budget. On sparse fences the first check and rechecks
   with no motion allow 120 s (an activity reading alone no longer shortens it); dense
   checks, next-door checks, motion rechecks and checks after an uncertain EXIT allow 15 s.
   The first fix
   within that age, at most 50 m accuracy and newer than the attempt's floor (any uncertain
   EXIT; checks other than next door, rechecks included: its ENTER receipt; a dense arrival's
   last look: 25 s after its first sample, see **Dense timing**; a next-door
   confirmation: 10 s after the sample that named its store, and on its recheck, after its own
   first fix) ends the acquisition; the policy still
   judges it by its own time (see **Fix age** below). There is no second acquisition: a fix
   that predates ENTER only makes the live updates continue, so a precise alert arrives within
   the wait plus one budget. Acquisitions with the same maximum age share one in-flight SDK
   request; cancelling one consumer cannot cancel another, and the shared fix never counts as
   two timed samples. A consumer joining within the request's first eight seconds keeps its
   own full eight-second deadline. When a check's alarm fires, every other check that is due
   joins it (`CheckBatch`), so stores entered together share one look instead of queueing eight
   seconds each. A next-door confirmation is armed once, after the last of them has decided.
4. [`ArrivalPolicy.kt`](../android/app/src/main/kotlin/com/appsoflife/swipewise/ArrivalPolicy.kt),
   sparse (not dense) stores, policy 12 "suburb fast" (owner, 2026-12-21):
   the alert must be on the phone before the person pays. A fix in reach at most 2 m/s is the
   stop: activity readings (IN_VEHICLE, WALKING), displacement between samples and the old
   post-drive rule no longer veto it. Faster than 2 m/s, or a fix older than motion seen after
   it, earns one recheck 10 s later, which accepts up to 3 m/s (a slow walk, a cart, a
   drive-through queue) anywhere in reach. So a park-and-walk alert lands about 20 s after ENTER.
   **On its way:** still moving at the recheck is "not there yet", not "not coming". Android sends no
   second ENTER while the phone stays in the area, so ending there missed every car that stopped
   later (a drive-through, 2026-12-27). While the phone has not arrived (see **Has the phone
   arrived?**), the attempt looks again every 10 s, at most 8 times and only within the deadline it
   already had, 160 s after ENTER. A look needs a fix at most 15 s old and newer than the last
   look's. One that finds no usable fix, or a stop at no store (the entrance of the lot), is not an
   ending; a slow fix at a store alerts, and a reliable EXIT, a fix out of reach, the last look,
   sign-out, a reboot or a replaced fence ends it. An uncertain EXIT does not. A phone on foot at the
   recheck gets no looks, so a walk past shops ends as before; walking in from the car during them
   does not stop them. A car driving past usually leaves the area within a look or two.
   The accepted cost: stopped 10 s within reach of a store
   (a red light, creeping traffic) alerts, quietly after a drive; driving off withdraws it (see **Has the phone arrived?**).
   Next door (from 1.0.48) the same, except the fix must be at most 15 s old and every check,
   recheck included, needs at most 2 m/s; **Visit identity** pairs it with the sample that
   named the store. A park-and-walk into the store next door was rejected on 2026-12-21 by the
   old post-drive and displacement rules. Motion at a sparse store is not evidence of absence:
   a rejection for it, on foot or after the last look, ends the attempt and changes nothing else.
   A fresh walking transition matters only in dense areas: a walk that began at or after the
   pair's first sample holds the alert back; a stable pair of samples after an older walk still
   posts.
5. Missing, timed-out, stale or repeatedly coarse fixes can produce **uncertain fence advice**
   when not on wheels, or when slow support was sampled after the last movement. This deliberately restores the old fallback rather than
   silently dropping the arrival. Support of at most 50 m names the advice the way a precise fix
   would (item 6), on the fence that owns the nearest store; rougher support lists its fence's
   stores. The advice uses current registered options and says
   "You may be near…" / "Nearby card advice"; it does not use stale coordinates or establish
   a confirmed merchant identity. Permission failure, invalid/future fixes, missing geometry,
   invalidated attempts and empty precise resolution still fail closed. Sharp, independently
   timed observations remain useful for next-door confirmation and superseding old driving
   evidence, but are not a universal precondition for an ordinary alert. Dense fences never
   use uncertain advice; a look there without a usable fix is not evidence of absence, and the
   next one still runs, up to three looks in all. Uncertain
   ("location uncertain") alerts require a credible arrival location within **75 m**
   accuracy (at most 60 s old when the ENTER or a check received it); precise alerts and all
   other paths still need 50 m.
6. Precise resolution considers all registered eligible merchants, preserving muted candidates so a
   muted shop cannot be replaced by an unmuted neighbour. The nearest non-plaza footprint
   must be within 60 m, and no option past 60 m is listed; the fix's accuracy adds no reach
   (owner, 2026-12-24: of five alerts for stores past 60 m, none was known right). Only support
   rougher than 50 m, too rough to measure 60 m, still adds it. Listed are the options within the fix's accuracy (clamped to 12–25 m)
   of the nearest, and for a fix of at most 50 m every one within 1.6 times its accuracy of the fix itself: the
   circle the phone is in 95 times out of 100 (`StoreResolver.offeredWithinM`; on a city trip the restaurant was 15 m from a 13 m fix
   and not listed). The closest stays first. The list is
   capped at eight (the notification names a few and counts the rest; the sheet lists them all,
   then "Not listed? See all nearby stores", which opens Advisor's Stores list). Independent businesses keep their identities even when card advice
   matches. Only a counter with the same brand, card, rate and currency can fold into a
   matching main store; unrelated restaurants or standalone stores do not disappear.
   Remembered picks reorder ambiguity, not proof of presence.

### Fix age

Age is measured from the fix's own timestamp to the decision. Every precise path also needs
accuracy ≤ 50 m, a position within fence radius + accuracy + 50 m (next-door: at least
250 m + accuracy), and a store resolved within 60 m (legacy options without
coordinates excepted).

| Check | Fix accepted for a **precise** alert | Older fix |
|---|---|---|
| Sparse first check (one 8 s acquisition: a cached fix ≤ 120 s old within 2.5 s, else live high-accuracy updates) | Newer than the ENTER receipt (and any uncertain EXIT) and ≤ 120 s, evaluated as if fresh | A fix not newer than ENTER is never used for a precise alert, whatever its age. A coarse (> 50 m) fix, or no usable fix and no valid support, gets one recheck; with no usable fix but valid support, uncertain advice at once (unless driving or motion came after the support) |
| Sparse next-door check | ≤ 15 s, 10 s after the sample that named the store | No alert (a confirmation rechecks once) |
| Sparse recheck, no motion | Newer than the ENTER receipt and ≤ 120 s | Uncertain advice if eligible |
| Sparse recheck after motion | ≤ 15 s and newer than the ENTER receipt | Uncertain advice only with support newer than the motion; else the next look while on its way |
| Sparse look on its way | ≤ 15 s and newer than the last look's fix and any movement | As above |
| Any check after an uncertain EXIT | ≤ 15 s and newer than that EXIT (a dense pair's second sample: ≤ 120 s) | The next recheck if one is left, never uncertain advice |
| Dense arrival, each look | ≤ 15 s and newer than the ENTER receipt | ≤ 120 s only as the second sample of its pair; otherwise the next look, or no alert after the third. Never uncertain advice |
| Dense next-door check | ≤ 15 s, 10 s after the sample that named the store | One recheck, then no alert |

**Dense timing** (policy 15). A dense arrival looks 10, 20 and 35 s after ENTER; the 60 s wait and 30 s recheck before it mostly never finished on phones that deliver
alarms late. It needs proof of a stop, one of:

- **Two samples** 25–150 s apart, both at most 25 m accurate, at most 20 m and 0.67 m/s apart, the
  second at most 0.5 m/s if it has a speed, the first after the latest motion. Someone walking
  covers 30–40 m in 25 s. The first is the oldest sharp sample the phone has not moved from
  (often the ENTER fix); a fix that shows it moved takes its place, one too rough to compare or
  no fix at all does not.
- **STILL** (valid until Android reports another activity, and from no earlier than 30 s before the
  ENTER fix) with a fix at most 0.5 m/s if it has a speed, sampled at least 25 s after the ENTER
  and its fix.

Walking that began after the first sample, driving, or a fix over 2 m/s holds it back. The third
look waits for a fix 25 s newer than the first sample when its 8 s can reach that, so the second
look's cached fix cannot answer it. A look that times out may use the newest fix it did get, up to
120 s old, as the second sample only: indoors that is often all a phone returns. So a dense alert
usually arrives 35–50 s after ENTER. Accepted costs: standing 25 s beside shops (a long crossing, a
bus stop) can alert once; walking straight in without one sharp fix 25 s after the first stays
silent; a third look that runs late can alert someone who stood there and has just left.
`TimingCouplingTest` pins these numbers.

**Coming back** (policy 19). Those checks are over 35–43 s after the ENTER. Someone who walks in and looks for a
table is still walking then, or has no fix indoors yet, and Android sends no second ENTER while they sit there: in
one city trip, 62 stays of over 3 min got no alert (January 2027). So when they end without an answer (no usable fix, or a
stop not proven; not when outside, at no store, muted, held by a visit or on wheels), `Looks` remembers the area and
runs the same checks again 2 and 5 min after its ENTER, or as soon as activity recognition says still. They are
an ordinary dense attempt: same proof, same visit rules, one alert at most. Only STILL counts from the real ENTER,
every fix must be newer than the return. Of several areas only the newest is come back to, and entering another
one starts the wait again, so someone walking on gets none. The phone must have arrived (**Has the
phone arrived?**): a car at a red light is no customer. The second return is set before the first one runs, so a check lost with its alarm or process
costs only itself. It ends with a proven stop, a sure EXIT, a return that finds no store there, wheels, a replaced
area, sign-out, a reboot, or after the second return. Cost: at most eight more alarms per stay (Battery Saver allows 72 an hour).

An **ordinary store** is come back to as well, 60 and 150 s after its ENTER, when its check showed a stop but no store there:
someone who parked at the far end of the lot or waited at the corner is still on the way in, and in made-up trips half of the
visits on foot never got that store's alert. The way a dense area is checked is used here too (two samples, fresh fixes, never uncertain
advice): passing the store a minute later is no arrival. Unlike in a dense area, a first return that finds no store
leaves the second. An ordinary store's own check is quicker than a return, so a new ENTER or a next-door check takes a running return's place
(`DwellAlarms.makeWay`). `SecondLookTripTest` has the trips.

**Uncertain** ("location uncertain") advice is used only without a usable fix (none, timed
out, stale as above, or coarse on the recheck). It is never used on dense fences or on
next-door checks. Being on wheels, a motion recheck or recent motion refuse it only when the
support is not newer than the last movement (the newest fresh fix faster than 2 m/s, or the
attempt's own): parking, walking in and losing the sky keeps the alert (policy 12). It needs
support: a fix at most 60 s
old when an ENTER delivered it, or when a check's own acquisition saw it (even one sampled
before ENTER, so a late ENTER can still be supported), accuracy ≤ 75 m, at most 2 m/s,
compatible with the fence, and at most 120 s old when the advice is posted. A check's fix
replaces support only when it is newer, and a newer precise fix outside the fence or moving
still rejects first. A check's fix too poor to decide on still refuses the advice when it is farther from the
support's nearest store than the support was, by more than either fix can be off (`ArrivalEvidence.movedAway`):
the phone is leaving. Such a fix replaces the support only when it can be at another store, which is an arrival there. No
fix, or one that jumps less, is not leaving. A sparse first check that only lacks support or shows leaving (also when driving or
motion is the stated refusal) rechecks once; a recheck that cannot refresh the support ends
the attempt without an alert, unless it was refused for movement and the phone is still on its way.
Then, and at every look after it, the attempt looks on (point 4). Support newer than every movement clears the attempt's motion
state before posting, as a verified fix does.
A refusal for driving reports `rejected_motion` / `ar_driving`; one for a motion recheck
or recent motion reports `rejected_motion` / `recent_motion`, with or without support.

Temporary baseline records are removed on completion/invalidation and pruned on lifecycle
access after expiry; removed fences or changed geometry/dwell purge associated attempts.
Advice-only changes preserve the countdown and posting reads the latest advice/mute flags. Only current
inferred visit state is retained, not a production chronological visit log.

### Visit identity and suppression

One stay should produce one alert, and a stop at another store its own. After an alert, every
check asks one question of its own measured position (policy 14): is the phone still **at** the
stores that alert named, **near** them, or **away**? Only a reading changes the answer. A check
that got no usable fix leaves the visit exactly as it was: on 2026-12-23 a store named once and
never confirmed held a whole plaza for two hours.

[`VisitLock.kt`](../android/app/src/main/kotlin/com/appsoflife/swipewise/VisitLock.kt) owns the
one persisted visit: the anchor (where the phone was measured, never a fence centre), its
accuracy, the named stores with their own positions, when it was last seen and posted, and up to
three recent readings of other stores. `VisitLock.decide` is the whole rule.

- **At**: the fix names one of the alert's stores, or the same brand.
- **Away**: the fix is past every named store's footprint + 60 m + its accuracy, **and** past the
  anchor by 25 m + 1.5 times both accuracies. The first keeps the far end of a big store from
  counting; the second keeps indoor drift from it. 250 m from the anchor is always away.
- **Near**: anything else.

| The fix is | Verified | Verified, dense | Uncertain, ≤ 50 m | Uncertain, 50–75 m |
|---|---|---|---|---|
| no visit, departed, or its store unseen for 2 h 20 min | alert | alert | alert | alert |
| not newer than the anchor | hold | hold | hold | hold |
| 250 m from the anchor | alert | alert | alert | alert |
| at | hold, seen again | hold, seen again | hold | hold |
| away, at most 1 m/s, 5 min after the alert | alert | pair | alert | hold |
| anything else | pair | pair | hold | hold |

*Seen again* restarts the 2 h 20 min and clears the other readings; the anchor moves only to a fix
at least as sharp. The 5 min (owner, 2026-12-24) absorb the burst while parking and walking in. A
verified fix that contradicts an *uncertain* alert does not wait, and may count as away without
the second condition when it is at least as sharp: a guess must be easy to correct.

*Pair* means a second reading 10–150 s after one that named the new fix's nearest store, both at
most 25 m accurate. Dense: within 20 m of each other and no motion since the first. Elsewhere the
second must be at most 1 m/s (a walk past is 1.2–1.6 m/s); distance and earlier motion do not
matter, since the first is often from the parking lot. A first reading arms one confirmation on
the new store's fence; a confirmation that does not pair looks once more, and never arms another.
Accepted cost: dawdling past a neighbour can pass, and a stop within about 70 m of the last alert
needs both readings, so a short one may stay silent.

**Departure.** Every fix the app receives is checked: fence ENTER and EXIT locations, the boundary
EXIT, and every check's fix, used or not. A fix up to 120 s old, sampled after the anchor (and for
an uncertain alert after its post), ends the visit and withdraws its alert when it is outside
250 m plus its accuracy (at most 100 m) or at car speed (at least 8 m/s, at most 25 m accuracy).
A quiet alert (below) also goes at 4 m/s once the fix is reliably outside its store area: slow traffic
pulling away, but not a lap of the parking lot.
When it was sampled decides what it shows, not when Android delivered it: on 2026-12-23 sharp
car-speed fixes came 18–51 s late. A raw fence EXIT is not a departure; it is often drift.

**Correcting the visible alert.** For 5 min after an alert that named several stores, a later verified
check that is still *at* them and names no other store updates the visible notification in place,
silently. Stores are only dropped while the one the alert named first still leads; when another
comes first, the rest stay listed behind it. A usual store in front is never moved. It stays the same
alert (stores, lifetime, displayed time, feedback, counts), and an opened, dismissed or marked one is
left alone. One still waiting for its buzz stays quiet.

Sample times and readings are dropped after a reboot, and the visit itself at an account change.
A visit saved by 1.0.53 or older reads back with its stores, their positions from the live fences
and its fix when it had one, so an update in the middle of a stay does not alert twice. Migration
clears old frequency-based resident bans while preserving explicit mutes and remembered picks.
Frequent legitimate visits are **not** evidence of residency.

### Has the phone arrived?

[`Arrival.kt`](../android/app/src/main/kotlin/com/appsoflife/swipewise/Arrival.kt) (since policy 17) answers
one question for registering, alerting, buzzing and withdrawing: **since the phone last moved on
wheels, what is the newest evidence?** The checks above decide *which store*; this decides *whether
the phone has arrived*.

| State | Evidence | Alert at an ordinary store |
|---|---|---|
| On wheels | a fix of at least 4 m/s and at most 25 m accuracy, or a newer "in vehicle" | withdrawn at 8 m/s |
| Paused | slower since, and nothing proves an arrival | waits quietly |
| Arrived | any one proof | buzzes |

A proof is any one of these; none is required:

1. **On foot**: at least 10 steps since the last wheels, or "walking" or "left the vehicle" newer than them.
2. **Stayed**: still there 60 s after the quiet alert, or 40 s when the car *rolled in* (fixes of
   1–8 m/s over at least 15 s, as in a parking lot; braking for a light takes 5–10 s). Moving on
   wheels again starts the stay again.
3. **No wheels** in the last 15 min: the person came on foot.

Everything counts by its own event time, however late it came. A sensor that is dead, missing or
not allowed adds nothing: silence is never read as "still", "not driving" or "no steps". Where steps
can't be read, wheels expire after 2 min and every stay is 40 s, because the early proof can't come.
Steps are counted from the last wheels when no step was taken since, otherwise from the reading of
the look that saw them (at most 10 s before its fix) or the first reading after them; an older count
never proves walking. Fence ENTER, EXIT and boundary events read the steps as well, last, so the walk
in counts from there; when such a reading fails, that says nothing about whether steps can be read. The evidence belongs to one
boot and account, is on the phone only and holds times, never a place.

**The quiet alert.** A verified alert at an ordinary (not dense) store area that finds the phone on
wheels or paused goes to its own notification channel of minimum importance: in the shade only,
without a sound, status bar icon, lock screen or watch. Every other alert buzzes at once, and so does
this one when Android refuses exact alarms or the person turned that channel off. Red lights and
drive-throughs look the same for the first 40–60 s, so it waits instead of guessing.

`Looks` then ticks every 10 s. Each tick reads the steps; every second one, and always the deciding
one, takes a fresh fix (at most 3 s old; no fix is no reason to stay quiet). On a proof the same alert
is posted again with its sound: same stores, displayed time, lifetime, cooldown and feedback, and one
alert in the counts. A stay outside the store's area is no proof while the last look says so. The limits are elapsed time, so late
alarms do not add up, and every ENTER, check and activity event also buzzes an overdue one. Ticks end
after 5 min, but for one when the alert expires that settles its report. It does not buzz when the alert was opened, dismissed, marked, replaced or expired, or
its first store was muted; other muted stores are left out. The visit records that a buzz is owed and
clears it before posting, so it buzzes at most once; a reboot, signing out or turning alerts off
drops it.

Accepted costs: someone who stays in the car hears the alert 40–60 s after it appears; a red light
longer than 60 s, or 40 s in rolling traffic, buzzes. Of 46 logged alerts replayed without any steps
or activity, all 13 real stops buzz and 6 of 33 drive-offs do (`ArrivalTest`).

## Recommendation

Payloads use the same brand/category/catch-all ranker as the Advisor: brand-specific advice
wins when matched, otherwise category advice, otherwise catch-all. Foreign-location ranking
includes FX-fee effects. Points and miles display `x points`/`x miles`, not cash-back `%`.
When the top card's fee takes more than it earns (`costAfterFees`), the alert says it "costs least
here, about 1.5% after fees" instead of naming its rate (`best_cost` in the payload, absent otherwise).
If another linked card is known to charge no foreign fee there, it is named instead, with no rate and a
`best_cost` of 0: "X has no foreign fee here". A card whose reward has no known value is named without a rate.
Where no linked card the store takes earns rewards, no card is named: the alert gives the reason instead
("Costco takes Visa only", `no_card_reason`), and so do the Stores list, search and the store picker.
A bank offer adds a second line, "Offer: 10% back, up to $5, on Freedom Flex ••1234", or "on the same card" when
the advised card has it (`offer`, `offer_ends_at`). It needs a sure match with the store (`OfferIndex`), terms that say
it works in person, no subscription, a card the store takes, and a place known to be in the US. Native leaves it out
once it has ended, and wherever the store itself is uncertain (approximate alerts and "one of these" lists). A finished
sync, "Mark as used" or a disconnect registers the stores again. That can fail, so the app also sends the offers that
may still be named (`AlertOffers`), and native checks the offer's key when it posts.
Geography/place type does not guarantee how the merchant ultimately codes a transaction.

## Notifications

There is a six-hour per-merchant cooldown; boundary exits do **not** clear all cooldowns.
A store may alert again 30 min after its alert (`CooldownStore`) once the phone was measured
leaving it: by a departure, or by a new alert's fix past the anchor's own margin (see **Visit
identity**). A revisit 2 h later stayed silent on 2026-12-21. Another store alerting is not
enough, so two stores in one building don't trade alerts. A departure within 3 min of the alert
was a drive-by and clears its stores' cooldowns at once.
The retired per-category cooldown table is unwritten. Visit identity handles overlapping
fences and continuing stays.

`NotificationHelper` submits one current arrival notification. New advice replaces earlier
arrival advice without touching bank-link progress/payment reminders. Its lifetime is
**30 minutes from the verification sample**, shortened by confirmed departure or disable.
Expired work cannot acquire a new lifetime through a retry. The advice remains available
manually in the app if an alert expires before a long checkout.

The channel stays HIGH, but watch forwarding, DND, sound/vibration settings and the OS
assistant control presentation. The app does not create a replacement channel to bypass
those choices. `posted` means **submitted to Android**, not heard, seen or delivered at
that exact time. Single-store wording says "near", not a guarantee of entering a building.
Taps carry the options JSON into the ranking/disambiguation sheet.

## Muted stores

The Nearby row bell and Profile's alert/mute controls write the device-level
`muted_merchants` table. Muted places remain in search, fence options and resolution;
if the nearest resolved option is muted, the alert is suppressed rather than naming a
neighbour. Remaining muted alternatives are removed before presentation. A mute, unmute or
pick is committed to the database, then native `updateOption` rewrites that store's option in
every registered fence at once: no search, location fix or re-registration. A registration
whose payload was read before the change keeps it (native compares the option revision it
read). Picks live separately in `store_picks` (newest 500 retained).

## Diagnostics and verification

`SW.walkin` (debug builds only: its lines name stores and Place IDs) logs decisions,
exact/inexact scheduling, request failure kind/status, fix/activity ages, attempts and notification channel/submission state. Each fence ENTER
logs, and its diagnostics `enter` event carries, how late Android delivered it
(`enterLagBucket`: receipt minus the triggering location's time, as a bucket from
`s0_15` to `over120`, or `unknown`) and the speed that location reported (`entrySpeedBucket`).
Since arrival policy 8 (1.0.39, diagnostics only) acquisition results also bucket their fix's time
after the ENTER (`fixPostEnterBucket`), approximate fallbacks the speed and time of the support they
used, attempts say where their dense/sparse context came from (`contextSource`), and unaccepted
fixes carry `displacementBucket`. Since policy 16 an alert posted quietly first carries how its
buzz ended (`buzz`: `buzzed`, `buzzed_late`, `withdrawn`, `not_buzzed`, or `pending` when it never came;
the v2 README defines them). `not_buzzed` covers every reason there was nothing left to buzz, which
are deliberately not told apart. `buzz` is written as `pending` with the quiet post, and only
the first ending replaces it. Since policy 18 an ordinary store's alert also carries what showed the
arrival (`arrivalProof`: `no_wheels`, `on_foot` or `stayed`), whether steps could be read
(`stepsReadable`), whether activity recognition missed the drive before it (`activitySilent`), and, when it
buzzed, whether the car had rolled in (`rolledIn`); each is left out when not known. Since policy 19 a return to a
place says which one it is (`returnRound`, 1 or 2), and capabilities say what Battery Saver does to the location
(`locationPowerSave`). Reports are built every 6 h or on **Send now**, so one could fall
between the two: an attempt still `pending` is held back until its alert's 30 min are over, and goes
with the next run. Activity events
count by their own time, and an old one delivered again does nothing. The recogniser's clock can run ahead of the phone's (2.4 s on a
Pixel 11 Pro, January 2027): a delivery up to 5 s ahead is moved back to its receipt as a whole, so its
order and gaps stay; anything further ahead is dropped and logged. A saved old STILL is not
an all-clear. Silence alone does not prove a transition subscription failed.

Release builds write no text log files. Debug builds also append the `SW.walkin` lines to
`no_backup/walkin-debug.log` (512 KiB, one rotated copy, no coordinates, deleted on sign-out)
so a field miss can be explained later; logcat alone keeps about a minute. Every arrival decision logs
its state, proof and the age of its evidence (`arrival at=…`). For now debug builds also log each step
reading (`steps at=check`, `buzz`, `probe`, `enter`, `exit`, `boundary`): whether the counter answered, how fast, and the steps since the last wheels. For
development, `adb shell dumpsys activity com.appsoflife.swipewise/.MainActivity
--arrival-diagnostics` prints a sanitized view of the on-device diagnostic store, which is
empty while diagnostics are off. `OUTCOME_POSTED*` means submitted to Android, not proof
of sound or display. Never commit phone dumps or tokens as fixtures.

Run `./.claude/quality-check.sh`, native `./gradlew :app:testDebugUnitTest` from `android`,
and the clean release/credential gates. CI runs Flutter, native/Robolectric and Python
tool tests. Sequence tests cover rejected arrivals, callback invalidation, next-door
confirmation, legacy suppression, dense discovery, cache migration and recovery races.
They do not establish real-device AR delivery, battery cost or audibility.

## Notes

- Horizontal accuracy cannot identify building floor or purchase intent. A stopped subway
  passenger can resemble a customer. Strict verification intentionally misses some indoor
  visits; it cannot promise zero false positives or instant advice for every short stop.
- The exact cause of the October activity silence and the historical production office
  notification's generation/presentation time remain unresolved. Neither blocks these fixes.
- App Check is activated in foreground and headless isolates. The SDK owns token storage/
  refresh; the app shares only an in-flight request and warms it without blocking startup.
  There is no additional app token cache or fallback to an embedded production Places key.
- Keep catalog-enforcement rollout separate: old clients must send tokens before catalog
  enforcement changes. That sequencing belongs to the backend, not this arrival batch.
