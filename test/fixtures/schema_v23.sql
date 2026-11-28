CREATE TABLE active_geofences (
        geofence_id TEXT PRIMARY KEY,
        merchant_id TEXT NOT NULL,
        name TEXT NOT NULL,
        category TEXT,
        lat REAL NOT NULL,
        lng REAL NOT NULL,
        radius_m INTEGER NOT NULL,
        dwell_seconds INTEGER NOT NULL,
        registered_at INTEGER NOT NULL
      );

CREATE TABLE api_circuit_breakers (
        service TEXT PRIMARY KEY,
        failure_count INTEGER NOT NULL DEFAULT 0,
        opened_until INTEGER,
        last_failure_at INTEGER
      );

CREATE TABLE bank_connections (
        user_institution_id TEXT NOT NULL,
        user_id TEXT NOT NULL,
        member_id TEXT,
        institution_id TEXT,
        institution_name TEXT,
        institution_logo TEXT,
        last_synced_at TEXT,
        last_sync_status TEXT,
        last_sync_error TEXT,
        created_at TEXT DEFAULT CURRENT_TIMESTAMP,
        PRIMARY KEY (user_institution_id, user_id),
        FOREIGN KEY (user_id) REFERENCES users (id) ON DELETE CASCADE
      );

CREATE TABLE bonus_selection_groups (
      group_id TEXT PRIMARY KEY,
      card_product_id TEXT NOT NULL REFERENCES card_products(card_product_id),
      -- How many of the group's categories earn the bonus at once.
      choose INTEGER,
      -- 'user_choice' (the cardholder picks) | 'automatic' (the issuer picks
      -- from spend, which the app cannot see).
      mode TEXT,
      -- 'month' | 'quarter' | 'year' | NULL — how often the pick can change.
      period TEXT
    );

CREATE TABLE boundary_geofence (
        id INTEGER PRIMARY KEY CHECK (id = 1),
        geofence_id TEXT NOT NULL,
        center_lat REAL NOT NULL,
        center_lng REAL NOT NULL,
        radius_m INTEGER NOT NULL,
        registered_at INTEGER NOT NULL
      );

CREATE TABLE card_links (
        user_id TEXT NOT NULL,
        card_id TEXT NOT NULL,
        card_product_id TEXT NOT NULL,
        source TEXT NOT NULL,
        confidence REAL,
        linked_at TEXT DEFAULT CURRENT_TIMESTAMP,
        PRIMARY KEY (user_id, card_id),
        FOREIGN KEY (user_id) REFERENCES users (id) ON DELETE CASCADE
      );

CREATE TABLE card_overrides (
        card_id TEXT NOT NULL,
        user_id TEXT NOT NULL,
        manual_credit_limit REAL,
        custom_name TEXT,
        product_identification TEXT,
        identification_source TEXT,
        due_day INTEGER,
        -- Per-card reminder overrides (N12). NULL = inherit the global setting:
        -- `reminder_enabled` NULL means "follow the master toggle", and
        -- `reminder_lead_days` NULL means "use the default lead time". Storing
        -- them here (not on `cards`) keeps them safe from the sync rebuild,
        -- which replaces `cards` wholesale.
        reminder_enabled INTEGER,
        reminder_lead_days INTEGER,
        updated_at TEXT DEFAULT CURRENT_TIMESTAMP,
        PRIMARY KEY (card_id, user_id),
        FOREIGN KEY (user_id) REFERENCES users (id) ON DELETE CASCADE
      );

CREATE TABLE card_products (
        card_product_id TEXT PRIMARY KEY,
        issuer TEXT NOT NULL,
        display_name TEXT NOT NULL,
        network TEXT,
        annual_fee_usd REAL,
        -- NOT NULL, so "never captured" is carried as a NEGATIVE sentinel
        -- written by CatalogLoader rather than NULL — this table has two FK
        -- dependents and dropping NOT NULL would mean a rebuild. 0.0 means the
        -- card genuinely charges nothing; < 0 means unknown. No real fee is
        -- negative. See CatalogLoader._markUnknownFxFee.
        foreign_tx_fee_pct REAL NOT NULL DEFAULT 0.0,
        image_url TEXT,
        catalog_version TEXT NOT NULL,
        retired_at TEXT,
        -- NULL means US/USD: catalogs published before Canada carried neither
        -- column, and every card in them was American.
        country TEXT,
        currency TEXT
      );

CREATE TABLE cards (
        id TEXT PRIMARY KEY,
        user_id TEXT NOT NULL,
        source TEXT NOT NULL,
        provider TEXT,
        name TEXT NOT NULL,
        last_four TEXT,
        account_slug TEXT,
        institution_id TEXT,
        network TEXT,
        image_url TEXT,
        institution_logo TEXT,
        account_type TEXT,
        sub_type TEXT,
        originated_manual INTEGER NOT NULL DEFAULT 0,
        created_at TEXT DEFAULT CURRENT_TIMESTAMP,
        member_id TEXT,
        FOREIGN KEY (user_id) REFERENCES users (id) ON DELETE CASCADE
      );

CREATE TABLE categories (
        id TEXT PRIMARY KEY,
        name TEXT NOT NULL,
        icon_id TEXT,
        synced_at TEXT DEFAULT CURRENT_TIMESTAMP
      );

CREATE TABLE category_notification_cooldown (
        category TEXT PRIMARY KEY,
        last_notified_at INTEGER NOT NULL
      );

CREATE TABLE financial_accounts (
        id TEXT PRIMARY KEY,
        user_id TEXT NOT NULL,
        linked_card_id TEXT,
        bank_name TEXT,
        mask TEXT,
        balance_available REAL,
        balance_current REAL,
        balance_limit REAL,
        raw_json TEXT,
        synced_at TEXT DEFAULT CURRENT_TIMESTAMP,
        FOREIGN KEY (user_id) REFERENCES users (id) ON DELETE CASCADE,
        FOREIGN KEY (linked_card_id) REFERENCES cards (id) ON DELETE CASCADE
      );

CREATE TABLE institutions_cache (
        institution_id TEXT PRIMARY KEY,
        name TEXT NOT NULL,
        logo TEXT,
        last_seen_at TEXT DEFAULT CURRENT_TIMESTAMP
      );

CREATE TABLE merchant_notification_cooldown (
        merchant_id TEXT PRIMARY KEY,
        last_notified_at INTEGER NOT NULL
      );

CREATE TABLE merchant_search_cache (
      cell_id TEXT NOT NULL,
      query_key TEXT NOT NULL,
      center_lat REAL NOT NULL,
      center_lng REAL NOT NULL,
      covered_m REAL NOT NULL,
      partial INTEGER NOT NULL,
      merchants_json TEXT NOT NULL,
      fetched_at INTEGER NOT NULL,
      last_accessed_at INTEGER NOT NULL,
      PRIMARY KEY (cell_id, query_key, center_lat, center_lng)
    );

CREATE TABLE merchant_tile_cache (
        cell_id TEXT NOT NULL,
        merchant_id TEXT NOT NULL,
        name TEXT NOT NULL,
        category TEXT,
        foursquare_category_id TEXT,
        business_status TEXT,
        lat REAL NOT NULL,
        lng REAL NOT NULL,
        fetched_at INTEGER NOT NULL,
        last_accessed_at INTEGER NOT NULL,
        center_lat REAL,
        center_lng REAL,
        covered_m REAL,
        PRIMARY KEY (cell_id, merchant_id)
      );

CREATE TABLE muted_merchants (
      merchant_id TEXT PRIMARY KEY,
      name TEXT NOT NULL,
      muted_at INTEGER NOT NULL
    );

CREATE TABLE point_systems (
        point_system_id TEXT PRIMARY KEY,
        display_name TEXT NOT NULL,
        baseline_cent_value REAL NOT NULL,
        valuation_source TEXT,
        valuation_updated_at TEXT,
        -- Which currency `baseline_cent_value` is denominated in. NULL = USD.
        -- Values are NOT converted between currencies — see the ranking note in
        -- reward_engine.dart.
        currency TEXT,
        -- 'cash' | 'points' | 'miles' | 'other' (v20). NULL on catalogs
        -- published before the engine sent it: see rewardCurrencyLabel.
        unit TEXT
      );

CREATE TABLE product_perks (
        card_product_id TEXT NOT NULL REFERENCES card_products(card_product_id),
        perk_id TEXT NOT NULL,
        kind TEXT,
        title TEXT,
        description TEXT,
        frequency TEXT,
        value_estimate REAL,
        calendar_max_year_amount REAL,
        how_to_earn TEXT,
        image_uri TEXT,
        redemption_url TEXT,
        PRIMARY KEY (card_product_id, perk_id)
      );

CREATE TABLE reward_rule_exclusions (
        rule_id TEXT NOT NULL REFERENCES reward_rules(rule_id),
        brand TEXT NOT NULL,
        PRIMARY KEY (rule_id, brand)
      );

CREATE TABLE reward_rules (
        rule_id TEXT PRIMARY KEY,
        card_product_id TEXT NOT NULL REFERENCES card_products(card_product_id),
        kind TEXT NOT NULL,
        category TEXT,
        brand TEXT,
        rate REAL NOT NULL,
        point_system_id TEXT NOT NULL REFERENCES point_systems(point_system_id),
        valid_from TEXT,
        valid_to TEXT,
        rotation_year INTEGER,
        rotation_quarter INTEGER,
        requires_activation INTEGER NOT NULL DEFAULT 0,
        cap_spend_amount_usd REAL,
        cap_period TEXT,
        cap_group TEXT,
        notes TEXT,
        earn_constraint TEXT,
        excluded_categories TEXT,
        selection_group TEXT
      );

CREATE TABLE rotating_activations (
        user_id TEXT NOT NULL,
        card_id TEXT NOT NULL,
        rotation_year INTEGER NOT NULL,
        rotation_quarter INTEGER NOT NULL,
        activated_at TEXT,
        PRIMARY KEY (user_id, card_id, rotation_year, rotation_quarter),
        FOREIGN KEY (user_id) REFERENCES users (id) ON DELETE CASCADE
      );

CREATE TABLE settings (
        user_id TEXT NOT NULL,
        key TEXT NOT NULL,
        value TEXT,
        PRIMARY KEY (user_id, key),
        FOREIGN KEY (user_id) REFERENCES users (id) ON DELETE CASCADE
      );

CREATE TABLE store_picks (
      merchant_id TEXT PRIMARY KEY,
      picked_at INTEGER NOT NULL
    );

CREATE TABLE sync_runs (
        run_id TEXT PRIMARY KEY,
        user_id TEXT NOT NULL,
        trigger TEXT NOT NULL,
        started_at INTEGER NOT NULL,
        ended_at INTEGER,
        member_count INTEGER,
        card_count INTEGER,
        tx_count INTEGER,
        error_count INTEGER,
        outcome TEXT,
        members_json TEXT,
        FOREIGN KEY (user_id) REFERENCES users (id) ON DELETE CASCADE
      );

CREATE TABLE sync_state (
        user_id TEXT PRIMARY KEY,
        acquired_at INTEGER NOT NULL,
        heartbeat_at INTEGER NOT NULL,
        holder TEXT NOT NULL,
        FOREIGN KEY (user_id) REFERENCES users (id) ON DELETE CASCADE
      );

CREATE TABLE transactions (
        id TEXT NOT NULL,
        user_id TEXT NOT NULL,
        posted_at TEXT,
        created_at TEXT,
        name TEXT,
        merchant TEXT,
        category TEXT,
        reward_category TEXT,
        category_id TEXT,
        brand_id TEXT,
        type TEXT,
        amount REAL,
        currency TEXT,
        rewards_earned REAL,
        reward_multiplier REAL,
        card TEXT,
        card_id TEXT,
        card_last_four TEXT,
        status TEXT DEFAULT 'POSTED',
        raw_json TEXT,
        first_seen_at TEXT DEFAULT CURRENT_TIMESTAMP,
        last_seen_at TEXT DEFAULT CURRENT_TIMESTAMP,
        PRIMARY KEY (id, user_id),
        FOREIGN KEY (user_id) REFERENCES users (id) ON DELETE CASCADE
      );

CREATE TABLE user_bonus_selections (
      group_id TEXT NOT NULL,
      card_product_id TEXT NOT NULL,
      category TEXT NOT NULL,
      chosen_at TEXT,
      PRIMARY KEY (group_id, category)
    );

CREATE TABLE users (
        id TEXT PRIMARY KEY,
        identifier TEXT NOT NULL,
        email TEXT,
        bank_customer_id TEXT,
        first_sync_completed_at TEXT,
        auth_time INTEGER
      );

CREATE INDEX idx_active_geofences_merchant ON active_geofences(merchant_id);

CREATE INDEX idx_card_overrides_user ON card_overrides(user_id);

CREATE INDEX idx_cards_institution ON cards(institution_id);

CREATE INDEX idx_cards_user ON cards(user_id);

CREATE INDEX idx_rules_brand ON reward_rules(brand);

CREATE INDEX idx_rules_category ON reward_rules(category);

CREATE INDEX idx_rules_product ON reward_rules(card_product_id);

CREATE INDEX idx_rules_rotation ON reward_rules(rotation_year, rotation_quarter);

CREATE INDEX idx_sync_runs_user_started ON sync_runs(user_id, started_at DESC);

CREATE INDEX idx_tile_cache_accessed ON merchant_tile_cache(last_accessed_at);

CREATE INDEX idx_tile_cache_fetched ON merchant_tile_cache(fetched_at);

CREATE INDEX idx_tx_brand ON transactions(brand_id);

CREATE INDEX idx_tx_card ON transactions(card_id);

CREATE INDEX idx_tx_category_id ON transactions(category_id);

CREATE INDEX idx_tx_user_posted ON transactions(user_id, posted_at DESC);
