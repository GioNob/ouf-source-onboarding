"""Offline gh simulation and workflow contracts for D-130."""
import hashlib
import json
from pathlib import Path
import runpy
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch
from zipfile import ZipFile

ROOT = Path(__file__).resolve().parents[1]
CI = ROOT / "scripts/ci"
sys.path.insert(0, str(CI))
from publish_predecessor import REPO, publish

acquire = runpy.run_path(str(CI / "predecessor-image.py"))["acquire_bundle"]
SHA = "a" * 40
TAG = "predecessor/onboarding-aaaaaaa"
NAME = "source-onboarding-governed-image-42"
IMAGE = "sha256:" + "b" * 64


class Publication(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.work = Path(tmp.name)
        self.bundle = self.work / (NAME + ".zip")
        with ZipFile(self.work / "source.zip", "w") as z:
            z.writestr("image.tar.gz", b"archive")
            z.writestr("manifest.json", json.dumps(dict(
                schema="ouf.onboarding-tested-image.v1", repository=REPO,
                reviewedSourceCommit=SHA, testedCommit=SHA, testedTree="tree",
                workflowRunId="42", imageRevisionLabel=SHA, imageId=IMAGE,
                imageTag="ouf-source-onboarding:" + SHA, archiveName="image.tar.gz",
                archiveSha256=hashlib.sha256(b"archive").hexdigest())))
        self.data = (self.work / "source.zip").read_bytes()
        self.digest = hashlib.sha256(self.data).hexdigest()
        self.artifact = dict(id=17, name=NAME, expired=False, workflow_run=dict(id=42),
                             digest="sha256:" + self.digest)
        self.exists = False
        self.asset = None
        self.uploads = self.downloads = self.actions = 0
        self.status = 404
        self.corrupt = False
        self.tree = "tree"
        mock = patch("subprocess.run", side_effect=self.gh)
        mock.start()
        self.addCleanup(mock.stop)

    def gh(self, args, **kwargs):
        self.assertEqual(args[0], "gh")
        if args[1] == "api":
            path = args[2].removeprefix(f"repos/{REPO}/")
            if path == "actions/runs/42":
                value = dict(head_sha=SHA, head_branch="main", event="push", conclusion="success",
                             head_repository=dict(full_name=REPO), path=".github/workflows/module-ci.yml")
            elif path == f"actions/runs/42/artifacts?name={NAME}":
                self.actions += 1
                value = dict(total_count=1, artifacts=[self.artifact])
            elif path == "actions/artifacts/17/zip":
                kwargs["stdout"].write(self.data)
                return
            elif path == "git/commits/" + SHA:
                value = dict(tree=dict(sha=self.tree))
            elif path in ("releases/tags/" + TAG.replace("/", "%2F"), "git/ref/tags/" + TAG):
                if not self.exists:
                    return subprocess.CompletedProcess(args, 1, b"", f"gh: error (HTTP {self.status})".encode())
                value = dict(tag_name=TAG, prerelease=True, draft=False, object=dict(sha=SHA),
                             assets=[] if self.asset is None else [dict(name=self.bundle.name)])
            else:
                self.fail(path)
            return subprocess.CompletedProcess(args, 0, json.dumps(value).encode(), b"")
        self.assertEqual(args[1], "release")
        self.assertEqual(args[3], TAG)
        self.assertEqual(args[args.index("-R") + 1], REPO)
        if args[2] == "create":
            self.assertFalse(self.exists)
            self.assertIn("--prerelease", args)
            self.assertIn("--latest=false", args)
            self.assertEqual(args[args.index("--target") + 1], SHA)
            notes = args[args.index("--notes-file") + 1].read_text()
            for item in (SHA, NAME, IMAGE, self.digest, "17"):
                self.assertIn(item, notes)
            self.exists = True
        elif args[2] == "upload":
            self.assertTrue(self.exists)
            self.assertNotIn("--clobber", args)
            self.uploads += 1
            self.asset = args[4].read_bytes()
        elif args[2] == "download":
            self.downloads += 1
            (args[args.index("-D") + 1] / args[args.index("-p") + 1]).write_bytes(
                b"bad" if self.corrupt else self.asset)
        else:
            self.fail(args)

    def publish(self):
        with tempfile.TemporaryDirectory() as temp:
            publish(Path(temp), "42", SHA)

    def test_roundtrip_and_idempotence(self):
        self.publish()
        self.assertEqual(self.asset, self.data)
        self.assertEqual(self.downloads, 1)
        self.publish()
        self.assertEqual((self.uploads, self.downloads), (1, 2))

    def test_collision(self):
        self.exists, self.asset = True, b"other"
        with self.assertRaisesRegex(SystemExit, "asset collision"):
            self.publish()
        self.assertEqual(self.uploads, 0)

    def test_invalid_artifact(self):
        for key, value in [("expired", True), ("workflow_run", {"id": 43}), ("digest", "sha256:bad")]:
            with patch.dict(self.artifact, {key: value}), self.assertRaises(SystemExit):
                self.publish()
        self.assertFalse(self.exists)

    def test_manifest(self):
        self.tree = "different"
        with self.assertRaisesRegex(SystemExit, "manifest"):
            self.publish()
        self.assertFalse(self.exists)

    def test_readback(self):
        self.corrupt = True
        with self.assertRaisesRegex(SystemExit, "readback"):
            self.publish()

    def test_direct_download_without_lookup(self):
        with patch("subprocess.run", side_effect=lambda *a, **kw: self.bundle.write_bytes(self.data)) as gh:
            acquire(TAG, "42", self.bundle, self.digest, allow_lookup=False)
        gh.assert_called_once_with(["gh", "release", "download", TAG, "--repo", REPO,
                                    "--pattern", self.bundle.name, "--dir", self.work],
                                   check=True, stdout=sys.stderr)

    def test_release_preferred(self):
        self.exists, self.asset = True, self.data
        acquire(TAG, "42", self.bundle, self.digest)
        self.corrupt = True
        with self.assertRaisesRegex(SystemExit, "checksum"):
            acquire(TAG, "42", self.bundle, self.digest)
        self.assertEqual(self.actions, 0)

    def test_absence_only(self):
        self.status = 403
        with self.assertRaisesRegex(SystemExit, "lookup"):
            acquire(TAG, "42", self.bundle, self.digest)
        self.assertEqual(self.actions, 0)
        self.status = 404
        acquire(TAG, "42", self.bundle, self.digest)
        self.assertEqual(self.bundle.read_bytes(), self.data)
        self.bundle.unlink()
        self.exists = True
        with self.assertRaisesRegex(SystemExit, "checksum"):
            acquire(TAG, "42", self.bundle, "wrong pin")
        self.assertEqual(self.actions, 2)

    def test_workflows(self):
        workflows = ROOT / ".github/workflows"
        producer = (workflows / "module-ci.yml").read_text(encoding="utf-8")
        workflow = (workflows / "publish-predecessor.yml").read_text()
        name = producer.splitlines()[0].removeprefix("name: ")
        for field in ("workflow_run:", f"workflows: ['{name}']", "types: [completed]",
                      "branches: [main]", "conclusion == 'success'", "event == 'push'",
                      "head_repository.full_name == github.repository", "runs-on: ubuntu-24.04",
                      "permissions: {}", "    permissions:\n      actions: read\n      contents: write",
                      "persist-credentials: false", "scripts/ci/publish_predecessor.py"):
            self.assertIn(field, workflow)
        self.assertNotIn("secrets.", workflow)
        self.assertRegex(workflow, r"actions/checkout@[a-f0-9]{40}\n")
        self.assertEqual(producer.count("github.event_name == 'push' && github.ref == 'refs/heads/main'"), 2)
        self.assertIn("name: source-onboarding-governed-image-${{ github.run_id }}", producer)
        self.assertIn("actions: read", (workflows / "predecessor-return.yml").read_text())


if __name__ == "__main__":
    unittest.main()
