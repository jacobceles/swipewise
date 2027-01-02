# Diagnostics v2 report

v2 is a second **report** format. v1 (`../v1/`) stays frozen and the server keeps
accepting it. Everything v1 specifies that is not listed here also holds for v2:
envelope, deletion capability, canonical hash, deletion request, ACK and error
shapes (still `schemaVersion: 1`), the forbidden-content list, and the
`healthObservation` bridge. All fixtures are synthetic.

## What changes

| | v1 | v2 |
|---|---|---|
| `schemaVersion` | `1` | `2` |
| Route | `POST /diagnostics/v1/reports` | same route; the server picks the schema by `schemaVersion` |
| Body cap (actual bytes) | 65,536 | 131,072 (128 KiB) |
| Attempts per report | 0–32 | 0–1,000 |
| Attempt field `startedOffsetSeconds` | none | required |
| Event field `enterLagBucket` | none | optional (see below) |
| Report kinds | alert reports | alert reports, plus the daily health check (`"kind": "health"`, see below) |

The 128 KiB cap keeps a report's server CPU low: parsing, validating and
hashing a 128 KiB report took about 2.7 ms on a laptop, against the Workers free
plan's 10 ms per request; about 1 MiB took 22 ms. The 1,000-attempt schema limit
is never the binding one: 128 KiB holds at most about 230 attempts.

`schema.json` defines only `request` (exactly one of `reportRequest`, the
alert report, or `healthCheckRequest`) and the definitions they use. `oneOf` is
the only keyword v2 adds to v1's vocabulary. The semantic checks on alert
reports are the same as in v1: unique attempt IDs, attempt coverage, drops
imply `incomplete`, contiguous `seq`, nondecreasing `elapsedMs`, and no
dangling feedback reference. A health check has no cross-field rules.

## One report per send

The app puts everything pending into one report, and starts another report only
when one would be over 128 KiB, or after an app update (below). All of them go
out in the same upload run, so it is still one tap. The app keeps at most 128 attempts on the phone. A typical
attempt is 1–2 KB, so a full phone is usually one or two reports. The worst case
is about 11 KB per attempt (20 events, each with a capability snapshot), which
makes up to 12 reports.

A report's `appBuild` and `arrivalPolicyVersion` are the ones that recorded its
attempts, not the ones that sent it (from 1.0.50, build 64). Attempts still
waiting when the app updates go in a report of their own under the old version,
with `unknown` health and no counters: those describe the running app and go
with its own attempts. Attempts already waiting when build 64 is installed don't
say what recorded them, so they are sent as build 63: a report from build 63 or
earlier means "that build or an older one".

`unsupported_version` is retryable for v2, unlike v1: the app keeps the report
and retries until it expires locally, in case the app ships before the server.
A server over its storage budget answers retryable `unavailable` (503).
A one-shot "Report a problem" report sent while sharing is off has no attempts.

## `startedOffsetSeconds` and privacy

`startedOffsetSeconds` is the time from the start of the attempt to the moment
the report was captured, rounded down to a whole minute:
`floor((capture − attemptStart) / 60 s) × 60`, from 0 to 172,800 (the 48-hour
limit on how long attempts stay on the phone). With it you can put the visits in
one report in order and see the gaps between them, for example a duplicate
alert two minutes after the first, or a missed alert just after a re-entry.
v1 had no way to show this.

What it reveals:

- The capture time is not sent and there is no absolute timestamp. But the
  server stores when it received the report (`received_at`, needed for the
  90-day expiry). Capture usually comes minutes to hours before receipt
  (periodic upload, offline phone). So receipt time minus the offset is a rough
  local time for each attempt, accurate to within that upload delay.
- That gives one report's time-of-day pattern of store-alert attempts. It has
  no place, merchant, coordinate, account or stable ID. Report and attempt IDs
  are random for each report, so two reports cannot be linked to each other.
- Rounding to the minute removes the sub-minute detail that would make one
  attempt easier to match to a single outside event. It does not make matching
  impossible. Someone with an outside timeline of the same person, such as card
  transactions, could still try to line the two up.

v1's README rules out any time reference across attempts. v2 adds this one on
purpose, and the owner approved it with a disclosure update: the app sends
`disclosureVersion` 2. "What's in a report" lists "Rough timing of each alert
check (minutes, not dates)", and the privacy policy covers it. No one is
asked again: sharing that was on is confirmed under version 2 at the next app
start, and an off choice stays off. Pending content collected under version 1
is discarded.
The server checks only the 1–65,535 range, so version 2 needs no server change.

## `enterLagBucket` and privacy

An `enter` event may carry `enterLagBucket`: how late Android delivered the
fence ENTER, measured on the phone's monotonic clock as the ENTER's receipt
minus the time of the location that triggered it. Only the bucket is sent:
`s0_15`, `s15_30`, `s30_60`, `s60_120`, `over120` (seconds; each upper bound
inclusive), or `unknown` when there was no usable triggering location.

It is a duration bucket, not a time: neither the receipt nor the location's
timestamp is sent, and it carries no coordinate. It says nothing about when
the visit happened beyond what `startedOffsetSeconds` already says. It is the
same kind of value as `fixAgeBucket` (how old a location was, as a range), so
`disclosureVersion` stays 2.

The field is optional. Apps before 1.0.30 omit it, and the server must accept
reports with and without it. The server deploys first.

## Arrival policy 3 details and privacy

Reports with `arrivalPolicyVersion` 3 (1.0.33) may carry the fields below.
All are optional and closed enums (one boolean), so reports from older builds
stay valid; the server deploys first. Each value is a coarse bucket or a fixed
rule name: never a distance, count, radius, time, coordinate, store, place or
ID. The fixture `valid-report-details.json` uses every one.

On a `decision` event:

- `motionRejectReason`, on a decision whose outcome is `rejected_motion` or a
  motion recheck (`recheck_scheduled`): the rule that held the alert back.
  `speed` (the fix reported more than 2 m/s), `displacement` (two fixes implied
  more than 2 m/s), `ar_driving` (activity recognition says in a vehicle),
  `ar_walking` (a walking transition during a dense check), `recent_motion`
  (motion was seen earlier in the visit and no stop was proven after it),
  `stability_failed` (a dense check with no motion signal but no stop proof),
  `post_drive_unconfirmed` (the one recheck owed to motion did not find the
  user stopped near the first check).
- `stopProof`, when the arrival policy verified the stop (also when a later
  step, such as a mute or the visit lock, then suppressed the alert):
  `still_only` (a fresh fix plus activity STILL), `two_sample` (two fixes
  10–150 s apart, within 20 m of each other), `post_drive_recheck` (the motion recheck
  found the user stopped), `live_dwell` (the fence dwell survived and a usable
  fix was inside it).
- `candidateCount` (`one`, `two_to_four`, and from policy 11 `five_to_eight`) and
  `candidatesTruncated` (more stores qualified than the list holds, four before
  policy 11 and eight from it, and the list was cut), when stores were resolved
  for an alert.
- `nearestStoreBucket`, when the check had a location fix: how far that fix was
  from the edge of the nearest registered store (`m0_15`, `m15_35`, `m35_60`,
  `over60` metres; each upper bound inclusive; beyond 60 m plus the fix's
  accuracy the app names no store).

On the alert report's `health` (never on the daily health check), the last
store-area registration the app observed:

- `registrationTrigger`: `boundary` (left the covered area), `ar_settle`
  (settled after a drive), `vehicle_exit` (left a vehicle), `fallback` (the
  retry alarm), `periodic` (the 12-hour check), `app` (the app itself), `boot`,
  `update` (app update), `os_recovery` (Android dropped the store areas).
- `registrationOutcome`: `ok_cache`, `ok_search`, `partial` (a partial search
  or an older cached area), `deferred_driving`, `failed_location`,
  `failed_places`, `failed_gms` (Play services unavailable), `failed_other`.
- `coverageBucket`: how far the registered area reaches from the user
  (`m0_75`, `m75_150`, `m150_300`, `over300` metres; upper bound inclusive).
- `registrationFix`: how the registration got its location: `fresh`,
  `last_known_under_60s` (a recent last-known location after a timeout),
  `retry` (a second, longer request), `failed`.

They describe how well the location and the alert rules worked, the same kind
of data as `fixAccuracyBucket` and the outcomes, so `disclosureVersion` stays 2.

`verificationMode` keeps its wire names. Since arrival policy 3 every check
uses one location request, and the mode says how old a fix the first check
accepts: `fresh_required` 15 s (dense areas), `balanced` 120 s, taken after the
fence ENTER (other areas).

## Arrival policy 4 details and privacy

Reports with `arrivalPolicyVersion` 4 (1.0.34) may also carry the fields
below. The same rules hold: optional closed enums, so 1.0.32 and 1.0.33
reports stay valid and the server deploys first; never a distance, count,
speed, time, coordinate, store, place or ID. The fixture
`valid-report-policy4.json` uses every one.

On a `decision` event of a dwell check:

- `activityState`: the latest activity-recognition transition, when it is an
  ENTER: `still`, `walking`, `in_vehicle`; otherwise `unknown`. Also on
  decisions after uncertain fence advice.
- `activityAgeBucket`: how long ago that transition was (`s0_60` seconds,
  `m1_5`, `m5_30`, `m30_120` minutes, `over120m`; upper bound inclusive), or
  `unknown` when `activityState` is `unknown`.
- `fixSpeedBucket`, only when the check had a location fix: the speed the fix
  reported (`missing` when it reported none, `mps0_0_5`, `mps0_5_2`, `over2`
  metres per second; upper bound inclusive).
- `displacementBucket`, only when the check had an earlier fix from the same
  attempt taken at a different time: how far apart the two fixes were
  (`m0_10`, `m10_20`, `m20_35`, `m35_75`, `over75` metres; upper bound
  inclusive).
- `sameVisitRule`, only on a decision whose outcome is `suppressed_same_visit`
  or `recheck_scheduled`: the visit rule that held the alert back.
  `stale_confirmation`, `spent_candidate`, `not_newer_than_anchor`,
  `other_candidate_pending`, `unstable_candidate`, `uncertain_near_anchor`,
  `same_visit`, `recheck_candidate` (a next-door confirmation looks once
  more), `first_candidate_armed` (the check named a new next-door store and
  armed its confirmation).
- `nearestStoreBucket` is now also set when a fix was not accepted (stale,
  coarse, or not at any registered store).

On the alert report's `health` (never on the daily health check):

- `registrationSummary`: how many times each of these happened since the last
  report (at most the last 48 hours), as a bucket (`none`, `c1_2`, `c3_5`,
  `c6_15`, `over15`): `ok` and `partial` registrations, `deferredDriving`
  (a background registration put off while driving), `failed` registrations,
  `boundaryExits` (left the covered area) and `vehicleExits` (left a vehicle).
  Every key is present when the object is.
- `refinementUsed`, only for a registration that searched: how many extra
  Places requests split crowded categories (`none`, `r2`, `r4`,
  `r6_exhausted`, the budget).
- `coverageLimiter`, what bounded the registered area, in this precedence:
  `partial_error` (a failed batch or search), `merchant_cap` (more than 50
  store groups), `places_cap` (the 20-result Places cap), `none`.
- `fenceCountBucket`: how many store areas the registration set up (`zero`,
  `c1_10`, `c11_30`, `c31_49`, `c50_capped`).
- `coverageBucket` is now left out when the search was partial or failed, or
  covered nothing; otherwise it includes the 50-group cap.

These describe how well the location and the alert rules worked, the same
kind of data as the policy 3 details (`ar_driving` and `ar_walking` already
name activity recognition), so `disclosureVersion` stays 2.

## Arrival policy 7 accuracy buckets and privacy

Reports with `arrivalPolicyVersion` 7 (1.0.38) split `fixAccuracyBucket`
`over50` into `m50_75`, `m75_150` and `over150` metres (upper bound
inclusive), so a 60 m indoor fix is told apart from a 400 m one. `over50`
stays valid: 1.0.37 and older phones, and their queued attempts, still send
it; policy 7 never does. No new fields. The same privacy holds: coarse
accuracy ranges only, never a coordinate or a raw accuracy, so
`disclosureVersion` stays 2.

## Arrival policy 8 details and privacy

Reports with `arrivalPolicyVersion` 8 (1.0.39) split `fixSpeedBucket`
`mps0_5_2` into `mps0_5_1` (0.5–1 m/s) and `mps1_2` (1–2 m/s), and may add
these optional fields:

| Field | Where | Values |
|---|---|---|
| `entrySpeedBucket` | enter event | the `fixSpeedBucket` values |
| `fixPostEnterBucket` | acquisition_result event | `pre_enter`, `s0_5`, `s5_15`, `s15_60`, `over60`, `unknown` |
| `supportSpeedBucket` | fallback event | the `fixSpeedBucket` values |
| `supportPostEnterBucket` | fallback event | the `fixPostEnterBucket` values |
| `contextSource` | attempt | `search`, `stored`, `default` |

`entrySpeedBucket` is the speed of the geofence ENTER's triggering location
(`missing` when it has none). `fixPostEnterBucket` is the acquired fix's
time minus the time the ENTER was received (`pre_enter` when at or before
it; `unknown` when there is no fix or no time). Both are absent on next-door
attempts. `supportSpeedBucket` and `supportPostEnterBucket` are the same two
measures for the supporting observation that fence advice (the approximate
alert) relied on. `contextSource` says where the zone's dense or sparse
context came from: `search` (the store search), `stored` (a value kept from
an earlier registration) or `default` (no evidence, sparse by default).

`mps0_5_2` stays valid: 1.0.38 and older phones, and their queued attempts,
still send it; policy 8 never does. The same privacy holds: coarse speed and
time ranges and a three-way source only, never a coordinate, a raw speed or a
timestamp, so `disclosureVersion` stays 2.

## Arrival policy 9 details and privacy

Reports with `arrivalPolicyVersion` 9 (1.0.44) may add these optional fields
and one feedback label. They let a report say, without asking the user, whether
an alert came while driving past (a red light, traffic) or at a real stop.

| Field | Where | Values |
|---|---|---|
| `lastCarSpeedBucket` | decision event | `s0_60`, `m1_3`, `m3_10`, `m10_30`, `none` |
| `storeApproach` | decision event | `closer`, `same`, `farther` |
| `departureBucket` | attempt | the `lastCarSpeedBucket` values |
| `unwanted_passing` | feedback `label` | |

A car-speed fix is a location the app already received (a geofence event's
location or a check's fix) that reports at least 8 m/s with an accuracy of
50 m or better. The app requests no location for it.

- `lastCarSpeedBucket`: how long before the check the last car-speed fix was
  (seconds, then minutes; upper bound inclusive), not counting the check's own
  fix (that is `fixSpeedBucket`). `none` when there was none in the last 30
  minutes of this boot.
- `storeApproach`: how the distance to the nearest registered store's edge
  changed from the attempt's earlier fix (the one `displacementBucket` uses) to
  this one: more than 10 m `closer` or `farther`, else `same`. The nearest
  store may differ between the two fixes. Only when `displacementBucket` is
  set and a store is registered.
- `departureBucket`, only on an attempt whose `notification` is `submitted`:
  how long after the alert was posted the first car-speed fix came; `none`
  when none came within 30 minutes. Absent when the report was sent before
  the 30 minutes were over.
- `unwanted_passing`: the alert's "Just passing" button (driving by, stopped
  in traffic). `unwanted_wrong_place` is now the "Wrong store" or "None of
  these" button.

Policy 9 also changes one arrival rule: a recheck owed to displacement (two
fixes implying motion) needs the same stop near the first check as a recheck
owed to speed.

The same privacy holds: coarse time ranges and three-way directions only, never
a coordinate, a distance, a raw speed or a timestamp. On the phone, a pending
attempt keeps its alert's post time until it is sent, and the time of the last
car-speed fix is kept; both are cleared on sign-out and when diagnostics are
turned off. So `disclosureVersion` stays 2.

## Arrival policy 10 details and privacy

Reports with `arrivalPolicyVersion` 10 (1.0.45) split three existing buckets
where alerts at red lights and real stops overlap, and may add three fields.
Arrival rules are unchanged.

| Field | Where | Values |
|---|---|---|
| `fixSpeedBucket`, `entrySpeedBucket`, `supportSpeedBucket` | as before | `over2` splits into `mps2_5`, `mps5_8` (5 m/s up to, not including, 8) and `over8` (8 m/s or more: car speed) |
| `fixAccuracyBucket` | as before | `m0_25` splits into `m0_10`, `m10_25` |
| `nearestStoreBucket` | as before | `m15_35` splits into `m15_25`, `m25_35` |
| `stayBucket` | attempt | `s0_30`, `s30_60`, `m1_3`, `m3_10`, `m10_30`, `none` |
| `fenceRadiusBucket` | attempt | `m0_100`, `m100_150`, `over150` |
| `runnerUpGapBucket` | decision event | `none`, `m0_15`, `m15_35`, `over35` |

- `stayBucket`, only on an attempt whose `notification` is `submitted`: how
  long after the alert was posted the phone was first seen leaving its spot,
  either a reliable geofence EXIT of the visit's own store area (newer than
  the fix the visit was anchored on) or a sharp fix more than 250 m from it.
  Upper bounds inclusive. `none` when neither came within 30 minutes; absent
  when the report was sent before the 30 minutes were over. Two alerts next
  door to each other share the moment the phone left the plaza.
- `fenceRadiusBucket`: the radius of the store area whose ENTER started the
  attempt (100 m for most stores, larger for big stores).
- `runnerUpGapBucket`, on a decision with a location fix: how much farther the
  second-nearest registered store's edge was than the nearest's (one entry per
  store, a shopping plaza's own pin left out when a store is in reach); `none`
  with one store. Upper bounds inclusive.

`over2`, `m0_25` and `m15_35` stay valid: 1.0.44 and older phones, and their
queued attempts, still send them; policy 10 never does. The same privacy holds:
coarse ranges only, never a coordinate, a distance, a raw speed, a store or a
timestamp. A pending attempt keeps how long its alert stayed until it is sent,
and nothing else is stored. So `disclosureVersion` stays 2.

## Arrival policy 11 details and privacy

Reports with `arrivalPolicyVersion` 11 (1.0.46) come from a build whose store
list holds up to eight stores instead of four, so `candidateCount` may be
`five_to_eight` and `candidatesTruncated` means more than eight qualified. A
big-box footprint now comes only from a store's physical kind (its place type,
or a big-format brand's main floor), not its reward category, which changes
which stores are offered and `fenceRadiusBucket`. No field is added; the same
privacy holds: coarse ranges only, never a coordinate, a distance, a store or a
timestamp. So `disclosureVersion` stays 2.

## Arrival policy 12 details and privacy

Reports with `arrivalPolicyVersion` 12 (1.0.47) come from a build whose
ordinary (not dense, not next-door) store areas check 10 s after entry, alert
on a slow in-reach fix, and recheck a moving one 10 s later (a big store once
more, 15 s after that). A fast exit from the store just alerted withdraws that
alert. One stop-proof value and two attempt fields are added:

| Field | Where | Values |
|---|---|---|
| `stopProof` | decision event | adds `slow_recheck` |
| `unalertedStayBucket` | attempt | `s0_30`, `s30_60`, `m1_3`, `m3_10`, `m10_30`, `none` |
| `healed` | attempt | `true`, `false` |

- `stopProof` `slow_recheck`: a recheck verified the stop on one slow fix
  (up to 3 m/s) without a second stationary sample.
- `unalertedStayBucket`, only on an attempt whose `notification` is not
  `submitted`: how long after the attempt started the phone was first seen
  reliably outside the store area whose ENTER started it (a fresh, sharp fix
  beyond its edge). Upper bounds inclusive. `none` when that did not happen
  within 30 minutes; absent when the report was sent before the 30 minutes
  were over, or when the store area was replaced or removed first.
- `healed`, only on an attempt whose `notification` is `submitted`: `true`
  when the alert was withdrawn because a fresh, sharp fix at car speed showed
  the phone leaving after it was posted; `false` when the visit instead ended
  more than 250 m away, or 30 minutes passed. Absent before either.

`post_drive_recheck` stays valid: policy 12 still sends it for a second store
during a visit (a next-door check), never for an ordinary store area, and older
phones and their queued attempts still send it. The same privacy holds: coarse ranges and a
yes/no only, never a coordinate, a distance, a raw speed, a store or a
timestamp. Until an unalerted stay is seen, the phone keeps a one-way hash of
the store area's local id next to the pending attempt so it can tell that
area's exit from others; the hash never leaves the phone and is cleared when
the stay is set, the area is replaced or removed, on sign-out, and when
diagnostics are turned off. So `disclosureVersion` stays 2.

## Arrival policy 14 details and privacy

Reports with `arrivalPolicyVersion` 14 (1.0.54) come from a build that judges
each check as at, near or away from the stores the last alert named, instead of
by time and a 250 m circle. A store more than 60 m from the fix (to its edge)
is no longer named, and an uncertain alert is named from its own fix. One
optional field is added:

| Field | Where | Values |
|---|---|---|
| `visitBreak` | decision event | `pair`, `away`, `over_uncertain` |

`visitBreak`, only on a decision that ended the last alert's visit while that
visit still held, says what ended it: `pair` (two readings named the new
store), `away` (one reading was clearly away from the last alert's stores),
`over_uncertain` (one location-confirmed reading corrected an uncertain alert).
Absent when no visit held.

`sameVisitRule` no longer sends `stale_confirmation`, `spent_candidate` or
`other_candidate_pending`; older phones and their queued attempts still do. The
same privacy holds: a fixed word only, never a coordinate, a distance, a store
or a timestamp. So `disclosureVersion` stays 2.

## Arrival policy 15 details and privacy

Reports with `arrivalPolicyVersion` 15 (1.0.56) come from a build that checks a
dense store area 10, 20 and 35 s after entry (before: 60 and 90 s) and alerts
there only on two stationary samples at least 25 s apart, or on a still reading
with a fix that long after entry. The last sample may be up to 120 s old, so a
`verified` dense decision may carry `fixAgeBucket` `s15_60` or `s60_120`. A
dense attempt may now have two rechecks. A mall's own pin no longer widens the
area of the stores around it, which changes `fenceRadiusBucket`. No field is
added, and the same privacy holds. So `disclosureVersion` stays 2.

## Arrival policy 16 details and privacy

Reports with `arrivalPolicyVersion` 16 (after 1.0.56) come from a build that
posts a verified alert at an ordinary store silently when the phone was at car
speed in the 120 s before it, and posts it again with its sound (the buzz) 25 s
later unless the phone drove off. One optional field is added:

| Field | Where | Values |
|---|---|---|
| `buzz` | attempt | `buzzed`, `buzzed_late`, `withdrawn`, `not_buzzed`, `pending` |

`buzz`, only on an attempt whose alert was posted silently first, says how that
ended. The first ending counts:

- `buzzed`: the alarm posted the alert with its sound.
- `buzzed_late`: a later check at the stores did, or an alarm that started more
  than 10 s after it was due.
- `withdrawn`: a fix showed the phone leaving while the buzz was still owed.
- `not_buzzed`: it came due but there was nothing to buzz: the alert was no
  longer showing or was marked, its first store was muted, notifications or
  store alerts were off, or it had expired. These are deliberately not told
  apart, so the field never says what the user did with an alert.
- `pending`: none of these happened before the report was made: the alarm was
  lost, a new alert took its place, or the phone was still driving.

An attempt that is still `pending` is held back from reports until 30 minutes
after its alert, the alert's lifetime, and its feedback label waits with it. So
`pending` in a report means the buzz never came, not that it was still to come
(the one exception is a clock change). The same privacy holds: a fixed word
only, never a time, a delay, a store or a coordinate. So `disclosureVersion`
stays 2.

## Arrival policy 17 details and privacy

Reports with `arrivalPolicyVersion` 17 (after 1.0.59) come from a build that posts
a verified alert at an ordinary store quietly whenever the phone's newest
evidence is of driving, not only in the 120 s after car speed, and buzzes it on
evidence of arrival: steps, walking or having left the vehicle, or having stayed
40 to 60 s. `buzz` keeps its meaning, with these causes:

- `buzzed_late` is a buzz that came more than 10 s after staying alone was
  enough, whoever posted it.
- `withdrawn` also covers slow traffic leaving the store area.
- `not_buzzed` also covers a phone that kept driving, or stood outside the store
  area, until the alert expired. `pending` is left for a lost alarm or an alert
  that a new one replaced.
- `motionRejectReason` `ar_driving` now means that evidence of driving, from
  speed or activity, was the newest.
- An ordinary arrival still moving at its recheck looks again every 10 s, up to
  8 times within the attempt's 160 s. `rejected_motion` there means that it was
  moving on foot at the recheck, or not seen to stop until the looks ended; a car
  that drove on is mostly `cancelled_exit`. A look that only leads to the next one
  adds no event: the events after the second `recheck_scheduled` are the last
  look's, but for an uncertain EXIT during any of them.

No field is added, and step counts are never reported. The same privacy holds.
So `disclosureVersion` stays 2.

## Arrival policy 18 details and privacy

Reports with `arrivalPolicyVersion` 18 (after 1.0.62) say what the phone knew when
an alert at an ordinary store was posted or buzzed. Four optional fields, all on
the attempt, and only with `notification` `submitted`:

| Field | Values | Meaning |
|---|---|---|
| `arrivalProof` | `no_wheels`, `on_foot`, `stayed` | what showed the arrival when the alert made its sound: no driving in the last 15 min, on foot since the drive, or still there after the wait |
| `stepsReadable` | `true`, `false` | whether the last try to read the step counter before the alert got an answer |
| `activitySilent` | `true`, `false` | whether activity recognition missed a drive that ended in the 15 min before the alert |
| `rolledIn` | `true`, `false` | only with `buzz` `buzzed` or `buzzed_late`: the phone had moved at a parking lot's speeds before the alert |

A field is left out when it is not known, never sent as a default: at dense and
uncertain alerts, and in reports of older builds. `arrivalProof` is also left out
when the alert never made its sound, or made it only because Android refused
exact alarms or the quiet notifications were turned off; `stepsReadable` when no
reading was tried since the phone started; `activitySilent` without a drive of at
least a minute. The server checks each field's shape only, not how they go together.

Two senses show `on_foot`, the step counter and activity recognition. The report
does not say which one, and never holds a number of steps, a time, a speed or a
place. "Walking" is already in `activityState`. So the same privacy holds and
`disclosureVersion` stays 2.

Since policy 18 a failed store search is also tried again after the next drive,
instead of only after its full wait (5, 15, then 60 min).

## Arrival policy 19 details and privacy

Reports with `arrivalPolicyVersion` 19 (after 1.0.63) come from a build that comes back to a place.
When a dense arrival's checks end without showing a stop or its absence, the same checks run again 2 and
5 min after the ENTER, or once activity recognition says still. When any other arrival's check shows
a stop but no store there, a dense arrival's checks run 1 and 2.5 min after the ENTER, or at that still; such a return
has `verificationMode` `fresh_required` with its own `context`. Two optional fields:

| Field | Where | Values | Meaning |
|---|---|---|---|
| `returnRound` | attempt | `1`, `2` | these checks were that first or second return; left out for the arrival's own |
| `locationPowerSave` | every `capabilities` | `unchanged`, `gps_off`, `all_off`, `foreground_only`, `throttled` | what Battery Saver does to the location at that moment, as Android names it; `unchanged` with it off |

A return is an attempt of its own, and nothing ties it to the one it follows. It says that the phone had not surely
left after 1 to 5 min, which `unalertedStayBucket` says already. `locationPowerSave` is left out before Android 9 and when it can't be read; it is
set by the phone's maker, and explains a check without a fix. So the same privacy holds and
`disclosureVersion` stays 2.

Also since policy 19: a saved store that no search judged counts as `dense` beside a dense search; a list
(`candidateCount`) also holds every store within 1.6 times the fix's accuracy; an `approximate` alert is
refused when the check's own poor fix shows the phone moving away (`rejected_no_fix`, `rejected_stale` or
`rejected_coarse`).

## Daily health check and privacy

Once a day, on a fixed schedule, the app sends a health check: whether the
phone is still set up so that store alerts can work. It is sent whether or not
*Share alert reports* is on, needs no disclosure and no sign-in, and is gated
only by the build's diagnostics origin. It goes to the same route, is checked
by the same validator and is stored in the same table, and it expires 90 days
after the server receives it, like any report.

```json
{"schemaVersion": 2, "kind": "health", "reportId": "<random UUID>",
 "content": {"appBuild": 45, "manufacturer": "samsung", "androidApi": 35,
             "capabilities": {...}, "storeAreas": "registered"}}
```

What it holds: app build, Android version, manufacturer category, the eight
on/off `capabilities` an alert report also carries (notifications for the app
and for the alert channel, location access while-using or all-the-time and
precise or approximate, physical activity, alarms & reminders, battery saver,
background restriction, battery-optimization exemption), and `storeAreas`:
whether the app currently has store areas registered (`registered`,
`not_registered`, `unknown`).

What it never holds: location or coordinates, store or place names, how many
store areas there are, visits, alerts or their timing (no attempts, no
`startedOffsetSeconds`, no `enterLagBucket`, no discovery or cache state, no
attempt counts), feedback, cards, account, installation or advertising IDs,
and nothing typed. The schema closes every object, so any of these is
`invalid_report`.

Why it is unlinkable: `reportId` is a fresh random UUID for each check and is
the only ID; it lets a retry be acknowledged idempotently. There is no
`deletionCapability`, so there is nothing per-user to delete and no receipt on
the phone, and the server has no deletion path for it. App Check proves the
request came from the app; it carries no identity. The server keeps only
`received_at`, needed for expiry. With one check a day, receipt time says
nothing about any visit.

Schedule: the 6-hour periodic run sends a check when 24 hours have passed (by
the wall clock) since the last acknowledged one, so a fresh install sends its
first check on its first periodic run. A failed check is tried again on the
next periodic run. Send now, problem reports and store alerts never trigger
one. Nothing about it reaches Dart or the `State` map below: not in any count,
not in `lastUpload`, not in *Delete sent reports*.

The canonical hash covers `kind` when it is present, so alert reports keep
their hashes. Apps before 1.0.31 never send a health check. The server deploys
first: an older server answers a health check `invalid_report`, which the app
treats like any failed check.

## Native ↔ Flutter state (replaces the v1 State map)

Method names and arguments are as in v1, with these changes:

- `diagnostics.reportIssue` takes an optional `attemptRef: int`, a local
  attempt reference. Native maps it to that report's random `attemptId` and
  never sends it. When automatic sharing is on, the feedback report holds every
  finished pending attempt of one version: the linked attempt's, or the running
  app's when none is linked. When it is off, the one-shot report holds no
  attempts and no history.
- `diagnostics.sendNow` changes nothing in the database. It only queues the
  serialized upload work.

`State` map (every key is always present):

| Key | Type |
|---|---|
| `sharingPreference`, `disclosureRequired`, `effectiveCollection` | bool |
| `blockedReason` | `"none"` \| `"off"` \| `"disclosure"` \| `"configuration"` \| `"signed_out"` |
| `pendingAttempts` | int: exactly what the next upload sends: finished attempts of the current generation within the 48-hour window (not a silent alert still awaiting its buzz, see policy 16), plus attempts in packaged reports not yet sent. In-progress attempts count once finished |
| `pendingReports` | int: packaged reports not yet sent |
| `deletionReceipts` | int |
| `deletionStatus` | `"idle"` \| `"queued"` |
| `lastUpload` | map: `state` `"idle"` \| `"sending"` \| `"sent"` \| `"failed"`; `finishedAt` int (epoch ms) or null; `failureReason` `"offline"` \| `"server"` \| `"paused"` \| `"unavailable"` or null |

`lastUpload` comes from the last upload run that actually tried to send, and is
stored natively. `sending` is shown only while a run is sending in this process.
There is no push event: Dart reads the state again when the page opens or the
app resumes, and every 2 seconds while `lastUpload.state` is `sending`. No
report IDs, capabilities, generations or content ever reach Dart.

## Upload limits

There is no on-device daily limit. A run sends everything pending, and runs
happen every 6 hours, on Send now, after a problem report, and as WorkManager
retries of a failed run (5 attempts in all, with backoff). Abuse is bounded on the
server: App Check, a per-IP rate limit sized for a full split run, the body
cap, and the stored-byte budget, which also charges a fixed cost per stored
row. There is no row cap, for alert reports or health checks; the server's
only count cap is on deletion tombstones for unknown IDs. Content, and reports that were never sent,
expire 48 hours after capture by the wall clock. Failed deletions and transient
upload failures (offline, 5xx, 429, no App Check token, `unsupported_version`)
retry with that same backoff.

The phone keeps at most 752 deletion receipts. A receipt lives up to 93 days
(48 h on the phone, 90 days on the server, 1 h cleanup). Automatic uploads make
about 4 reports a day, one per 6-hour run, which is 372 receipts, and the cap is
about twice that, leaving room for Send now, problem reports and splits. At the
cap the phone stops packaging new content rather than dropping a receipt.

## Fixtures and checks

`manifest.json` pins every other file plus the canonical hashes of the report
fixtures, as in v1. `invalid-cases.json` uses v1's mutation format. Run
`python3 -m unittest discover -s tool -p 'test_diagnostics_protocol.py'`.
