"""Un catalogo di rilascio con una voce doppia impedisce l'avvio del servizio."""
import json
import re
import unittest
from collections import Counter
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
REGISTRATION = ROOT / "src/main/java/it/comune/trieste/ouf/onboarding/authorization/ReleaseCapabilityRegistration.java"


def closed(pairs):
    repeated = [key for key, count in Counter(key for key, _ in pairs).items() if count > 1]
    if repeated:
        raise ValueError("campi ripetuti: " + ", ".join(repeated))
    return dict(pairs)


def read(path):
    return json.loads(path.read_text(encoding="utf-8"), object_pairs_hook=closed)


class ReleaseCataloguesUniqueTest(unittest.TestCase):
    def test_no_catalogue_repeats_a_field(self):
        paths = sorted((ROOT / "catalogue").glob("*.json"))
        self.assertTrue(paths)
        for path in paths:
            with self.subTest(path.name):
                read(path)

    def test_catalogues_loaded_at_startup_never_declare_the_same_revision_twice(self):
        names = sorted(set(re.findall(r'"(catalogue/[a-z0-9-]+\.json)"', REGISTRATION.read_text(encoding="utf-8"))))
        self.assertGreater(len(names), 5)
        owners = {}
        for name in names:
            for entry in read(ROOT / name):
                key = entry["descriptor"]["capabilityId"], entry.get("revision", 1)
                self.assertNotIn(key, owners, f"{key} in {name} e in {owners.get(key)}")
                owners[key] = name


if __name__ == "__main__":
    unittest.main()
