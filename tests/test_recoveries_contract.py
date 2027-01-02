from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1] / "src/main"
API = ROOT / "java/it/comune/trieste/ouf/onboarding/api"
THS = ROOT / "resources/ths"


class RecoveriesContract(unittest.TestCase):
    def test_one_session_page(self):
        page = (THS / "recoveries.html").read_text(encoding="utf-8")
        self.assertIn("<h1>Recuperi</h1>", page)
        self.assertIn('"recoveries.js"', (API / "ThsAssets.java").read_text())
        self.assertIn("/trusted-human/onboarding/recoveries", (API / "RecoveriesThs.java").read_text())
        self.assertIn("/trusted-human/onboarding/**", (API / "PermissionThsSecurity.java").read_text())
        self.assertIn("recoveries/", (THS / "workflow-review.html").read_text())
        script = (THS / "recoveries.js").read_text(encoding="utf-8")
        for required in ("ThsSession.read", "ThsSession.fetch", "onPause", "csrfHeader", "csrfToken"):
            self.assertIn(required, script)
        for excluded in ("innerHTML", "Bearer ", "catalog-changed", "localStorage"):
            self.assertNotIn(excluded, script)

    def test_udp_list_uses_owner_pagination(self):
        controller = (API / "RecoveriesThs.java").read_text(encoding="utf-8")
        self.assertIn("/api/udp/v1/governance/materialization/jobs", controller)
        self.assertIn("?limit=", controller)
        self.assertIn("nextCursor", controller)
        self.assertNotIn("catalog-changed", controller)
        self.assertNotIn("/api/internal", controller)
