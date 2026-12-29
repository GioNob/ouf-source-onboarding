import json
import unittest
from pathlib import Path

from jsonschema import Draft202012Validator


def read(suffix):
    path = Path(__file__).resolve().parents[1] / "contracts" / f"row-control-routes.{suffix}.json"
    return json.loads(path.read_text("utf-8"))


class RowControlRoutesTest(unittest.TestCase):
    def test_csv_version(self):
        schema = read("schema")
        Draft202012Validator.check_schema(schema)
        validator = Draft202012Validator(schema)
        off = read("example")
        on = read("csv-version.example")
        version, = [r for r in on["routes"] if r["operation"] == "CSV_VERSION"]
        self.assertEqual(on["routes"], off["routes"] + [version])
        validator.validate(off)
        preflight = off["routes"][0]
        self.assertNotIn("policyUntil", preflight)
        dated = dict(preflight, policyUntil="2030-01-01T00:00:00Z")
        self.assertFalse(validator.is_valid({"routes": [dated]}))
        self.assertFalse(validator.is_valid({"routes": [dict(preflight, sourceId="api-1")]}))
        validator.validate({"routes": [dict(dated, sourceId="api-1")]})
        validator.validate(on)
        self.assertFalse(validator.is_valid({"routes": on["routes"] + [version]}))
        for field, value in [
            ("sourceId", "api-1"), ("producer", "AUTHORIZATION"),
            ("recipient", "INGESTION_RUNTIME"), ("scope", "ouf.ingestion.mapping.check"),
            ("url", version["url"] + "/"), ("url", version["url"].replace("/api/", "/extra/api/")),
            ("exchangeUrl", version["url"]), ("lookupUrl", version["url"] + "/lookup"),
            ("tokenFile", "relative"), ("operation", "CSV_VERSIONS"),
        ]:
            with self.subTest(field=field, value=value):
                self.assertFalse(validator.is_valid({"routes": off["routes"] + [dict(version, **{field: value})]}))

        # Only the gateway can compare keys and token paths across distinct objects.
        shared = next(r["tokenFile"] for r in off["routes"] if r["scope"] == version["scope"])
        self.assertNotEqual(shared, version["tokenFile"])
        validator.validate({"routes": off["routes"] + [dict(version, tokenFile=shared)]})
        validator.validate({"routes": on["routes"] + [dict(version, tokenFile="/run/other")]})
