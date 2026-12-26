import contextlib
import copy
import io
import json
import unittest
from pathlib import Path

import check_catalog_schema as schema

COMMITTED = Path(__file__).resolve().parents[1] / "assets/catalog/free.json"


class CatalogSchemaTest(unittest.TestCase):
    def setUp(self):
        self.catalog = json.loads(COMMITTED.read_text())

    def test_committed_catalog_is_valid(self):
        self.assertEqual(schema.check(self.catalog), [])

    def broken(self, mutate):
        c = copy.deepcopy(self.catalog)
        mutate(c)
        return schema.check(c)

    def assertFails(self, mutate, fragment):
        errors = self.broken(mutate)
        self.assertTrue(any(fragment in e for e in errors), (fragment, errors))

    def test_dangling_references_fail(self):
        self.assertFails(lambda c: c["reward_rules"][0].update(card_product_id="nope"), "missing card nope")
        self.assertFails(lambda c: c["reward_rules"][0].update(point_system_id="nope"), "missing point system nope")
        self.assertFails(lambda c: c["reward_rules"][0].update(selection_group="nope"), "missing selection group nope")
        self.assertFails(lambda c: c["product_perks"][0].update(card_product_id="nope"), "missing card nope")
        self.assertFails(lambda c: c["reward_rule_exclusions"][0].update(rule_id="nope"), "missing rule nope")
        self.assertFails(lambda c: c["bonus_selections"][0].update(card_product_id="nope"), "missing card nope")

    def test_duplicates_fail(self):
        self.assertFails(lambda c: c["card_products"].append(c["card_products"][0]), "duplicate card_product_id")
        self.assertFails(lambda c: c["reward_rules"].append(c["reward_rules"][0]), "duplicate rule_id")
        self.assertFails(lambda c: c["bonus_selections"].append(c["bonus_selections"][0]), "duplicate bonus_selections id")
        self.assertFails(lambda c: c["point_systems"].append(c["point_systems"][0]), "duplicate point_system_id")
        self.assertFails(lambda c: c["product_perks"].append(c["product_perks"][0]), "duplicate product_perks")

    def test_contract_rejects_shape_changes(self):
        self.assertFails(lambda c: c.update(schemaVersion=2), "schemaVersion: 2 is not one of [1]")
        self.assertFails(lambda c: c["card_products"][0].pop("annual_fee_usd"), "missing annual_fee_usd")
        self.assertFails(lambda c: c["card_products"][0].update(surprise=1), "unexpected field surprise")
        self.assertFails(lambda c: c.update(new_table=[]), "unexpected field new_table")
        self.assertFails(lambda c: c.pop("bonus_selections"), "missing bonus_selections")
        self.assertFails(lambda c: c["reward_rules"][0].update(kind="mystery"), "'mystery' is not one of")
        self.assertFails(lambda c: c["reward_rules"][0].update(rate="2"), "rate: expected number")
        self.assertFails(lambda c: c["point_systems"][0].update(reviewed_at="yesterday"), "does not match")
        self.assertFails(lambda c: c["card_products"][0].update(display_name=""), "must not be empty")
        self.assertFails(lambda c: c.update(point_systems=[]), "needs at least 1 item")

    def test_fields_the_app_does_not_read_are_optional_but_typed(self):
        def without(c):
            c.pop("vocabSha256", None)
            for p in c["point_systems"]:
                p.pop("reviewed_at", None)
        self.assertEqual(self.broken(without), [])
        self.assertFails(lambda c: c.update(vocabSha256="abc"), "vocabSha256: 'abc' does not match")
        self.assertFails(lambda c: c.update(vocabSha256=None), "vocabSha256: expected string")
        self.assertFails(lambda c: c["point_systems"][0].update(reviewed_at=20260101), "reviewed_at: expected string")

    def test_a_card_without_art_is_allowed(self):
        # The producer emits image_url: null when it has no art; the app falls back to a gradient.
        self.assertEqual(self.broken(lambda c: c["card_products"][0].update(image_url=None)), [])

    def test_values_the_producer_can_emit_are_allowed(self):
        self.assertEqual(self.broken(lambda c: c["reward_rules"][0].update(cap_period="lifetime")), [])
        self.assertEqual(self.broken(lambda c: c["product_perks"][0].update(description=None)), [])
        # A perk without a kind would be hidden in the app, so it must fail loudly instead.
        self.assertFails(lambda c: c["product_perks"][0].update(kind=None), "product_perks[0].kind")
        self.assertEqual(self.broken(lambda c: c["bonus_selections"][0].update(period="year")), [])

    def test_bad_versions_and_non_objects_fail(self):
        self.assertFails(lambda c: c.update(catalogVersion="2026-01-01"), "catalogVersion")
        self.assertFails(lambda c: c.update(dataVersion="1"), "dataVersion: expected integer")
        self.assertEqual(schema.check([]), ["$: expected object, got list"])


class ValidatorTest(unittest.TestCase):
    def test_unsupported_keyword_is_an_error_not_ignored(self):
        with self.assertRaises(ValueError):
            schema.validate(1, {"type": "integer", "maximum": 0})

    def test_enums_are_type_strict(self):
        # Python says True == 1 and 1.0 == 1; JSON Schema (and the Dart loader) do not.
        self.assertTrue(schema.validate(True, {"enum": [0, 1]}))
        self.assertTrue(schema.validate(1.0, {"enum": [1]}))
        self.assertEqual(schema.validate(1, {"enum": [0, 1]}), [])

    def test_booleans_are_not_numbers(self):
        self.assertTrue(schema.validate(True, {"type": "number"}))
        self.assertEqual(schema.validate(2, {"type": "number"}), [])
        self.assertEqual(schema.validate(None, {"type": ["string", "null"]}), [])

    def test_cli_exit_codes(self):
        # Output captured: a "::error::" line would show as a GitHub Actions annotation.
        with contextlib.redirect_stdout(io.StringIO()) as out:
            self.assertEqual(schema.main(["x", str(COMMITTED)]), 0)
            self.assertEqual(schema.main(["x", "/nonexistent/free.json"]), 1)
        self.assertIn("::error::cannot check", out.getvalue())


if __name__ == "__main__":
    unittest.main()
