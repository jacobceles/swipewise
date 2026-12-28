# Database

Local SQLite (`swipewise.db`), defined in
[`database_helper.dart`](../lib/api/database_helper.dart) — `_onCreate` builds the full
schema for fresh installs, `_onUpgrade` migrates existing installs version-to-version, with
`PRAGMA foreign_keys = ON`. All user-scoped tables cascade-delete from `users`.

## Core relationships

```mermaid
erDiagram
  users ||--o{ cards : has
  users ||--o{ transactions : has
  users ||--o{ card_overrides : has
  users ||--o{ card_links : has
  users ||--o{ rotating_activations : has
  cards ||--o{ financial_accounts : "balances"
  cards }o..o{ card_overrides : "stable-id (no FK)"
  cards }o..o{ card_links : "stable-id (no FK)"
  card_links }o--|| card_products : "binds to (catalog)"
  card_products ||--o{ reward_rules : "earn rules"
  card_products ||--o{ product_perks : perks
  reward_rules ||--o{ reward_rule_exclusions : "brand carve-outs"
  reward_rules }o--|| point_systems : "currency"
  bank_connections }o..|| institutions_cache : "logical"
```

The **catalog** tables (`point_systems`, `card_products`, `reward_rules`,
`reward_rule_exclusions`, `product_perks`) are **global** — no user FK; hydrated from the
catalog build fetched from the catalog API. A user's synced `cards` reach them through one
`card_links` binding.

## Domains

### Identity & sync
| Table | Purpose | Key columns |
|---|---|---|
| `users` | account root; email is recovery key | `id` PK, `identifier`, `email`, `bank_customer_id`, `first_sync_completed_at` |
| `bank_connections` | one row per linked bank (Sophtron Member) | PK `(user_institution_id, user_id)`, `member_id`, `institution_id`, `last_sync_status` |
| `institutions_cache` | bank name/logo, never wiped by sync (orphan tx keep their label); cleared on sign-out | `institution_id` PK, `name`, `logo` |
| `sync_state` | cross-isolate sync mutex (heartbeat-based liveness) | `user_id` PK, `acquired_at`, `heartbeat_at`, `holder` |
| `sync_runs` | per-run diagnostics (pruned to last 100) | `run_id` PK, `trigger`, counts, `outcome` |
| `api_circuit_breakers` | breaker state for external APIs | `service` PK, `failure_count`, `opened_until` |

### Cards & spend
| Table | Purpose | Key columns |
|---|---|---|
| `cards` | per-card metadata; id = `bank:<inst>:<last4>:<slug>` (or manual) | `id` PK, `source`, `provider`, `name`, `last_four`, `institution_id`, `image_url`, `member_id` (owning bank login, v23) |
| `card_overrides` | user edits that **survive sync wipes** (no FK to cards) | PK `(card_id, user_id)`, `manual_credit_limit`, `custom_name`, `product_identification` |
| `financial_accounts` | balance snapshot; full FDX payload in `raw_json` | `id` PK, `linked_card_id`, `balance_current/available/limit` |
| `transactions` | spend history, deduped by stable id | PK `(id, user_id)`, see below |

**`transactions` — the two category columns** (this is the important one):

| Column | Role |
|---|---|
| `category` | **display only** — the bank's free-text label ("Food & Drink"), or the classifier's human label as fallback. Never parsed back to an enum. |
| `reward_category` | **canonical** `RewardCategory.name` ("onlineGrocery"), written by the classifier for every debit. The engine/ranker + insights key on this; matches `reward_rules.category` in the catalog. |
| `brand_id` | free-form slug from `brands.json` — **no FK** (the registry is the source of truth; FKs only caught ordering bugs). |
| `type` | `DEBIT` (spend) / `CREDIT` (payment/refund). Amounts stored as ABS magnitude; direction is here. |

`transactions.id` = hash of `(card_id, date, cents, normalized-description)` so re-syncs
collapse duplicates. See [sophtron.md](sophtron.md#stable-ids).

### Rewards — the catalog (global, no user FK)

Hydrated from the `catalog.json` build (fetched from the catalog API) by `CatalogLoader`. Same
for every user; survives user-scoped wipes. See [reward-catalog.md](reward-catalog.md).

| Table | Purpose | Key columns |
|---|---|---|
| `point_systems` | a points/miles currency + its cents-per-point valuation | `point_system_id` PK, `display_name`, `baseline_cent_value`, `valuation_source`, `valuation_updated_at`, `currency` (NULL = USD; CAD values are compared numerically, never FX-converted), `unit` (`cash`/`points`/`miles`/`other`, display only — "5%" vs "5x miles"; NULL on catalogs before v20, guessed from the id) |
| `card_products` | the issuer's marketed card | `card_product_id` PK, `issuer`, `display_name`, `network`, `annual_fee_usd`, `foreign_tx_fee_pct`, `image_url`, `catalog_version`, `retired_at`, `country`, `currency` (both NULL on pre-Canada catalogs, read as US/USD), `version_note` (which version of a card with two; NULL for all others) |
| `reward_rules` | one polymorphic earn rule per row | `rule_id` PK, `card_product_id`→products, `kind`, `category`, `brand`, `rate`, `point_system_id`→point_systems, `valid_from/to`, `rotation_year/quarter`, `requires_activation`, `cap_spend_amount_usd`, `cap_period`, `cap_group`, `notes`, `excluded_categories` (JSON array of RewardCategory names the rule does *not* extend to via the travel- or gas-superset match — e.g. Costco's `travel` excludes `transit`, or a `gas` rule excludes `evCharging`; added in schema v5) |
| `reward_rule_exclusions` | brand carve-outs for a rule | PK `(rule_id→reward_rules, brand)` |
| `product_perks` | card benefits/credits (replaces `card_perks`) | PK `(card_product_id→products, perk_id)`, `kind`, `title`, `description`, `frequency`, `value_estimate`, `calendar_max_year_amount`, `how_to_earn`, `image_uri`, `redemption_url` |

`reward_rules.kind` is the discriminator (`baseline`/`category`/`brand`/`rotating`/`promo`/
`partner_portal`). The `baseline` rule is the explicit "all other purchases" floor the
ranker keys off; `category`/`brand`/`exclusions` reference the slug vocabularies (see below).

### Rewards — user-side bindings

| Table | Purpose | Key columns |
|---|---|---|
| `card_links` | binds a synced `cards.id` → a catalog `card_product_id` | PK `(user_id, card_id)`, `card_product_id`, `source` (`user_confirmed`/`heuristic`/`preconfirmed`), `confidence`, `linked_at` |
| `rotating_activations` | per-user, per-quarter rotating-bonus enrollment (persisted, but **currently dormant** — there's no activation toggle, so the ranker assumes activated and doesn't consult this; see reward-catalog.md) | PK `(user_id, card_id, rotation_year, rotation_quarter)`, `activated_at` |

`card_links`/`rotating_activations` carry **no FK on `card_id`** (only on `user_id`), so —
like `card_overrides` — they survive the per-institution wipe and re-attach when a card with
the same stable id reappears. A user's card reaches its rewards/perks through its one
`card_links` row.

### Bank offers

Read from the bank's own page and kept by `OfferRepository` (`lib/offers/`). Apart from
`bank_connections`, whose sync drops every connection it doesn't know.

| Table | Purpose | Key columns |
|---|---|---|
| `offer_connections` | one row per login at a bank; kept after a disconnect. `connection_id` is the bank's id, with `:` and a random end for a second login | PK `(user_id, connection_id)`, `profile` (this phone's WebView profile), `disconnected_at`, `last_synced_at`, `last_outcome` |
| `offer_bank_cards` | the bank's cards and the wallet card each is | PK `(user_id, connection_id, bank_card_id)`, `bank_card_id` = hash of the bank's id, or `*` and the wallet card's id where the person said which cards a login has, `card_id`, `matched_by` |
| `bank_offers` | one row per offer, however many cards have it | PK `(user_id, connection_id, offer_id)` |
| `bank_offer_status` | the offer on one card | PK `(user_id, connection_id, offer_id, bank_card_id)`, `state` (`available`/`added`/`failed`/`used`); `bank_card_id` is `*` when the bank has one list for all eligible cards |
| `offer_copies` | a login's earlier lists as JSON, to go back to when a bank's page was read wrongly; not backed up | PK `(user_id, connection_id, synced_at)` |

They have no FKs between them: `reassignUserId` moves one table at a time with foreign keys on, and a
composite key holding `user_id` would refuse it.

### Who may write account data

Only the account that is on the phone. Tables with a `user_id` get this from their foreign key: after a
sign-out SQLite refuses a late write. `merchant_search_cache`, `muted_merchants`, `store_picks`,
`user_bonus_selections` and `institutions_cache` have none, so they are written only through
`DatabaseHelper.writeAs(userId, …)`, which checks the owner in the write's own transaction. Native has
its own gate: the account epoch and the mirrored user.

When a guest signs in, `reassignUserId` gives their rows to the account. A tap from a screen that still
knows the guest's id is then written for that account: `writeAs` remembers the rename until the next
sign-out. It returns whether it wrote, and only then may a screen say "saved".

### How an account leaves the phone

Sign-out and account deletion are one sequence (`AuthNotifier._leave`), one at a time. A sign-in waits for it.

1. Nobody is signed in any more, so no new account work starts.
2. Bank sync stops at its next request (`SessionEnded`), with every bank as it was or done. Running work is
   waited for: 10 s at sign-out, 40 s at deletion.
3. Deletion only: the server's data, then the Firebase account.
4. `wipeAccount` empties the wallet in one transaction.
5. `checkStatus` finds no account, so it clears native alerts, reminders and the Google session (5 s each at
   most, a failure is only logged), then creates a new guest.

| It ends early | What is gone | On this phone | Trying again |
|---|---|---|---|
| Sign-out: work still runs after 10 s | – | goes on; late writes are refused | – |
| The wipe fails at sign-out | nothing | the whole account, still signed in | does it all |
| Killed before step 4 | nothing (deletion: maybe the online data) | the whole account | does it all |
| Killed after step 4 | the wallet | the next start does step 5 | not needed |
| Deletion: the fresh sign-in, running work or the server fails | nothing known | the whole account, still signed in | does it all |
| Deletion: Firebase fails | the online data | the whole account, backup off | deletes the rest |
| Deletion: Firebase deletes only after the 30 s limit | everything online | the wallet, without a session | signing out clears it |
| Step 5 can't create the guest | the wallet | nobody, until the next start or sign-in | not needed |
| Deletion: the wipe fails, or killed just before it | everything online | the wallet, without a session | signing out clears it |

### Nearby / geofence
| Table | Purpose |
|---|---|
| `merchant_search_cache` | Google Places results per grid cell and query, with the circle each search covered (`TileCache`); disposable |
| `merchant_notification_cooldown` | per-merchant notify throttle (6h) |
| `category_notification_cooldown` | per-category notify throttle (30 min) |

Geofence state is **not** in SQLite. Registered fences live
in the OS via `GeofencingClient`, and their metadata (merchant options, geometry, dwell
seconds) is JSON in Android SharedPreferences — see `GeofenceMetadataStore.kt`. The only
trace in this database is `settings.geofence_last_register` (`lat,lng,timestamp`). The
`active_geofences` / `boundary_geofence` tables older builds created (never written) are
dropped in v24.

See [nearby.md](nearby.md).

## Two deliberate "no FK" choices

1. **`card_overrides` → `cards`** has no FK. Overrides (credit limit, rename, product id)
   must survive the per-institution wipe-and-reinsert, and re-attach when the card's stable
   id reappears. A FK would delete them on every sync.
2. **`*.brand_id`** is free-form text. The brand registry (`brands.json`) is the single
   source of truth and only ever produces slugs it defines, so a FK would only catch our own
   seeding-order bugs.

## Migrations

The app is past internal-testing first-install, so schema changes must be **migrated**, not
just folded into `_onCreate`: bump the `version` in `_initDatabase` and add an
`if (oldVersion < N)` block to `_onUpgrade` (running in order, so a tester N versions behind
replays each block), **and** mirror the same change into `_onCreate` so fresh installs reach
the same end state. The catalog cutover shipped as the `v2` block — it created the catalog
tables (`_createCatalogTables`) and dropped the dead seed tables (`wallet_rewards`,
`card_perks`). A purely local dev DB can still be reset by reinstalling (see
[setup.md](setup.md#local-data)).
