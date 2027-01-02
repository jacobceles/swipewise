"""Dependency-free S0 fixture guard, NOT the production ingestion validator."""

import copy
from decimal import Decimal
import hashlib
import json
from pathlib import Path
import re
import unittest


PROTOCOL = Path(__file__).resolve().parent / "diagnostics_protocol" / "v1"
PROTOCOL_V2 = PROTOCOL.parent / "v2"
SCHEMA = json.loads((PROTOCOL / "schema.json").read_text())
SCHEMA_V2 = json.loads((PROTOCOL_V2 / "schema.json").read_text())
SUPPORTED = {
    "$schema", "$defs", "$ref", "title", "type", "enum", "const", "pattern",
    "minimum", "maximum", "required", "properties", "additionalProperties",
    "minItems", "maxItems", "items", "multipleOf", "oneOf",
}
# Arrival policy 3 additions (v2 README): optional, so older builds' reports stay valid.
EVENT_DETAILS = ("motionRejectReason", "stopProof", "candidateCount", "candidatesTruncated", "nearestStoreBucket")
HEALTH_DETAILS = ("registrationTrigger", "registrationOutcome", "coverageBucket", "registrationFix")
# Arrival policy 4 additions (1.0.34), optional on the same terms.
EVENT_DETAILS_4 = ("activityState", "activityAgeBucket", "fixSpeedBucket", "sameVisitRule", "displacementBucket")
HEALTH_DETAILS_4 = ("registrationSummary", "refinementUsed", "coverageLimiter", "fenceCountBucket")
# Arrival policy 8 additions (1.0.39), optional on the same terms; contextSource is on the attempt.
EVENT_DETAILS_8 = ("entrySpeedBucket", "fixPostEnterBucket", "supportSpeedBucket", "supportPostEnterBucket")
# Arrival policy 9 additions (1.0.44); departureBucket is on the attempt, unwanted_passing a feedback label.
EVENT_DETAILS_9 = ("lastCarSpeedBucket", "storeApproach")
# Arrival policy 10 (1.0.45): finer speed, accuracy and distance, plus stay, fence radius and runner-up gap.
SPEED_SPLIT_10 = ("mps2_5", "mps5_8", "over8")
# Arrival policy 18 (after 1.0.62), all on the attempt.
ATTEMPT_DETAILS_18 = ("arrivalProof", "stepsReadable", "activitySilent", "rolledIn")
CAR_SPEED_GAPS = ("s0_60", "m1_3", "m3_10", "m10_30", "none")
SUMMARY_KEYS = ("ok", "partial", "deferredDriving", "failed", "boundaryExits", "vehicleExits")


def load(name, protocol=PROTOCOL):
    return json.loads((protocol / name).read_text())


def canonical_report_hash(report):
    # kind only when present, so alert reports keep their pre-health hashes.
    content = {k: report[k] for k in ("schemaVersion", "kind", "reportId", "content") if k in report}
    # JSON Schema integers are integer-valued numbers, not a lexical spelling.
    def normalize(value):
        if isinstance(value, dict):
            return {key: normalize(item) for key, item in value.items()}
        if isinstance(value, list):
            return [normalize(item) for item in value]
        if type(value) is float and value.is_integer():
            return int(value)
        return value
    content = normalize(content)
    raw = json.dumps(content, sort_keys=True, separators=(",", ":"), ensure_ascii=True)
    return hashlib.sha256(raw.encode("ascii")).hexdigest()


def validate(value, schema, root=SCHEMA):
    """Implement just the explicit schema vocabulary used by these fixtures."""
    if set(schema) - SUPPORTED:
        raise AssertionError("Unsupported schema keyword; reference guard must be updated")
    if "$ref" in schema:
        prefix = "#/$defs/"
        assert schema["$ref"].startswith(prefix)
        validate(value, root["$defs"][schema["$ref"][len(prefix):]], root)
        return
    if "oneOf" in schema:
        matches = 0
        for branch in schema["oneOf"]:
            try:
                validate(value, branch, root)
                matches += 1
            except ValueError:
                pass
        if matches != 1:
            raise ValueError("oneOf")
        return
    if "const" in schema:
        if type(value) is not type(schema["const"]) or value != schema["const"]:
            raise ValueError("const")
    if "enum" in schema:
        if not any(type(value) is type(item) and value == item for item in schema["enum"]):
            raise ValueError("enum")
    kind = schema.get("type")
    expected = {"object": dict, "array": list, "integer": int, "string": str, "boolean": bool}
    if kind and type(value) is not expected[kind]:
        raise ValueError("type")
    if kind == "object":
        if set(schema.get("required", [])) - set(value):
            raise ValueError("required")
        properties = schema["properties"]
        if schema.get("additionalProperties") is False and set(value) - set(properties):
            raise ValueError("unknown field")
        for key in value.keys() & properties.keys():
            validate(value[key], properties[key], root)
    if kind == "array":
        if not schema.get("minItems", 0) <= len(value) <= schema["maxItems"]:
            raise ValueError("array bound")
        for item in value:
            validate(item, schema["items"], root)
    if kind == "integer":
        if not schema["minimum"] <= value <= schema["maximum"]:
            raise ValueError("integer bound")
        if value % schema.get("multipleOf", 1):
            raise ValueError("multiple")
    if "pattern" in schema and not re.fullmatch(schema["pattern"], value):
        raise ValueError("pattern")


def validate_body(body, definition, schema=SCHEMA):
    cap = 8192 if definition == "deleteRequest" else 131072 if schema is SCHEMA_V2 else 65536
    if len(body) > cap:
        raise ValueError("body too large")

    def pairs(items):
        result = {}
        for key, value in items:
            if key in result:
                raise ValueError("duplicate key")
            result[key] = value
        return result

    def invalid_constant(_):
        raise ValueError("nonfinite")

    def integer_number(raw):
        number = Decimal(raw)
        if not number.is_finite() or number != number.to_integral_value():
            raise ValueError("fractional number")
        # Bound before converting an enormous exponent to an enormous integer.
        if abs(number) > 253402300799:
            raise ValueError("number bound")
        return int(number)

    value = json.loads(body.decode("utf-8"), object_pairs_hook=pairs,
                       parse_constant=invalid_constant, parse_float=integer_number)
    # The v2 report route takes either an alert report or a daily health check.
    route = "request" if schema is SCHEMA_V2 and definition == "reportRequest" else definition
    validate(value, schema["$defs"][route], schema)
    if definition == "reportRequest" and value.get("kind") == "health":
        return value
    if definition == "reportRequest":
        content = value["content"]
        attempts = content["attempts"]
        ids = [attempt["attemptId"] for attempt in attempts]
        if len(set(ids)) != len(ids):
            raise ValueError("duplicate attempt")
        health = content["health"]
        if health["observedAttempts"] < len(attempts) + health["droppedAttempts"]:
            if health["observedAttempts"] != 65535 or not health["incomplete"]:
                raise ValueError("unaccounted attempts")
        if (health["droppedAttempts"] or health["droppedEvents"]) and not health["incomplete"]:
            raise ValueError("unmarked drops")
        if any(attempt["incomplete"] for attempt in attempts) and not health["incomplete"]:
            raise ValueError("unmarked incomplete report")
        for attempt in attempts:
            events = attempt["events"]
            if [event["seq"] for event in events] != list(range(len(events))):
                raise ValueError("event sequence")
            times = [event["elapsedMs"] for event in events]
            if times != sorted(times):
                raise ValueError("event order")
        reference = content.get("feedback", {}).get("attemptId")
        if reference is not None and reference not in ids:
            raise ValueError("dangling feedback")
    if definition == "deleteRequest":
        ids = [pair["reportId"] for pair in value["reports"]]
        if len(set(ids)) != len(ids):
            raise ValueError("duplicate delete ID")
    return value


def encoded(value):
    return json.dumps(value, separators=(",", ":"), allow_nan=False).encode("utf-8")


class DiagnosticsProtocolTest(unittest.TestCase):
    def test_manifest_pins_every_contract_file(self):
        manifest = load("manifest.json")
        names = {path.name for path in PROTOCOL.iterdir() if path.is_file()} - {"manifest.json"}
        self.assertEqual(names, set(manifest["files"]))
        for name, digest in manifest["files"].items():
            with self.subTest(name=name):
                self.assertEqual(digest, hashlib.sha256((PROTOCOL / name).read_bytes()).hexdigest())
        for name, digest in manifest["canonicalReportHashes"].items():
            self.assertEqual(digest, canonical_report_hash(load(name)))

    def test_complete_valid_bodies(self):
        for name, definition in (
            ("valid-report.json", "reportRequest"),
            ("valid-feedback-only.json", "reportRequest"),
            ("valid-delete.json", "deleteRequest"),
            ("valid-report-ack.json", "reportAck"),
            ("valid-delete-ack.json", "deleteAck"),
            ("valid-error.json", "error"),
            ("valid-health-observation.json", "healthObservation"),
        ):
            with self.subTest(name=name):
                validate_body((PROTOCOL / name).read_bytes(), definition)
        for field in ("disclosureVersion", "arrivalPolicyVersion"):
            for version in (1, 2, 65535):
                with self.subTest(field=field, version=version):
                    report = load("valid-report.json")
                    report["content"][field] = version
                    self.assertEqual(1, report["schemaVersion"])
                    validate_body(encoded(report), "reportRequest")

    def test_portable_negative_matrix(self):
        for case in load("invalid-cases.json"):
            with self.subTest(name=case["name"]):
                value = load(case["base"])
                parent = value
                for key in case["path"][:-1]:
                    parent = parent[key]
                if case.get("remove"):
                    del parent[case["path"][-1]]
                else:
                    parent[case["path"][-1]] = case["value"]
                with self.assertRaises(ValueError):
                    validate_body(encoded(value), case["definition"])

    def test_complete_invalid_body(self):
        with self.assertRaises(ValueError):
            validate_body((PROTOCOL / "invalid-delete.json").read_bytes(), "deleteRequest")

    def test_report_attempt_and_event_limits(self):
        value = load("valid-report.json")
        attempt = value["content"]["attempts"][0]
        attempt["events"] = [
            {"seq": i, "stage": "decision", "elapsedMs": i} for i in range(20)
        ]
        value["content"].pop("feedback")
        value["content"]["attempts"] = []
        for i in range(32):
            item = copy.deepcopy(attempt)
            item["attemptId"] = f"00000000-0000-4000-8000-{i:012x}"
            value["content"]["attempts"].append(item)
        value["content"]["health"]["observedAttempts"] = 32
        validate_body(encoded(value), "reportRequest")
        too_many = copy.deepcopy(value)
        too_many["content"]["attempts"].append(copy.deepcopy(attempt))
        with self.assertRaises(ValueError):
            validate_body(encoded(too_many), "reportRequest")
        attempt = value["content"]["attempts"][0]
        attempt["events"].append({"seq": 20, "stage": "decision", "elapsedMs": 20})
        with self.assertRaises(ValueError):
            validate_body(encoded(value), "reportRequest")

    def test_deletion_batch_limits(self):
        value = load("valid-delete.json")
        pair = value["reports"][0]
        value["reports"] = [
            {**pair, "reportId": f"00000000-0000-4000-8000-{i:012x}"} for i in range(32)
        ]
        validate_body(encoded(value), "deleteRequest")
        value["reports"].append(pair)
        with self.assertRaises(ValueError):
            validate_body(encoded(value), "deleteRequest")

    def test_actual_byte_limits_include_whitespace(self):
        for name, definition, cap in (
            ("valid-report.json", "reportRequest", 65536),
            ("valid-delete.json", "deleteRequest", 8192),
        ):
            with self.subTest(name=name):
                raw = (PROTOCOL / name).read_bytes()
                boundary = raw + b" " * (cap - len(raw))
                validate_body(boundary, definition)
                with self.assertRaises(ValueError):
                    validate_body(boundary + b" ", definition)

    def test_strict_json_not_permissive_javascript(self):
        raw = (PROTOCOL / "valid-delete.json").read_bytes()
        for invalid in (
            raw.replace(b'"schemaVersion": 1', b'"schemaVersion": 1, "schemaVersion": 1'),
            raw.replace(b'"schemaVersion": 1', b'"schemaVersion": NaN'),
            raw.replace(b'"schemaVersion": 1', b'"schemaVersion": Infinity'),
            raw.replace(b'"schemaVersion": 1', b'"schemaVersion": 1.5'),
            raw.replace(b'"schemaVersion": 1', b'"schemaVersion": 1e-1'),
            raw.replace(b'"schemaVersion": 1', b'"schemaVersion": 1e999999'),
            raw + b"\xff",
        ):
            with self.assertRaises((ValueError, UnicodeError)):
                validate_body(invalid, "deleteRequest")
        validate_body(raw.replace(b'"schemaVersion": 1', b'"schemaVersion": 1.0'), "deleteRequest")
        validate_body(raw.replace(b'"schemaVersion": 1', b'"schemaVersion": 1e0'), "deleteRequest")

    def test_semantic_order_reference_and_drop_rules(self):
        for mutation in ("sequence", "time", "duplicate", "drops", "coverage", "incomplete"):
            with self.subTest(mutation=mutation):
                value = load("valid-report.json")
                attempt = value["content"]["attempts"][0]
                if mutation == "sequence":
                    attempt["events"][0]["seq"] = 1
                elif mutation == "time":
                    attempt["events"][0]["elapsedMs"] = 100
                elif mutation == "duplicate":
                    value["content"]["attempts"].append(copy.deepcopy(attempt))
                    value["content"]["health"]["observedAttempts"] = 2
                elif mutation == "drops":
                    value["content"]["health"]["droppedEvents"] = 1
                elif mutation == "coverage":
                    value["content"]["health"]["observedAttempts"] = 0
                else:
                    attempt["incomplete"] = True
                with self.assertRaises(ValueError):
                    validate_body(encoded(value), "reportRequest")
        deletion = load("valid-delete.json")
        deletion["reports"] *= 2
        with self.assertRaises(ValueError):
            validate_body(encoded(deletion), "deleteRequest")

    def test_every_object_is_closed_and_schema_keywords_are_known(self):
        def visit(node):
            self.assertFalse(set(node) - SUPPORTED)
            if node.get("type") == "object":
                self.assertIs(node.get("additionalProperties"), False)
            for child in node.get("properties", {}).values():
                visit(child)
            for child in node.get("$defs", {}).values():
                visit(child)
            if "items" in node:
                visit(node["items"])
        visit(SCHEMA)
        bridge = SCHEMA["$defs"]["healthObservation"]
        fields = {"discovery", "registration", "cache", "incomplete"}
        self.assertEqual(fields, set(bridge["properties"]))
        self.assertEqual(fields, set(bridge["required"]))
        for field in fields:
            self.assertEqual(SCHEMA["$defs"]["health"]["properties"][field],
                             bridge["properties"][field])

    def test_unknown_field_negative_is_non_vacuous(self):
        # In-memory mutation of our own schema only: without the closure guard,
        # the exact complete negative fixture becomes accepted.
        value = load("invalid-delete.json")
        mutant = copy.deepcopy(SCHEMA)
        mutant["$defs"]["deletePair"]["additionalProperties"] = True
        validate(value, mutant["$defs"]["deleteRequest"], mutant)
        with self.assertRaises(ValueError):
            validate(value, SCHEMA["$defs"]["deleteRequest"])

    def test_capability_never_changes_analysis_hash(self):
        report = load("valid-report.json")
        digest = canonical_report_hash(report)
        report["deletionCapability"] = load("valid-feedback-only.json")["deletionCapability"]
        self.assertEqual(digest, canonical_report_hash(report))
        report["schemaVersion"] = 1.0
        self.assertEqual(digest, canonical_report_hash(report))
        report["content"]["appBuild"] += 1
        self.assertNotEqual(digest, canonical_report_hash(report))


class DiagnosticsProtocolV2Test(unittest.TestCase):
    def body(self, value):
        return validate_body(encoded(value), "reportRequest", SCHEMA_V2)

    def test_manifest_pins_every_contract_file(self):
        manifest = load("manifest.json", PROTOCOL_V2)
        names = {path.name for path in PROTOCOL_V2.iterdir() if path.is_file()} - {"manifest.json"}
        self.assertEqual(names, set(manifest["files"]))
        for name, digest in manifest["files"].items():
            with self.subTest(name=name):
                self.assertEqual(digest, hashlib.sha256((PROTOCOL_V2 / name).read_bytes()).hexdigest())
        for name, digest in manifest["canonicalReportHashes"].items():
            self.assertEqual(digest, canonical_report_hash(load(name, PROTOCOL_V2)))

    def test_valid_bodies_and_v1_bodies_stay_v1(self):
        validate_body((PROTOCOL_V2 / "valid-health-check.json").read_bytes(), "reportRequest", SCHEMA_V2)
        validate_body((PROTOCOL_V2 / "valid-report-details.json").read_bytes(), "reportRequest", SCHEMA_V2)
        validate_body((PROTOCOL_V2 / "valid-report-policy4.json").read_bytes(), "reportRequest", SCHEMA_V2)
        validate_body((PROTOCOL_V2 / "valid-report-policy16.json").read_bytes(), "reportRequest", SCHEMA_V2)
        validate_body((PROTOCOL_V2 / "valid-report-policy18.json").read_bytes(), "reportRequest", SCHEMA_V2)
        validate_body((PROTOCOL_V2 / "valid-report-policy19.json").read_bytes(), "reportRequest", SCHEMA_V2)
        for name in ("valid-report.json", "valid-feedback-only.json"):
            with self.subTest(name=name):
                validate_body((PROTOCOL_V2 / name).read_bytes(), "reportRequest", SCHEMA_V2)
                with self.assertRaises(ValueError):
                    validate_body((PROTOCOL / name).read_bytes(), "reportRequest", SCHEMA_V2)

    def test_portable_negative_matrix(self):
        for case in load("invalid-cases.json", PROTOCOL_V2):
            with self.subTest(name=case["name"]):
                value = load(case["base"], PROTOCOL_V2)
                parent = value
                for key in case["path"][:-1]:
                    parent = parent[key]
                if case.get("remove"):
                    del parent[case["path"][-1]]
                else:
                    parent[case["path"][-1]] = case["value"]
                with self.assertRaises(ValueError):
                    self.body(value)

    def test_attempt_limit_and_body_cap(self):
        value = load("valid-report.json", PROTOCOL_V2)
        attempt = value["content"]["attempts"][0]
        attempt["events"] = []
        value["content"].pop("feedback")

        def with_attempts(count):
            value["content"]["attempts"] = []
            for i in range(count):
                item = copy.deepcopy(attempt)
                item["attemptId"] = f"00000000-0000-4000-8000-{i:012x}"
                value["content"]["attempts"].append(item)
            value["content"]["health"]["observedAttempts"] = count
            return value

        # 1,000 attempts are schema-valid but far over the byte cap.
        validate(with_attempts(1000), SCHEMA_V2["$defs"]["reportRequest"], SCHEMA_V2)
        with self.assertRaises(ValueError):
            validate(with_attempts(1001), SCHEMA_V2["$defs"]["reportRequest"], SCHEMA_V2)
        raw = encoded(with_attempts(200))
        self.assertGreater(len(raw), 65536)
        boundary = raw + b" " * (131072 - len(raw))
        validate_body(boundary, "reportRequest", SCHEMA_V2)
        with self.assertRaises(ValueError):
            validate_body(boundary + b" ", "reportRequest", SCHEMA_V2)

    def test_every_object_is_closed_and_schema_keywords_are_known(self):
        def visit(node):
            self.assertFalse(set(node) - SUPPORTED)
            if node.get("type") == "object":
                self.assertIs(node.get("additionalProperties"), False)
            for child in node.get("properties", {}).values():
                visit(child)
            for child in node.get("$defs", {}).values():
                visit(child)
            if "items" in node:
                visit(node["items"])
        visit(SCHEMA_V2)

    def test_only_documented_deltas_from_v1(self):
        mutant = copy.deepcopy(SCHEMA_V2["$defs"])
        del mutant["attempt"]["properties"]["startedOffsetSeconds"]
        mutant["attempt"]["required"].remove("startedOffsetSeconds")
        mutant["content"]["properties"]["attempts"]["maxItems"] = 32
        del mutant["event"]["properties"]["enterLagBucket"]
        for field in EVENT_DETAILS:
            del mutant["event"]["properties"][field]
        for field in HEALTH_DETAILS:
            del mutant["health"]["properties"][field]
        for field in EVENT_DETAILS_4:
            del mutant["event"]["properties"][field]
        for field in HEALTH_DETAILS_4:
            del mutant["health"]["properties"][field]
        for bucket in ("m50_75", "m75_150", "over150"):  # arrival policy 7 splits over50
            mutant["event"]["properties"]["fixAccuracyBucket"]["enum"].remove(bucket)
        for field in EVENT_DETAILS_8:  # fixSpeedBucket (policy 4) is already gone, so its split is too
            del mutant["event"]["properties"][field]
        del mutant["attempt"]["properties"]["contextSource"]
        for field in EVENT_DETAILS_9:
            del mutant["event"]["properties"][field]
        del mutant["attempt"]["properties"]["departureBucket"]
        mutant["feedback"]["properties"]["label"]["enum"].remove("unwanted_passing")
        del mutant["event"]["properties"]["runnerUpGapBucket"]
        for field in ("fenceRadiusBucket", "stayBucket"):
            del mutant["attempt"]["properties"][field]
        for field in ("unalertedStayBucket", "healed"):  # arrival policy 12
            del mutant["attempt"]["properties"][field]
        del mutant["event"]["properties"]["visitBreak"]  # arrival policy 14
        del mutant["attempt"]["properties"]["buzz"]  # arrival policy 16
        for field in ATTEMPT_DETAILS_18:
            del mutant["attempt"]["properties"][field]
        del mutant["attempt"]["properties"]["returnRound"]  # arrival policy 19
        del mutant["capabilities"]["properties"]["locationPowerSave"]
        for bucket in ("m0_10", "m10_25"):
            mutant["event"]["properties"]["fixAccuracyBucket"]["enum"].remove(bucket)
        mutant["reportRequest"]["properties"]["schemaVersion"] = {"const": 1}
        for added in ("healthCheckContent", "healthCheckRequest", "request"):
            del mutant[added]
        self.assertEqual(mutant, {key: SCHEMA["$defs"][key] for key in mutant})

    def test_arrival_policy_3_details_are_optional_closed_enums(self):
        value = load("valid-report-details.json", PROTOCOL_V2)
        self.body(value)
        events = [e for a in value["content"]["attempts"] for e in a["events"]]
        health = value["content"]["health"]
        # The fixture uses every new field, and each one may be left out (build 46 sends none).
        self.assertEqual(set(EVENT_DETAILS), {k for e in events for k in e} & set(EVENT_DETAILS))
        self.assertEqual(set(HEALTH_DETAILS), set(health) & set(HEALTH_DETAILS))
        for field in HEALTH_DETAILS:
            with self.subTest(field=field):
                trimmed = copy.deepcopy(value)
                del trimmed["content"]["health"][field]
                self.body(trimmed)
        for field in EVENT_DETAILS:
            with self.subTest(field=field):
                trimmed = copy.deepcopy(value)
                for attempt in trimmed["content"]["attempts"]:
                    for event in attempt["events"]:
                        event.pop(field, None)
                self.body(trimmed)
        # Never a raw number: distances, counts and coverage are buckets only.
        defs = SCHEMA_V2["$defs"]
        for field in EVENT_DETAILS:
            self.assertIn(field, defs["event"]["properties"])
            self.assertNotEqual("integer", defs["event"]["properties"][field].get("type"))
        for field in HEALTH_DETAILS:
            self.assertEqual({"enum"}, set(defs["health"]["properties"][field]))
            self.assertNotIn(field, defs["health"]["required"])

    def test_arrival_policy_4_details_are_optional_closed_enums(self):
        value = load("valid-report-policy4.json", PROTOCOL_V2)
        self.body(value)
        self.assertEqual(4, value["content"]["arrivalPolicyVersion"])
        events = [e for a in value["content"]["attempts"] for e in a["events"]]
        health = value["content"]["health"]
        # The fixture uses every new field, and each one may be left out (1.0.32/1.0.33 send none).
        self.assertEqual(set(EVENT_DETAILS_4), {k for e in events for k in e} & set(EVENT_DETAILS_4))
        self.assertEqual(set(HEALTH_DETAILS_4), set(health) & set(HEALTH_DETAILS_4))
        # sameVisitRule appears on both outcomes it is allowed on.
        self.assertEqual({"suppressed_same_visit", "recheck_scheduled"},
                         {e["outcome"] for e in events if "sameVisitRule" in e})
        for field in HEALTH_DETAILS_4:
            with self.subTest(field=field):
                trimmed = copy.deepcopy(value)
                del trimmed["content"]["health"][field]
                self.body(trimmed)
        for field in EVENT_DETAILS_4:
            with self.subTest(field=field):
                trimmed = copy.deepcopy(value)
                for attempt in trimmed["content"]["attempts"]:
                    for event in attempt["events"]:
                        event.pop(field, None)
                self.body(trimmed)
        defs = SCHEMA_V2["$defs"]
        for field in EVENT_DETAILS_4:
            self.assertEqual({"enum"}, set(defs["event"]["properties"][field]))
            self.assertNotIn(field, defs["event"]["required"])
        for field in HEALTH_DETAILS_4:
            self.assertNotIn(field, defs["health"]["required"])
        # The summary is closed, complete when present, and buckets only.
        summary = defs["health"]["properties"]["registrationSummary"]
        self.assertEqual(set(SUMMARY_KEYS), set(summary["properties"]))
        self.assertEqual(set(SUMMARY_KEYS), set(summary["required"]))
        for key in SUMMARY_KEYS:
            self.assertEqual({"enum": ["none", "c1_2", "c3_5", "c6_15", "over15"]}, summary["properties"][key])
        for field in ("refinementUsed", "coverageLimiter", "fenceCountBucket"):
            self.assertEqual({"enum"}, set(defs["health"]["properties"][field]))
        # Never on the daily health check.
        for field in HEALTH_DETAILS_4:
            self.assertNotIn(field, defs["healthCheckContent"]["properties"])

    def test_arrival_policy_7_accuracy_buckets_keep_legacy_over50(self):
        # 1.0.38 splits over50; 1.0.37 phones still send over50, so it stays valid.
        for bucket in ("m50_75", "m75_150", "over150", "over50"):
            with self.subTest(bucket=bucket):
                value = load("valid-report.json", PROTOCOL_V2)
                value["content"]["arrivalPolicyVersion"] = 7
                value["content"]["attempts"][0]["events"][0]["fixAccuracyBucket"] = bucket
                self.body(value)
        value["content"]["attempts"][0]["events"][0]["fixAccuracyBucket"] = "over999"
        with self.assertRaises(ValueError):
            self.body(value)

    def test_arrival_policy_16_buzz(self):
        value = load("valid-report-policy16.json", PROTOCOL_V2)
        attempt = value["content"]["attempts"][0]
        for buzz in ("buzzed", "buzzed_late", "withdrawn", "not_buzzed", "pending"):
            attempt["buzz"] = buzz
            self.body(value)
        for bad in ("lost", True, 25, None):
            attempt["buzz"] = bad
            with self.assertRaises(ValueError):
                self.body(value)
        del attempt["buzz"]  # Loud alerts and older builds.
        self.body(value)

    def test_arrival_policy_18_arrival_details(self):
        value = load("valid-report-policy18.json", PROTOCOL_V2)
        attempt = value["content"]["attempts"][0]
        self.assertEqual(set(ATTEMPT_DETAILS_18), set(ATTEMPT_DETAILS_18) & set(attempt))
        for proof in ("no_wheels", "on_foot", "stayed"):
            attempt["arrivalProof"] = proof
            self.body(value)
        for field in ATTEMPT_DETAILS_18[1:]:
            for known in (True, False):
                attempt[field] = known
                self.body(value)
        for field in ATTEMPT_DETAILS_18:  # Not known, or an older build.
            for bad in ("steps", 12, None):
                with self.assertRaises(ValueError):
                    self.body({**value, "content": {**value["content"], "attempts": [{**attempt, field: bad}]}})
            del attempt[field]
            self.body(value)

    def test_arrival_policy_19_returns_and_battery_saver(self):
        value = load("valid-report-policy19.json", PROTOCOL_V2)
        content, attempt = value["content"], value["content"]["attempts"][0]
        for known in (1, 2):
            attempt["returnRound"] = known
            self.body(value)
        for bad in (0, 3, 1.5, "1", None, True):
            attempt["returnRound"] = bad
            with self.assertRaises(ValueError):
                self.body(value)
        del attempt["returnRound"]  # The arrival's own checks, or an older build.
        self.body(value)
        for holder in (content["capabilities"], attempt["capabilities"]):
            for mode in ("unchanged", "gps_off", "all_off", "foreground_only", "throttled"):
                holder["locationPowerSave"] = mode
                self.body(value)
            for bad in ("unknown", 3, None):
                holder["locationPowerSave"] = bad
                with self.assertRaises(ValueError):
                    self.body(value)
            del holder["locationPowerSave"]  # Before Android 9, or an older build.
            self.body(value)

    def test_arrival_policy_14_visit_break(self):
        value = load("valid-report.json", PROTOCOL_V2)
        value["content"]["arrivalPolicyVersion"] = 14
        event = value["content"]["attempts"][0]["events"][-1]
        for visit_break in ("pair", "away", "over_uncertain"):
            event["visitBreak"] = visit_break
            self.body(value)
        event["visitBreak"] = "left"
        with self.assertRaises(ValueError):
            self.body(value)

    def test_arrival_policy_12_details(self):
        # 1.0.47 adds a stop proof and two optional attempt fields; nothing else is accepted.
        value = load("valid-report.json", PROTOCOL_V2)
        value["content"]["arrivalPolicyVersion"] = 12
        attempt = value["content"]["attempts"][0]
        event = attempt["events"][-1]
        defs = SCHEMA_V2["$defs"]
        event["stopProof"] = "slow_recheck"
        self.body(value)
        for bucket in ("s0_30", "s30_60", "m1_3", "m3_10", "m10_30", "none"):
            attempt["unalertedStayBucket"] = bucket
            self.body(value)
        for healed in (True, False):
            attempt["healed"] = healed
            self.body(value)
        for field in ("unalertedStayBucket", "healed"):
            self.assertNotIn(field, defs["attempt"]["required"])
        for target, field, bad in ((attempt, "unalertedStayBucket", "over30m"), (attempt, "healed", "yes"),
                                   (event, "stopProof", "slow")):
            good = target[field]
            target[field] = bad
            with self.assertRaises(ValueError):
                self.body(value)
            target[field] = good

    def test_arrival_policy_11_candidate_count(self):
        # 1.0.46 lists up to eight stores; one and two_to_four stay valid, nothing past eight is.
        value = load("valid-report.json", PROTOCOL_V2)
        value["content"]["arrivalPolicyVersion"] = 11
        event = value["content"]["attempts"][0]["events"][-1]
        for bucket in ("one", "two_to_four", "five_to_eight"):
            event["candidateCount"] = bucket
            self.body(value)
        event["candidateCount"] = "nine_plus"
        with self.assertRaises(ValueError):
            self.body(value)

    def test_arrival_policy_10_details(self):
        # 1.0.45 sends the finer buckets and new fields; 1.0.44 values stay valid.
        value = load("valid-report.json", PROTOCOL_V2)
        value["content"]["arrivalPolicyVersion"] = 10
        attempt = value["content"]["attempts"][0]
        event = attempt["events"][-1]
        defs = SCHEMA_V2["$defs"]
        props = defs["event"]["properties"]
        for field in ("fixSpeedBucket", "entrySpeedBucket", "supportSpeedBucket"):
            for bucket in SPEED_SPLIT_10 + ("over2",):
                self.assertIn(bucket, props[field]["enum"])
                event[field] = bucket
                self.body(value)
            del event[field]
        for bucket in ("m0_10", "m10_25", "m0_25"):
            event["fixAccuracyBucket"] = bucket
            self.body(value)
        for bucket in ("m15_25", "m25_35", "m15_35"):
            event["nearestStoreBucket"] = bucket
            self.body(value)
        for bucket in ("none", "m0_15", "m15_35", "over35"):
            event["runnerUpGapBucket"] = bucket
            self.body(value)
        for bucket in ("m0_100", "m100_150", "over150"):
            attempt["fenceRadiusBucket"] = bucket
            self.body(value)
        for bucket in ("s0_30", "s30_60", "m1_3", "m3_10", "m10_30", "none"):
            attempt["stayBucket"] = bucket
            self.body(value)
        for field in ("fenceRadiusBucket", "stayBucket"):
            self.assertNotIn(field, defs["attempt"]["required"])
        self.assertNotIn("runnerUpGapBucket", defs["event"]["required"])
        for target, field, bad in ((attempt, "stayBucket", "over30m"), (attempt, "fenceRadiusBucket", "m150_300"),
                                   (event, "runnerUpGapBucket", "m35_75"), (event, "fixSpeedBucket", "mps8_12")):
            good = target.get(field)
            target[field] = bad
            with self.assertRaises(ValueError):
                self.body(value)
            if good is None:
                del target[field]
            else:
                target[field] = good

    def test_arrival_policy_9_details(self):
        # 1.0.44 sends every new field; each is optional, and older reports stay valid.
        value = load("valid-report.json", PROTOCOL_V2)
        value["content"]["arrivalPolicyVersion"] = 9
        attempt = value["content"]["attempts"][0]
        self.assertEqual("submitted", attempt["notification"])
        decision = attempt["events"][-1]  # the schema does not tie fields to a stage
        defs = SCHEMA_V2["$defs"]
        for field in EVENT_DETAILS_9:
            self.assertEqual({"enum"}, set(defs["event"]["properties"][field]))
            self.assertNotIn(field, defs["event"]["required"])
        self.assertEqual(list(CAR_SPEED_GAPS), defs["event"]["properties"]["lastCarSpeedBucket"]["enum"])
        self.assertEqual(list(CAR_SPEED_GAPS), defs["attempt"]["properties"]["departureBucket"]["enum"])
        self.assertNotIn("departureBucket", defs["attempt"]["required"])
        for gap in CAR_SPEED_GAPS:
            decision["lastCarSpeedBucket"] = gap
            attempt["departureBucket"] = gap
            self.body(value)
        for approach in ("closer", "same", "farther"):
            decision["storeApproach"] = approach
            self.body(value)
        value["content"]["feedback"] = {"label": "unwanted_passing", "attemptId": attempt["attemptId"]}
        self.body(value)
        for bad in (("lastCarSpeedBucket", "m30_60"), ("storeApproach", "toward")):
            broken = json.loads(json.dumps(value))
            broken["content"]["attempts"][0]["events"][-1][bad[0]] = bad[1]
            with self.assertRaises(ValueError):
                self.body(broken)
        value["content"]["feedback"]["label"] = "unwanted_traffic"
        with self.assertRaises(ValueError):
            self.body(value)

    def test_arrival_policy_8_details_and_legacy_mps0_5_2(self):
        # 1.0.39 sends every new field; each is optional.
        value = load("valid-report.json", PROTOCOL_V2)
        value["content"]["arrivalPolicyVersion"] = 8
        attempt = value["content"]["attempts"][0]
        attempt["contextSource"] = "search"
        enter, result, fallback = (attempt["events"][i] for i in (0, 4, 5))
        enter["entrySpeedBucket"] = "mps0_5_1"
        result["fixSpeedBucket"] = "mps1_2"
        result["fixPostEnterBucket"] = "s5_15"
        fallback["supportSpeedBucket"] = "mps0_0_5"
        fallback["supportPostEnterBucket"] = "pre_enter"
        self.body(value)
        defs = SCHEMA_V2["$defs"]
        speeds = defs["event"]["properties"]["fixSpeedBucket"]
        for field in EVENT_DETAILS_8:
            self.assertEqual({"enum"}, set(defs["event"]["properties"][field]))
            self.assertNotIn(field, defs["event"]["required"])
        for field in ("entrySpeedBucket", "supportSpeedBucket"):
            self.assertEqual(speeds, defs["event"]["properties"][field])
        self.assertEqual(defs["event"]["properties"]["fixPostEnterBucket"],
                         defs["event"]["properties"]["supportPostEnterBucket"])
        self.assertNotIn("contextSource", defs["attempt"]["required"])
        for source in ("search", "stored", "default"):
            attempt["contextSource"] = source
            self.body(value)
        for bucket in ("pre_enter", "s0_5", "s5_15", "s15_60", "over60", "unknown"):
            result["fixPostEnterBucket"] = bucket
            self.body(value)
        # 1.0.38 phones (policy 7) still send mps0_5_2 and none of the new fields.
        legacy = load("valid-report.json", PROTOCOL_V2)
        legacy["content"]["arrivalPolicyVersion"] = 7
        legacy["content"]["attempts"][0]["events"][4]["fixSpeedBucket"] = "mps0_5_2"
        self.body(legacy)
        legacy["content"]["attempts"][0]["events"][4]["fixSpeedBucket"] = "mps8_12"
        with self.assertRaises(ValueError):
            self.body(legacy)

    def test_health_check_is_a_closed_branch_without_a_capability(self):
        defs = SCHEMA_V2["$defs"]
        self.assertEqual("#/$defs/request", SCHEMA_V2["$ref"])
        self.assertEqual([{"$ref": "#/$defs/reportRequest"}, {"$ref": "#/$defs/healthCheckRequest"}],
                         defs["request"]["oneOf"])
        request = defs["healthCheckRequest"]
        self.assertEqual({"schemaVersion", "kind", "reportId", "content"}, set(request["properties"]))
        self.assertEqual(set(request["properties"]), set(request["required"]))
        content = defs["healthCheckContent"]
        self.assertEqual({"appBuild", "manufacturer", "androidApi", "capabilities", "storeAreas"},
                         set(content["properties"]))
        self.assertEqual(set(content["properties"]), set(content["required"]))
        # The header fields are the alert report's own definitions, not a drifting copy.
        for field in ("appBuild", "manufacturer", "androidApi", "capabilities"):
            self.assertEqual(defs["content"]["properties"][field], content["properties"][field])

    def test_one_of_needs_exactly_one_branch(self):
        root = {"$defs": {"a": {"enum": [1, 2]}, "b": {"enum": [2, 3]}}}
        rule = {"oneOf": [{"$ref": "#/$defs/a"}, {"$ref": "#/$defs/b"}]}
        validate(1, rule, root)
        validate(3, rule, root)
        for value in (2, 4):
            with self.assertRaises(ValueError):
                validate(value, rule, root)

    def test_health_check_hash_covers_kind_and_alert_hashes_are_unchanged(self):
        report = load("valid-health-check.json", PROTOCOL_V2)
        digest = canonical_report_hash(report)
        report["kind"] = "other"
        self.assertNotEqual(digest, canonical_report_hash(report))
        alert = load("valid-report.json", PROTOCOL_V2)
        self.assertNotIn("kind", alert)
        self.assertEqual(load("manifest.json", PROTOCOL_V2)["canonicalReportHashes"]["valid-report.json"],
                         canonical_report_hash(alert))


if __name__ == "__main__":
    unittest.main()
