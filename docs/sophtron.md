# Sophtron bank sync

How SwipeWise links banks and pulls transactions. One aggregator (Sophtron), two API
surfaces: **V2** for the connect lifecycle (no FDX connect surface exists) and **V3
(FDX-standard)** for all account/transaction reads, isolated behind one mapper so the
aggregator is swappable.

## Auth — the app signs nothing

Requests go to the **account service**, not to the aggregator. The app sends who it is; the
service checks entitlement, refuses anything off its allowlist, substitutes the Customer id
and signs with credentials the app has never seen.

- **`BankClient._request`** calls `${ACCOUNT_API_URL}/aggregator/<path>` with two headers: a
  Firebase ID token (*which user*) and an App Check token (*a genuine install*). No HMAC, no
  `Authorization: FIApiAUTH:…`, no aggregator credentials — none of that exists in the app.
- **`resolveCustomerId()` returns the literal `~me`.** The app cannot name a Customer: it
  writes a placeholder and the server substitutes the id it looked up from the token. There is
  no customer field in any request, which makes tampering structurally impossible rather than
  a check somebody has to remember.
- **There is no customer salt.** The id used to be `sha256(email | salt)` because there was no
  server to remember one — which made the salt unrotatable forever, since changing it orphans
  every bank link. The service stores the mapping in `sophtron_customers` instead.

The HMAC scheme itself, the path allowlist and the job-ownership check now live in the
account service, which is private, along with the tests that pin them.

## Connect flow (V2) — the MFA state machine

[`bank_connection_flow.dart`](../lib/sync/bank_connection_flow.dart) drives linking as a
sealed `SophtronV2ConnectionState` machine (`idle → resolvingCustomer →
submittingCredentials → polling → challenge? → success|failed`).

```mermaid
sequenceDiagram
  participant U as User
  participant F as BankConnectionFlow
  participant S as Sophtron V2
  U->>F: pick bank + credentials
  F->>S: resolveCustomerId(uniqueId)
  F->>S: create Member (username/pw/institutionId) → JobID
  loop poll every 2s (≤5 min)
    F->>S: getJobInfo(jobId)
    alt MFA needed
      S-->>F: SecurityQuestion / TokenMethod / Captcha …
      F->>U: prompt challenge
      U->>F: answer
      F->>S: answerJobMfa(jobId, answer)
    else SuccessFlag == true
      S-->>F: success(memberId, customerId, userInstitutionId)
    end
  end
```

- The password is forwarded to Sophtron and immediately discarded (never stored/logged).
- MFA dispatch order mirrors the upstream adapter: security questions → token method →
  token input → token read → captcha.
- Hard timeout: 5 minutes; poll interval 2s.
- The link job defaults to **`aggregate_extendedhistory`** (deep backfill), so a new
  connection pulls the issuer's full available history (~12–24 months) up front rather than
  the shallow default-depth window.

## Read flow (FDX V3)

[`bank_client.dart`](../lib/api/bank_client.dart):

- **Accounts:** `GET v3/Customers/{cid}/Members/{mid}/accounts` — balances inline, each
  wrapped in a `depositAccount` node.
- **Transactions:** `GET v3/Customers/{cid}/accounts/{aid}/transactions?startDate&endDate`
  — default window 10 years.

**FDX V3 returns less than its schema suggests.** What you get vs. what's missing:

| Returned | Missing (not in the FDX read schema) |
|---|---|
| amount, type (DEBIT/CREDIT), status, dates, description, memo, bank `category` | **MCC** code |
| account balances, masked number, type, currency, `fiAttributes` (incl. `DueDate`) | **separate merchant field** (falls back to `description`) |
| | **lat/lng**, card **network**, reward balances |

Practical consequences: `category` is the bank's free-text label only (present on some
issuers, e.g. Chase; absent on others); the classifier runs on `description`; **there is no
pending status** — Sophtron returns `POSTED` for every row, even just-occurred ones, so a
recent purchase appears (as `POSTED`) only once the member is re-scraped (see
[the sync engine](#the-sync-engine)); credit limit is derived only when both balance +
available are present, else manual.

⚠️ **These are hard limits, not gaps to close** — nothing in this list arrives with a different
query, so the features that need them cannot be built from bank data: MCC-first categorization, a
geo-tagged transaction map, a points/miles ledger derived from bank data, pending badges, and
FX-bonus detection. (Each *account* does carry its own `currency`, so a USD/CAD multi-currency
wallet is fine; only cross-currency *FX detection* is out.)

A v3 *read* returns whatever the member's **last job** scraped — passing an earlier
`startDate` never fetches older data. Getting fresh or deeper data requires running a
**job**, which the sync engine now triggers on every sync (see below).

## The mapper

[`bank_fdx_mapper.dart`](../lib/api/bank_fdx_mapper.dart) is the **one** FDX-aware seam —
`BankFdxMapper.account()` / `.transaction()` turn FDX JSON into neutral
`BankAccount`/`BankTransaction` records. It unwraps the `depositAccount`/`depositTransaction`
node, reads `fiAttributes` (a `[{Name,Value}]` list) for things like `institution_id` and
`DueDate`, is null-safe on every field, and keeps the full source JSON in `.raw`. Nothing
downstream knows which aggregator produced the data — swap aggregators by rewriting this
file.

## Stable IDs

Deterministic ids let user overrides survive re-syncs and disconnects.
[`bank_write_repository.dart`](../lib/api/bank_write_repository.dart):

- **Card:** `bank:<institutionId>:<lastFour>:<accountSlug>` (`stableCardId()`). The slug
  (lowercase-alphanumeric of nickname/accountId, ≤16 chars) disambiguates two cards at the
  same bank sharing a last-four.
- **Transaction:** `<stableCardId>:<date>:<cents>:<sha1(normalized description)[0:10]>`
  (`transactionStableId()`) — re-syncs collapse duplicates instead of doubling rows.

Because ids are stable, `card_overrides` (credit limit, custom name, product
identification) re-attach automatically when a card with the same id reappears.

## Per-institution atomic rebuild

`rebuildInstitution()` runs one SQLite transaction per Member: **wipe** the prior
`cards`/`financial_accounts` rows that Member may claim (prefix `bank:<institutionId>:`, and
`cards.member_id` is this Member, unset, or a Member whose connection is gone) and re-insert them,
then **insert** the fetched transactions. `card_overrides` is **never** wiped — that's how
overrides survive. A failure rolls back only that bank; other banks keep their data. After
the rebuild, `mergeManualCardsWithBank()` folds any manually-added card with a matching
`(provider, last_four)` into the synced row.

**Two logins at one bank.** Card ids are per account, so a second login's cards have their own
ids; `cards.member_id` (DB v23) records which login wrote each card, and that login's rebuild,
drop and Disconnect touch only its own cards. The drop pass, when the bank is still linked through
another login, removes only the dropped login's cards and keeps every transaction (a re-link's
cards come back under the same ids with their history). The Cards screen still shows both logins
under one bank section.

**Transactions are date-bounded, not blanket-wiped.** For each account, only rows at or
newer than the oldest row this scrape returned are deleted before re-insert; everything
older is **frozen as a local archive**. This keeps full history from link onward even when
the issuer later serves a shorter window or a light refresh runs (the archive can't be
truncated), and it's safe because `transactions.card_id` has no FK — replacing a card never
cascade-deletes its transactions. An account that returns nothing is left untouched.

## The sync engine

[`bank_sync_engine.dart`](../lib/sync/bank_sync_engine.dart) — `run()` orchestrates a whole
sync:

```mermaid
flowchart TD
  A["resolve Customer (get/create)"] --> B["list Members under Customer"]
  B --> C["settle: wait for waitForMemberId<br/>(post-add propagation window)"]
  C --> D["orphan cleanup (only after first sync)"]
  D --> E["hydrate institution name/logo (v1 lookup, null-cached)"]
  E --> F["dedup re-linked Members (same InstitutionID + same accounts)<br/>· persist connection rows"]
  F --> G["per-Member fan-out, Pool(4)"]
  G --> G2["re-scrape: trigger refresh job + poll<br/>(throttled; MFA/timeout → read last snapshot)"]
  G2 --> H["per-account fan-out, Pool(4): fetch transactions"]
  H --> I["atomic rebuildInstitution (date-bounded) + merge manual cards"]
  I --> J["drop pass (skipped in post-mutation window)"]
  J --> K["catalog: hydrateIfNeeded() + seedLinks() · finish run"]
```

Key behaviors:
- **Bounded fan-out** — `Pool(4)` per member and per account; Sophtron forwards to issuers
  that rate-limit hard.
- **Post-mutation window** — when a sync fires right after `createMember`, the Members index
  can return only the just-touched member for a few seconds. A settle loop (2s × ≤30s) waits
  for the expected id, and the drop pass is **skipped**, so a partial snapshot can't wipe
  good local rows.
- **Orphan cleanup** is gated on `firstSyncCompleted` — on a fresh install the local DB is
  empty by design, so without the gate every Member would look orphaned.
- **Drop pass only on a complete listing** — a bank missing from the Members list loses its
  connection, cards and transactions, so the pass is skipped when the list can't be trusted:
  inside the post-mutation window, or when any listed member couldn't be resolved (malformed
  entry, or institution lookup failed with no stored name). An empty `getMembersV2` body is a
  protocol error, never "no banks"; only a real `[]` drops everything.
- **No name dedup** — members at different `InstitutionID`s are separate logins and all sync,
  even when their bank names match. (A name collapse used to keep only the newest "Chase" /
  "Chase Bank" / "Chase Credit Cards" member, dropping the other login's data every sync.)
- **Refresh-on-sync (re-scrape)** — before reading a member, the engine triggers a standard
  `aggregate` refresh **job** and polls briefly for completion (`_refreshMemberIfDue`), so
  the v3 reads return current data instead of replaying the last job's snapshot. Best-effort:
  on an MFA challenge, timeout, or error it logs and reads the last snapshot (never blocks).
  **Throttled** — a member refreshed (*attempted*) within 15 min is skipped (per-member
  timestamp in `settings`), so repeated pulls stay fast and issuers aren't hammered; the
  throttle counts *attempts*, not just successes, so a slow or MFA-gated member isn't
  re-tried every sync. This is the fix for stale/missing recent activity and short history.
  If the refresh can't even be *started* (the trigger errors or returns no JobID), the read
  still replays the last snapshot, but the connection is recorded `last_sync_status='stale'`
  and `last_synced_at` is left at the last real refresh; the Cards screen shows "Couldn't
  update from <bank> · showing data from …". `stale` is not `failed`: no Reconnect prompt,
  no circuit breaker, and the next refresh that starts clears it
  (`BankSyncEngine.connectionStatusAfterRead`). Until 2026-10 the account Worker allowlisted
  `PUT` on `members/{id}/{job}` (the credential *update*) instead of `POST` (the refresh), so
  every refresh was refused and this read as `ok` for two months.
- **Failed refresh jobs** — a job that *finished* unsuccessfully (no challenge pending) is
  `jobFailed`; a pending MFA challenge is `reauthRequired`. Both flag a member that has synced
  before. A never-synced member (a fresh link) gets **one** automatic retry of a failed job,
  then is flagged `failed` — before 2026-10 it was left silent as an empty card (US Bank,
  when Sophtron's US Bank refresh success rate dropped). Never more than one retry: each is a
  login at the bank. Failures log the job's `LastStatus`/`LastStep`/`ErrorMessage`.
  A pending verification challenge on a never-synced member is spared only for 15 minutes
  after the connection is recorded (`BankSyncEngine.flagChallengeNow`); past that it flags
  Reconnect too. Otherwise a bank that texts a code on every login (US Bank) gets logged into
  on every sync and texts the user each time.
  `bank_connections.created_at` is SQLite `CURRENT_TIMESTAMP` (UTC, no `Z`); read it with
  `parseStoredUtc` (`lib/util/stored_time.dart`), never bare `DateTime.tryParse`, which reads it
  as local time. That mistake kept every connection "fresh" west of UTC: this flag never fired
  and the drop pass was skipped on every sync.
- **No refresh right after a link** — the sync that follows linking a member
  (`waitForMemberId`) reads it without a refresh job: the link job just scraped it, and a
  second login made US Bank text another code, whose stuck job then flagged the fresh link.
- **Transactions in pieces** — each account's window is fetched in ≤90-day pieces, newest
  first, and a piece that times out (the client's 20s limit) is split in half down to 7 days
  (`BankSyncEngine.fetchTransactionsInPieces`). A busy card's two-year first-sync history in
  one request timed out on every retry and synced with zero transactions.
  If an *older* piece then fails (a first sync's pieces drew HTTP 429), the newer pieces are
  kept and the fetch stops; only a failure on the newest piece fails the account.
- **Member auto-dedup (re-links only)** — re-linking the same login leaves a second Member at
  the **same `InstitutionID` with the same accounts**. Two separate logins at one bank also share
  the `InstitutionID`, so the engine compares accounts: a Member whose set of
  `(accountType, last four, account name)` exactly matches a newer Member's is a re-link (not
  `accountId` — Sophtron issues it per Member). The older is skipped locally and, once the first
  sync has completed, `deleteMember`'d at Sophtron. The gate is `firstSyncCompleted` alone — it
  does not wait for the post-mutation window. Accounts that can't be read, are empty, or lack a
  last four never count as a match, so both Members stay. Costs one extra accounts read per
  Member, only when two Members share an `InstitutionID`.
- Per-member status (`ok`/`failed`) lands on `bank_connections`; transient errors (5xx/408/
  429/timeout) preserve the prior status (retried implicitly next sync) rather than showing
  a red ✗.
- Progress is a `Stream<SyncProgressEvent>` ([sync_progress_event.dart](../lib/sync/sync_progress_event.dart))
  the first-sync screen renders as real per-bank progress.

## Sync state & coordination

[`sync_state_repository.dart`](../lib/api/sync_state_repository.dart):

- **Mutex** (`sync_state` table) — every sync path `acquireSyncLock` before running the
  engine. The holder bumps `heartbeat_at` on every
  progress event, so liveness is judged by the heartbeat, not total runtime: a run whose
  heartbeat has lapsed (default 60s, `syncLockLiveness`) is treated as crashed and is
  stealable, while a healthy long sync is never stolen. A 15-min hard cap (`syncLockTtl`)
  backstops a wedged-but-still-beating run. `acquireSyncLock` returns a fencing token (the
  acquire timestamp); `heartbeatSyncLock`/`releaseSyncLock` only touch the row while it
  still carries that token, so a run whose lock was stolen out from under it can't resurrect
  or clear the new holder's lock. When a pull-to-refresh finds the lock held by a *live*
  run, it doesn't fake success — it follows that run to completion (the refresh spinner
  stays up), then refreshes the data providers; if the run goes stale mid-wait it steals the
  lock and runs itself. See `BankSyncNotifier._followRunningSync`.
- **Telemetry** (`sync_runs`) — per-run timing + member/card/tx/error counts + outcome,
  pruned to the last 100. Answers "why did sync take 90s?".
- **Circuit breakers** (`api_circuit_breakers`) — cross-isolate breaker state for external
  APIs (e.g. Google Places): N failures → fast-fail for a cooldown window.

There is no background sync. A sync runs on pull-to-refresh, after a link, and when the app
opens or returns to the foreground with the last sync over 12 hours old
(`HomeScreen._syncBanksIfDue`, after the wallet-restore attempt so a bank sync can't beat a
restore onto a new phone). A `workmanager` 8-hourly tick used to exist behind an `auto_sync`
setting; it was removed on 2026-08-12, having never been reachable (no UI ever set the
setting, and nothing watched its provider). The mutex above still earns its keep: the
link's first sync and a pull-to-refresh can still overlap.

`LinkSyncForegroundService` is not background sync — it holds the foreground notification
so a link *you started* survives you switching apps, including while it waits on an OTP.
