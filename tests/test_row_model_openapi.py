"""Offline resolution of the v2 OpenAPI schemas, including the owner's relative contract references."""
import json
import unittest
from pathlib import Path
from uuid import uuid4

from jsonschema import Draft202012Validator
from referencing import Registry
from referencing.jsonschema import DRAFT202012

ROOT = Path(__file__).resolve().parents[1]
SPEC = ROOT / "openapi/onboarding-v2.json"
CONTRACT = ROOT / "contracts/ouf.row-model.v1"


def read(path):
    return json.loads(path.read_text(encoding="utf-8"))


class RowModelApiTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.spec = read(SPEC)
        registry = Registry()
        for path in (SPEC, CONTRACT / "ouf.row-model.v1.schema.json", ROOT / "contracts/contract-next-step-v1.json"):
            resource = DRAFT202012.create_resource(read(path))
            registry = registry.with_resource(path.as_uri(), resource)
            if resource.id():
                registry = registry.with_resource(resource.id(), resource)
        cls.registry = registry
        cls.scope = dict(practiceRef=str(uuid4()), analysisId=str(uuid4()))

    def validator(self, name):
        return Draft202012Validator({"$ref": SPEC.as_uri()+"#/components/schemas/"+name}, registry=self.registry)

    def test_routes_and_schemas(self):
        self.assertEqual(self.spec["openapi"], "3.1.0")
        ids = set()
        for route, operations in self.spec["paths"].items():
            op = operations["post"]
            ids.add(op["operationId"])
            self.assertEqual(op["security"], [{"Semantic" if route.endswith(("/attest", "/catalog-changed")) else "Gateway": []}])
        self.assertEqual(ids, {"readRowModelV2", "attestRowModelV2", "projectRowModelV2",
                               "proposeRowModelV2", "invalidateRowModelV2"})
        for schema in self.spec["components"]["schemas"].values():
            Draft202012Validator.check_schema(schema)

    def test_only_unapproved_schema_can_be_attested(self):
        validator = self.validator("Attestation")
        for path in sorted((CONTRACT / "casi-riferimento").glob("*.json")):
            model = read(path)["model"]
            payload = dict(self.scope, analysisId=model["analysisId"], model=model,
                           expectedVersion=1, generation=1, manifest=read(CONTRACT / "catalogo.json"))
            if model["source"]["mode"] == "SCHEMA" and "approval" not in model["result"]:
                validator.validate(payload)
            else:
                self.assertFalse(validator.is_valid(payload), path.name)

    def test_mcp_scope_and_waiting_page(self):
        model = read(CONTRACT / "esempi/attesa.json")
        source = model["source"]
        scope = dict(self.scope, analysisId=model["analysisId"])
        batch = "a" * 64
        project = dict(analysisId=model["analysisId"], batchId=batch, expectedVersion=0, unitProfileRef=source["unitProfileRef"])
        self.validator("Project").validate({"Arguments": project})
        self.assertFalse(self.validator("Project").is_valid({"Arguments": dict(project, **scope)}))
        reader = self.validator("Read")
        reader.validate({"Arguments": dict(scope, view="FIELDS", limit=1, offset=0)})
        private = dict(scope, batchId=batch, view="ROW_MODEL", contract=model["contract"], unitProfileRef=source["unitProfileRef"])
        reader.validate({"Arguments": private})
        for bad in (dict(batchId="short"), dict(contract="ouf.row-model.v2"), dict(version=1)):
            self.assertFalse(reader.is_valid({"Arguments": dict(private, **bad)}))
        proposal = dict(scope, batchId=batch, commandKey=str(uuid4()), reason="Confrontare", expectedVersion=4,
                        expectedRevision=2, basisHash=model["result"]["binding"]["basisHash"],
                        readingHash=model["result"]["binding"]["planHash"])
        self.validator("Propose").validate({"Arguments": proposal})
        self.validator("CatalogChanged").validate(dict(catalog=model["catalog"], generation=2, eventId=str(uuid4())))
        for bad in (dict(approval={}), dict(view="ITEMS"), dict(limit=51), dict(tenant=model["tenant"])):
            self.assertFalse(reader.is_valid({"Arguments": dict(scope, **bad)}))
        obligations = [r for r in model["result"]["rules"] if r["status"] == "DEFERRED"]
        page = dict(scope, state="ATTESA_LOTTO", historical=False, version=5, revision=model["revision"],
                    discoveryKind="API_SCHEMA", discoveryVersion=1, unitProfileRef=source["unitProfileRef"],
                    schemaHash=source["schemaHash"], model=model, obligations=obligations,
                    next=dict(contract="ouf.next-step.v1", action="BLOCKED", reasonCode="ATTESA_LOTTO",
                              userMessage="In attesa del lotto autorizzato.", actor="OPERATOR", alternatives=[]))
        view = dict(state=page["state"], version=page["version"], next=page["next"], model=model,
                    verifiedCatalog=model["catalog"], evidenceVerified=True, verifiedReceiptRef=model["result"]["approval"]["receiptRef"])
        view["analysisId"] = batch
        self.validator("RowModel").validate(view)
        for bad in (dict(reviewUrl="invalid"), dict(evidenceVerified=False), dict(state="INVALIDATED")):
            self.assertFalse(self.validator("RowModel").is_valid(dict(view, **bad)))
        validator = self.validator("Page")
        validator.validate(page)
        self.assertFalse(validator.is_valid(dict(page, observations=[])))
        self.assertFalse(validator.is_valid(dict(page, obligations=[])))


if __name__ == "__main__":
    unittest.main()
