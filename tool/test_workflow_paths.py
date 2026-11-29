"""Every test file or directory a CI workflow names must exist.

A workflow that lists a deleted test fails CI only after the push; this catches
it locally (quality-check runs tool tests) before then.
"""

import re
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
WORKFLOWS = ROOT / ".github" / "workflows"
PATH_RE = re.compile(r"(?<![\w/.-])((?:integration_test|test)/[\w/.-]*)")


def referenced_test_paths(text: str) -> set[str]:
    return {m.rstrip("/").rstrip(".") for m in PATH_RE.findall(text)}


class WorkflowTestPathsTest(unittest.TestCase):
    def test_finds_paths(self):
        text = "flutter test \\\n  test/nearby/ \\\n  test/screens/a_test.dart"
        self.assertEqual(
            referenced_test_paths(text), {"test/nearby", "test/screens/a_test.dart"}
        )

    def test_every_referenced_test_path_exists(self):
        missing = []
        for workflow in sorted(WORKFLOWS.glob("*.yml")):
            for path in referenced_test_paths(workflow.read_text()):
                if "*" in path:
                    continue
                if not (ROOT / path).exists():
                    missing.append(f"{workflow.name}: {path}")
        self.assertEqual(missing, [])


if __name__ == "__main__":
    unittest.main()
