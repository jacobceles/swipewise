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
| Body cap (actual bytes) | 65,536 | 1,048,576 (1 MiB) |
| Attempts per report | 0–32 | 0–1,000 |
| Attempt field `startedOffsetSeconds` | none | required |

`schema.json` defines only `reportRequest` and the definitions it uses. The
semantic checks are the same as in v1: unique attempt IDs, attempt coverage,
drops imply `incomplete`, contiguous `seq`, nondecreasing `elapsedMs`, and no
dangling feedback reference.

## One report per send

The app puts everything pending into one report. It starts a second report only
when the first would be over 1 MiB. In practice that does not happen. The app
keeps at most 128 attempts on the phone, and a typical attempt is 1–2 KB. A
split needs many attempts close to the worst case (about 11 KB: 20 events, each
with a capability snapshot).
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
purpose, so **v2 needs the owner's disclosure review before it ships** (and,
if the owner decides so, a `disclosureVersion` bump in the app).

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
| `pendingAttempts` | int: attempts not yet packaged, plus attempts in packaged reports not yet sent |
| `pendingReports` | int: packaged reports not yet sent |
| `deletionReceipts` | int |
| `deletionStatus` | `"idle"` \| `"queued"` |
| `budgetRemaining` | int, 0–8 |
| `nextAvailableAt` | int (epoch ms) or null; set only when `budgetRemaining` is 0 |
| `lastUpload` | map: `state` `"idle"` \| `"sending"` \| `"sent"` \| `"failed"`; `finishedAt` int (epoch ms) or null; `failureReason` `"offline"` \| `"server"` \| `"limit"` \| `"paused"` \| `"unavailable"` or null |

`lastUpload` comes from the last upload run that actually tried to send, and is
stored natively. `sending` is shown only while a run is sending in this process.
There is no push event: Dart reads the state again when the page opens or the
app resumes, and every 2 seconds while `lastUpload.state` is `sending`. No
report IDs, capabilities, generations or content ever reach Dart.

## Budgets

8 report transmissions in any trailing 24 hours, counted once per distinct
report: a retry of a report already counted does not count again. The count
uses the wall-clock times of past claims. Times more than 1 hour in the future
are dropped, so a clock set backwards cannot block sending. Content, and
reports that were never sent, expire 48 hours after capture by the wall clock.
Deletion has no daily budget. Failed deletions and transient upload failures
(offline, 5xx, 429, no App Check token) retry with WorkManager backoff.

## Fixtures and checks

`manifest.json` pins every other file plus the canonical hashes of the report
fixtures, as in v1. `invalid-cases.json` uses v1's mutation format. Run
`python3 -m unittest discover -s tool -p 'test_diagnostics_protocol.py'`.
