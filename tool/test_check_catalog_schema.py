import copy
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
        self.assertFails(lambda c: c["product_perks"][0].update(card_product_id="nope"), "missing card nope")
        self.assertFails(lambda c: c["reward_rule_exclusions"][0].update(rule_id="nope"), "missing rule nope")

    def test_duplicates_schema_version_and_dropped_columns_fail(self):
        self.assertFails(lambda c: c["card_products"].append(c["card_products"][0]), "duplicate card_product_id")
        self.assertFails(lambda c: c["reward_rules"].append(c["reward_rules"][0]), "duplicate rule_id")
        self.assertFails(lambda c: c.update(schemaVersion=2), "schemaVersion must be 1")
        self.assertFails(lambda c: c["card_products"][0].pop("annual_fee_usd"), "annual_fee_usd")
        self.assertFails(lambda c: c.update(point_systems=[]), "point_systems must be a non-empty array")

    def test_bad_versions_and_non_objects_fail(self):
        self.assertFails(lambda c: c.update(catalogVersion="2026-01-01"), "catalogVersion")
        self.assertFails(lambda c: c.update(dataVersion="1"), "dataVersion")
        self.assertEqual(schema.check([]), ["catalog is not a JSON object"])


if __name__ == "__main__":
    unittest.main()
