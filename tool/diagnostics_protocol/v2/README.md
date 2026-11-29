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

The 128 KiB cap keeps a report's server CPU low: parsing, validating and
hashing a 128 KiB report took about 2.7 ms on a laptop, against the Workers free
plan's 10 ms per request; about 1 MiB took 22 ms. The 1,000-attempt schema limit
is never the binding one: 128 KiB holds at most about 230 attempts.

`schema.json` defines only `reportRequest` and the definitions it uses. The
semantic checks are the same as in v1: unique attempt IDs, attempt coverage,
drops imply `incomplete`, contiguous `seq`, nondecreasing `elapsedMs`, and no
dangling feedback reference.

## One report per send

The app puts everything pending into one report, and starts another report only
when one would be over 128 KiB. All of them go out in the same upload run, so it
is still one tap. The app keeps at most 128 attempts on the phone. A typical
attempt is 1–2 KB, so a full phone is usually one or two reports. The worst case
is about 11 KB per attempt (20 events, each with a capability snapshot), which
makes up to 12 reports.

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

## Native ↔ Flutter state (replaces the v1 State map)

Method names and arguments are as in v1, with these changes:

- `diagnostics.reportIssue` takes an optional `attemptRef: int`, a local
  attempt reference. Native maps it to that report's random `attemptId` and
  never sends it. When automatic sharing is on, the feedback report holds every
  finished pending attempt. When it is off, the one-shot report holds no
  attempts and no history.
- `diagnostics.sendNow` changes nothing in the database. It only queues the
  serialized upload work.

`State` map (every key is always present):

| Key | Type |
|---|---|
| `sharingPreference`, `disclosureRequired`, `effectiveCollection` | bool |
| `blockedReason` | `"none"` \| `"off"` \| `"disclosure"` \| `"configuration"` \| `"signed_out"` |
| `pendingAttempts` | int: exactly what the next upload sends: finished attempts of the current generation within the 48-hour window, plus attempts in packaged reports not yet sent. In-progress attempts count once finished |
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
server: App Check, a per-IP rate limit sized for a full split run, and the
body, row and stored-byte caps. Content, and reports that were never sent,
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
