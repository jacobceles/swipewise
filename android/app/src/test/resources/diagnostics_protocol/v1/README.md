# Diagnostics v1 — main-approved and frozen

Canonical app-side contract for R2. **Main-approved/frozen for producer/consumer
implementation.** No runtime behavior is implemented
here. All fixtures are synthetic; build 39 is illustrative, not a reserved
release code. Installed v1 semantics are immutable; incompatible changes require
a new version. No schema/code generator or new dependency is needed.

## Wire and authorization

- `POST /diagnostics/v1/reports`: UTF-8 `application/json`, uncompressed, **at
  most 65,536 actual bytes**, including whitespace; enforce while streaming,
  regardless of Content-Length. Reject Content-Encoding other than absent or
  `identity`. App Check only, never an account/Firebase ID token. Attestation is
  transport authorization, not content or proof of event truth.
- `POST /diagnostics/v1/delete`: **8,192 actual bytes / 32 pairs**, independent
  limiter, collection switch, ingestion kill switch and App Check. Capability
  authorization remains usable while signed out, opted out or attestation fails.
- `schema.json` root is `reportRequest`; named `$defs` also define
  `deleteRequest`, `reportAck`, `deleteAck`, `error`. Every object rejects
  unknown keys **at every depth**, rather than stripping them. Missing required
  keys, nulls, wrong types, unrecognized enums/versions, duplicate JSON keys,
  nonfinite/fractional numbers, and malformed UTF-8
  fail closed. No arbitrary extension map. Unknown is the explicit `unknown`
  enum (or omitted optional measurement), never fabricated false/zero.
- Generate a random UUIDv4 `reportId` and independent **256-bit** random
  `deletionCapability` **before first transmission**. Capability encoding is
  canonical unpadded base64url (43 characters, zero unused bits). Persist their
  privacy receipt before a serialized send claim; retain it on lost ACK or
  cancellation. Fixture capabilities are deliberately public non-secrets and
  must never be used by a real client.
- Authorization capability is the **intentional envelope-only exception** to
  the token exclusion. It is required on ingestion and deletion, never in
  `content`, analysis projections, URLs, logs, Crashlytics, exports or errors.
  Store only SHA-256 of the **decoded 32 capability bytes** server-side;
  compare authorization hashes in constant time.
  Same report ID with changed capability is a conflict, not a rotation.
- Report hash input is exactly `{"schemaVersion", "reportId", "content"}` from
  the request, excluding `deletionCapability`. Canonical form: recursively sort
  object keys in ASCII lexical order; arrays preserve order; compact UTF-8 JSON
  with no whitespace, ASCII strings, decimal integers (no float/exponent).
  Integer-valued input numbers such as `1.0`/`1e0` normalize to `1`, consistent
  with JSON Schema integer semantics; booleans are not numbers.
  SHA-256 is lowercase hex. All allowed v1 values/keys are ASCII. The server
  computes this hash; no client hash field is accepted. Same ID + same hash +
  same capability hash returns the original committed ACK, without extending
  retention. Changed hash/capability conflicts. Delete-before-ingest tombstones
  prevent conforming delayed retries resurrecting content.
- Report ACK is HTTP 200 after the full transactional commit.
  `expiresAtEpochSeconds` is **server receipt expiry metadata**, not a visit
  timestamp, and is retained only in the private deletion receipt. Delete ACK
  is HTTP 200 `{"schemaVersion":1,"status":"processed"}` for valid requests,
  including unknown IDs/wrong capabilities; it does not enumerate matches.
  An unavailable deletion service returns retryable failure, never fake success.
- Errors: 400 `invalid_report`, 400 `unsupported_version`, 413 `body_too_large`,
  401 `unauthorized` (ingest), 409 `conflict`, 429 `rate_limited`,
  503 `unavailable`, in the exact `error` shape. No free-form error detail.
  Unsupported/invalid/oversize/conflicting content is terminal for that upload;
  auth gets at most one normal token refresh, then backs off. Responses cannot
  change policy, origin, disclosure, collection fields or limits.

## Analysis content and exact bounded semantics

Schema properties/enums are the complete allowlist. Header: disclosure version,
app build, arrival-policy version, normalized manufacturer, Android API,
capture-time capabilities and bounded discovery/registration/cache/drop summary.
`disclosureVersion` and `arrivalPolicyVersion` are positive integer metadata
in 1–65,535, independent of the fixed `schemaVersion: 1`. Policy tuning or
disclosure revisions do not require a new otherwise-identical wire schema.
Manufacturer normalization is lowercase recognized manufacturer, else `other`;
unavailable is `unknown`. Do not send model/OS build strings.

Each of **0–32 attempts** has a fresh report-scoped random UUIDv4 (never the
operational token or a hash of it), baseline/dense/gas/unknown context, effective
dwell, acquisition mode, entry quality, capability snapshot, bounded outcome,
notification submission status, incompleteness and **0–20 events**. Events
describe ENTER/arm/alarm/acquisition/decision/fallback/cancellation/next-door/
notification submission; optional `check` distinguishes initial/recheck/
next-door. `elapsedMs` is since receipt/creation of **this attempt**, not boot
uptime; no cross-attempt time reference, event dates or ordering across trips.
For alarm events, `scheduledDelayMs` is that alarm's due offset from the same
origin; actual minus scheduled is observable lateness. `acquisitionMs` covers
the existing **single eight-second** acquisition window.

Numeric timing/dwell caps are serialization limits, **not operational policy**:
timings saturate at 3,600,000 ms, dwell at 3,600 s, counters at 65,535. Saturation,
dropped events or partial summaries set `incomplete` on the affected attempt/
health; never silently clamp and claim a complete trace. Counters describe the
report's selected capture window, not unique people or an absolute chronology.
`observedAttempts >= included attempts + droppedAttempts` (unless the count is
saturated with health incomplete); dropping any content marks health incomplete.
All outcomes, successes and suppressions use the same sampling/drop policy.

`seq` is contiguous from zero in the retained event array; events are captured
in nondecreasing `elapsedMs` order. Dropped events do not leave seq holes: mark
incomplete/count drops. Duplicate attempt IDs, dangling feedback references or
duplicate report IDs in deletion batches are rejected as semantic invalidity.
These cross-field constraints supplement JSON Schema.

Age buckets: `s0_15` means [0,15] s, `s15_60` means (15,60],
`s60_120` means (60,120], `over120` means >120. Accuracy buckets:
`m0_25` means (0,25] m, `m25_50` means (25,50], `over50` means >50.
Missing/invalid/future/unknown stay distinct. These are observations, not
permission to post; do not derive a fresh sample from receipt time. Completion
reason and retained sample quality are independent (e.g. stale sample plus
active-update timeout remains stale plus timeout).

Report capabilities are captured when this report's summary/explicit feedback
is captured, never substituted at upload. **Each attempt captures its own
environment at arming**. An optional event capability snapshot records changed
capabilities at a decision/submission; do not overwrite earlier observations
or apply the header snapshot to a mixed batch. Unknown proprietary OEM settings
remain unknown; standard Android state is not a complete OEM diagnosis.
`notification = submitted` means poster/API submission succeeded, **not**
display/sound/physical arrival. Terminal early returns need an observer outcome
where feasible; recorder failure never changes policy.

Optional `feedback` is one fixed-choice label per report, optionally referencing
an attempt in **that report only**, plus a coarse user-reported arrival offset
before the alert/report. Zero attempts with missed/other feedback is valid.
No inferred merchant selection is required; the label is not objective truth.
No free text, screenshots or attachments. One explicit feedback sheet submission
can authorize one feedback/environment report while automatic collection is off;
it neither collects earlier traces nor changes the off preference.

Forbidden everywhere in analysis content: coordinates/geohashes, merchant/place/
fence IDs/names/hashes, source/query centers or IDs, raw speed/activity streams,
wallet/card/reward data, account/install/advertising IDs, email, prose, exact
visit timestamps, absolute uptime/boot IDs, HTTP URLs/headers/tokens, exception
bodies/stacks, screenshots and raw logs. Ephemeral report/attempt UUIDs are the
only incident identifiers. No stable hash is "anonymous." Compact motion-derived
outcomes still require the R2 sensitive-data disclosure review.

## Local authorization/lifetime — NOT wire data

Preference defaults on only when unset; explicit off always wins. Effective
automatic collection/upload requires current affirmative disclosure, trusted
native configuration and a valid local generation. First background execution
before disclosure/configuration is disabled, not "waiting to upload a history."
Consent eligibility, local generation, account epoch, operational tokens, boot
identity, trusted R2 origin and retry/deadline bookkeeping **never enter content**.
`disclosureVersion` alone is not consent evidence or server authorization.

Native revocation durably advances generation before any later row/freeze/send
claim, cancels work/I/O, discards pending content and retains privacy receipts.
Already claimed bytes may have reached the server even if cancelled. Sign-out
invalidates disclosure and clears content, preserving off choice and receipts.
Turning on starts a fresh eligible generation; no off/pre-disclosure backfill.
Telemetry is an asynchronous bounded observer: no network, disk wait or policy
authorization in receiver hot paths; failures drop diagnostics, never arrivals.

R2 budgets remain: 48 h / 500 health events / ~2 MiB logical pending locally;
8 report HTTP transmissions/day **including retries/send-now**; ~6 h unique
network-constrained work; 30 s absolute report I/O deadline. Separately bound
SQLite/WAL and receipt rows; never evict live deletion capabilities for content.
Deletion has its own budget. Server expiry is 90 d from first acceptance, normal
physical cleanup up to one additional hour, provider recovery history disclosed
separately. Lost-ACK receipts cover maximum possible acceptance/retention, not
only 48 h. Minimum 72 h deletion tombstones cover conforming 48 h content/retry
windows + 30 s HTTP + 60 s server acceptance budget, not arbitrary future replay.

## Frozen native ↔ Flutter API

Use existing MethodChannel `com.appsoflife/geofence`, **new method names below**.
StandardMessageCodec maps, no raw JSON strings or arbitrary native state.
All mutations execute on the native serialized authorization boundary and return
the authoritative `State` only after persistence. Stale callers never write
generation/state snapshots back into native.

`State` map (all required): `sharingPreference: bool`,
`disclosureRequired: bool`, `effectiveCollection: bool`,
`blockedReason: "none"|"off"|"disclosure"|"configuration"|"signed_out"|"storage"`,
`pendingReports: int`, `deletionReceipts: int`,
`uploadStatus: "idle"|"queued"|"sending"|"budget_exhausted"|"unavailable"`,
`deletionStatus: "idle"|"queued"|"sending"|"unavailable"`.
Counts are bounded nonnegative ints; no report IDs, deletion capabilities,
generation, operational identifiers, timestamps or report content cross to UI.
Unavailable native calls fail visibly; never synthesize "enabled/sent/deleted."

- Dart `diagnosticsGetState()` → native `diagnostics.getState`, no args → State.
- Dart `diagnosticsConfigure(...)` → `diagnostics.configure`, args
  `{disclosureVersion: int (1..65535), trustedR2Origin: String,
  disclosureAction: "none"|"continue_with"|"continue_without",
  sharingPreference: bool?}` → State. The optional preference may seed an unset
  install or turn it off, **never override an existing explicit off** on resume/
  config refresh. Only normal UI affirmative `continue_with` grants current
  eligibility; dismissal/back sends no affirmative action. `continue_without`
  persists off. Origin comes from compile-time trusted `R2_BASE_URL`; native
  validates HTTPS/expected deployment origin and persists public config for
  worker-first startup. Fixed paths above, no cross-origin redirects.
- Dart `diagnosticsSetSharing(bool enabled)` → `diagnostics.setSharing`,
  `{enabled: bool}` → State. The sole explicit switch action can override off;
  on without current eligibility still requires disclosure.
- Dart `diagnosticsReportIssue(...)` → `diagnostics.reportIssue`,
  `{label: FeedbackLabel, arrivalOffsetBucket?: OffsetBucket,
  authorizeOneShot: bool}` → State. UI shows one-shot disclosure and sends true
  only for its explicit submit; false requires effective automatic eligibility.
  Native may associate a recent locally selected attempt internally; no merchant/
  operational ID, free text or arbitrary historical trace is accepted from Dart.
- Dart `diagnosticsDeleteSent()` → `diagnostics.deleteSent`, no args → State.
  Queue all retained privacy receipts independently of collection/attestation.
- Dart `diagnosticsSendNow()` → `diagnostics.sendNow`, no args → State.
  Enqueue eligible pending content within existing daily budget; not guaranteed
  immediate send and never an override of consent, off or budget.

- Dart `diagnosticsObserveHealth(...)` → native `diagnostics.observeHealth`,
  `{discovery, registration, cache, incomplete}` → void/null. All four fields
  are required; `schema.json` `$defs.healthObservation` is the closed bridge
  shape, using the report health enums and boolean `incomplete`. No raw strings,
  `observedAttempts`, `droppedAttempts` or `droppedEvents` are accepted from Dart.
  Native owns/aggregates those counters; the full report `health` shape is
  unchanged.

Native observer internal types/names remain S3/main implementation details.
Observations are immutable, typed and allowlisted, enqueue without blocking,
and contain failures internally. Operational-token → ephemeral-attempt mapping
and generation stamping remain native and never ship as operational keys.
Native gates automatic observations again at commit. Main owns receiver/plugin
wiring; S3 implements leaves, S2 calls the frozen categorical health boundary,
and S5 owns diagnostics Dart channel additions/UI. No new foreground service,
location/AR request or Flutter engine solely for telemetry.

## Independent notification envelope (frozen by main)

Exactly `{"version":1,"confidence":"resolved"|"approximate"|"unknown",
"options":[existing option maps]}`. This is **not a diagnostics payload** and
existing option maps may carry merchant/card advice solely for normal app
navigation. They must never enter this report schema.

Legacy top-level option arrays parse as `unknown`, never resolved. Missing or
invalid confidence cannot establish resolution. Both cluster and single-option
navigation show uncertain wording for approximate/unknown. Main owns notification
confidence end-to-end: native NotificationHelper/MainActivity/PendingMerchantStore
and its Dart channel/UI integration. S5 later owns diagnostics UI/channel
additions only. S0 implements neither.

## Fixtures, hashes and checks

`valid-*.json` are complete positive bodies; `valid-health-observation.json`
is the channel-only categorical bridge fixture, not an HTTP report.
`invalid-delete.json` is a complete
negative body; `invalid-cases.json` is a portable negative matrix: load `base`,
replace `path` with `value`, or remove its last component when `remove: true`,
then validate against the named `$defs` including semantic checks. Paths use
string object keys/integer array indices. No owner data/logs are consumed.

`manifest.json` pins SHA-256 of every other file here, plus each report fixture's
canonical hash (as specified above). Its own raw file SHA-256 is the freeze ID;
no self-reference. Mirror the directory **and manifest freeze ID** into backend
tests at a reviewed source ref; fail on missing/mismatched files, never fetch a
moving app main. Canonical fixtures must be consumed by future Kotlin and
TypeScript producer/consumer tests; Python checks are only the S0 reference
guard, not proof of those implementations.

Run `python3 -m unittest discover -s tool -p 'test_diagnostics_protocol.py'`.
The small reference checker supports only keywords used here and rejects
unsupported schema keywords; it is test tooling, not a framework or runtime
ingestion validator. Body limits and cross-field constraints need explicit
production checks as well as JSON Schema.
