#!/usr/bin/env python3
"""Fail unless assets/catalog/free.json is structurally sound.

Python port of swipewise-backend/swipewise-api/test/schema.test.ts (the backend
repo has no JSON Schema to vendor — its guard is hand-written assertions). It runs
in this repo's CI so a bad bundle fails on the PR that changes it, not only after
the backend repo is pushed. Structural only: counts are not asserted.
"""
import json
import re
import sys
from pathlib import Path

DEFAULT = Path(__file__).resolve().parents[1] / "assets" / "catalog" / "free.json"
ARRAYS = ("card_products", "reward_rules", "reward_rule_exclusions",
          "product_perks", "point_systems")


def is_str(v):
    return isinstance(v, str) and v != ""


def is_num(v):
    return isinstance(v, (int, float)) and not isinstance(v, bool)


def check(catalog) -> list[str]:
    errors = []
    if not isinstance(catalog, dict):
        return ["catalog is not a JSON object"]
    if not (is_str(catalog.get("catalogVersion"))
            and re.fullmatch(r"\d{4}\.\d{2}\.\d{2}", catalog["catalogVersion"])):
        errors.append("catalogVersion must match YYYY.MM.DD")
    if not is_num(catalog.get("dataVersion")):
        errors.append("dataVersion must be a number")
    if catalog.get("schemaVersion") != 1:
        errors.append("schemaVersion must be 1 (a bump must be edited here + coordinated with the app)")
    for key in ARRAYS:
        if not isinstance(catalog.get(key), list) or not catalog[key]:
            errors.append(f"{key} must be a non-empty array")
    if errors:
        return errors

    def rows(key, label_field, required):
        for row in catalog[key]:
            label = f"{key} {row.get(label_field) if isinstance(row, dict) else row!r}"
            if not isinstance(row, dict):
                errors.append(f"{label}: not an object")
                continue
            for field, kind in required.items():
                if kind == "present":
                    ok = field in row
                else:
                    ok = (is_str if kind == "str" else is_num)(row.get(field))
                if not ok:
                    errors.append(f"{label}: bad/missing {field}")

    rows("card_products", "card_product_id", {
        "card_product_id": "str", "display_name": "str", "issuer": "str",
        "annual_fee_usd": "present", "foreign_tx_fee_pct": "present"})
    rows("reward_rules", "rule_id", {
        "rule_id": "str", "card_product_id": "str", "point_system_id": "str",
        "rate": "num", "kind": "str"})
    rows("point_systems", "point_system_id", {
        "point_system_id": "str", "baseline_cent_value": "num"})
    rows("product_perks", "perk_id", {"perk_id": "str", "card_product_id": "str"})
    rows("reward_rule_exclusions", "rule_id", {"rule_id": "str"})
    if errors:
        return errors

    cards = [c["card_product_id"] for c in catalog["card_products"]]
    rules = [r["rule_id"] for r in catalog["reward_rules"]]
    card_set, rule_set = set(cards), set(rules)
    systems = {p["point_system_id"] for p in catalog["point_systems"]}
    if len(set(cards)) != len(cards):
        errors.append("duplicate card_product_id")
    if len(set(rules)) != len(rules):
        errors.append("duplicate rule_id")
    for r in catalog["reward_rules"]:
        if r["card_product_id"] not in card_set:
            errors.append(f"rule {r['rule_id']} -> missing card {r['card_product_id']}")
        if r["point_system_id"] not in systems:
            errors.append(f"rule {r['rule_id']} -> missing point system {r['point_system_id']}")
    for p in catalog["product_perks"]:
        if p["card_product_id"] not in card_set:
            errors.append(f"perk {p['perk_id']} -> missing card {p['card_product_id']}")
    for e in catalog["reward_rule_exclusions"]:
        if e["rule_id"] not in rule_set:
            errors.append(f"exclusion -> missing rule {e['rule_id']}")
    return errors


def main(argv) -> int:
    path = Path(argv[1]) if len(argv) > 1 else DEFAULT
    try:
        errors = check(json.loads(path.read_text()))
    except (OSError, ValueError) as exc:
        errors = [f"cannot read {path}: {exc}"]
    for e in errors[:50]:
        print(f"::error::{e}")
    print(f"{path}: {'FAIL (%d problems)' % len(errors) if errors else 'ok'}")
    return 1 if errors else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
