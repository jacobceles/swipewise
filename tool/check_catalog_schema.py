#!/usr/bin/env python3
"""Fail unless assets/catalog/free.json matches the catalog contract.

The contract is assets/catalog/free.schema.json: the app reads this bundle, so the app
owns its shape, and the catalog producer validates every build against the same file
before publishing. This script validates the bundled copy against it (field names,
types, allowed values) and adds what a schema can't say: no duplicate ids and no
dangling references. Structural only: counts are not asserted.

Standard library only (this repo's Python tools need no installs), so it carries a
small validator for the subset of JSON Schema the contract uses. Any other keyword in
the schema is an error rather than silently ignored.
"""
import json
import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
DEFAULT = ROOT / "assets" / "catalog" / "free.json"
SCHEMA = ROOT / "assets" / "catalog" / "free.schema.json"

ANNOTATIONS = {"$schema", "title", "description"}
KEYWORDS = {"type", "required", "properties", "additionalProperties", "enum", "pattern", "items", "minItems", "minLength"}
TYPES = {
    "object": lambda v: isinstance(v, dict),
    "array": lambda v: isinstance(v, list),
    "string": lambda v: isinstance(v, str),
    "integer": lambda v: isinstance(v, int) and not isinstance(v, bool),
    "number": lambda v: isinstance(v, (int, float)) and not isinstance(v, bool),
    "boolean": lambda v: isinstance(v, bool),
    "null": lambda v: v is None,
}


def validate(value, schema, path="$") -> list[str]:
    """Errors for `value` against `schema` (the subset above); raises on unsupported keywords."""
    unknown = set(schema) - KEYWORDS - ANNOTATIONS
    if unknown:
        raise ValueError(f"schema at {path} uses unsupported keyword(s) {sorted(unknown)}")
    # Type-strict, like JSON Schema: Python's `True == 1` and `1.0 == 1` must not match.
    if "enum" in schema and not any(value == o and type(value) is type(o) for o in schema["enum"]):
        return [f"{path}: {value!r} is not one of {schema['enum']}"]
    if "type" in schema:
        allowed = schema["type"] if isinstance(schema["type"], list) else [schema["type"]]
        if not any(TYPES[t](value) for t in allowed):
            return [f"{path}: expected {' or '.join(allowed)}, got {type(value).__name__}"]
    errors = []
    if isinstance(value, str):
        if len(value) < schema.get("minLength", 0):
            errors.append(f"{path}: must not be empty")
        if "pattern" in schema and not re.search(schema["pattern"], value):
            errors.append(f"{path}: {value!r} does not match {schema['pattern']}")
    if isinstance(value, list):
        if len(value) < schema.get("minItems", 0):
            errors.append(f"{path}: needs at least {schema['minItems']} item(s)")
        if "items" in schema:
            for i, item in enumerate(value):
                errors += validate(item, schema["items"], f"{path}[{i}]")
    if isinstance(value, dict):
        props = schema.get("properties", {})
        errors += [f"{path}: missing {key}" for key in schema.get("required", []) if key not in value]
        if schema.get("additionalProperties") is False:
            errors += [f"{path}: unexpected field {key}" for key in value if key not in props]
        for key, sub in props.items():
            if key in value:
                errors += validate(value[key], sub, f"{path}.{key}")
    return errors


def references(catalog) -> list[str]:
    """Duplicate ids and dangling foreign keys (things a schema can't express)."""
    errors = []
    cards = [c["card_product_id"] for c in catalog["card_products"]]
    rules = [r["rule_id"] for r in catalog["reward_rules"]]
    groups = [b["id"] for b in catalog["bonus_selections"]]
    card_set, rule_set, group_set = set(cards), set(rules), set(groups)
    systems = {p["point_system_id"] for p in catalog["point_systems"]}
    points = [p["point_system_id"] for p in catalog["point_systems"]]
    perks = [(p["card_product_id"], p["perk_id"]) for p in catalog["product_perks"]]
    # Each of these is a PRIMARY KEY on the device: a duplicate aborts the catalog import.
    for name, ids in (("card_product_id", cards), ("rule_id", rules), ("bonus_selections id", groups),
                      ("point_system_id", points), ("product_perks (card_product_id, perk_id)", perks)):
        if len(set(ids)) != len(ids):
            errors.append(f"duplicate {name}")
    for r in catalog["reward_rules"]:
        if r["card_product_id"] not in card_set:
            errors.append(f"rule {r['rule_id']} -> missing card {r['card_product_id']}")
        if r["point_system_id"] not in systems:
            errors.append(f"rule {r['rule_id']} -> missing point system {r['point_system_id']}")
        if r["selection_group"] is not None and r["selection_group"] not in group_set:
            errors.append(f"rule {r['rule_id']} -> missing selection group {r['selection_group']}")
    for p in catalog["product_perks"]:
        if p["card_product_id"] not in card_set:
            errors.append(f"perk {p['perk_id']} -> missing card {p['card_product_id']}")
    for e in catalog["reward_rule_exclusions"]:
        if e["rule_id"] not in rule_set:
            errors.append(f"exclusion -> missing rule {e['rule_id']}")
    for b in catalog["bonus_selections"]:
        if b["card_product_id"] not in card_set:
            errors.append(f"bonus selection {b['id']} -> missing card {b['card_product_id']}")
    return errors


def check(catalog, schema=None) -> list[str]:
    schema = schema if schema is not None else json.loads(SCHEMA.read_text())
    errors = validate(catalog, schema)
    # References need a structurally valid catalog; report those first.
    return errors or references(catalog)


def main(argv) -> int:
    path = Path(argv[1]) if len(argv) > 1 else DEFAULT
    try:
        errors = check(json.loads(path.read_text()))
    except (OSError, ValueError) as exc:
        errors = [f"cannot check {path}: {exc}"]
    for e in errors[:50]:
        print(f"::error::{e}")
    print(f"{path}: {'FAIL (%d problems)' % len(errors) if errors else 'ok'}")
    return 1 if errors else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
