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

    def test_dangling_references_fail(self):
        self.assertTrue(self.broken(lambda c: c["reward_rules"][0].update(card_product_id="nope")))
        self.assertTrue(self.broken(lambda c: c["reward_rules"][0].update(point_system_id="nope")))
        self.assertTrue(self.broken(lambda c: c["product_perks"][0].update(card_product_id="nope")))
        self.assertTrue(self.broken(lambda c: c["reward_rule_exclusions"][0].update(rule_id="nope")))

    def test_duplicates_schema_version_and_dropped_columns_fail(self):
        self.assertTrue(self.broken(lambda c: c["card_products"].append(c["card_products"][0])))
        self.assertTrue(self.broken(lambda c: c.update(schemaVersion=2)))
        self.assertTrue(self.broken(lambda c: c["card_products"][0].pop("annual_fee_usd")))
        self.assertTrue(self.broken(lambda c: c.update(point_systems=[])))


if __name__ == "__main__":
    unittest.main()
