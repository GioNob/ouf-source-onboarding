"""Verify the pinned Onboarding release asset and return its loaded Docker image ID."""
from predecessor_asset import (REPO, download_artifact, download_asset, release_info,
                               require, sha256)
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
from tempfile import TemporaryDirectory
from zipfile import ZipFile


def output(*args):
    return subprocess.check_output(args, text=True).strip()


def acquire_bundle(release, run, bundle, expected, *, allow_lookup=True):
    if not allow_lookup:
        subprocess.run(["gh", "release", "download", release, "--repo", REPO,
                        "--pattern", bundle.name, "--dir", bundle.parent], check=True, stdout=sys.stderr)
    elif not download_asset(release_info(release), bundle):
        download_artifact(run, bundle)
    require(sha256(bundle) == expected, "Governed ZIP checksum mismatch")


def load_predecessor(work):
    repository = REPO
    commit = os.environ["PREDECESSOR_COMMIT"]
    run = os.environ["PREDECESSOR_RUN"]
    release = os.environ["PREDECESSOR_RELEASE"]
    image = os.environ["PREDECESSOR_IMAGE_ID"]
    tree = output("git", "rev-parse", "--verify", commit + "^{tree}")

    asset = f"source-onboarding-governed-image-{run}.zip"
    bundle = work / asset
    event = os.getenv("GITHUB_EVENT_NAME")
    allow_lookup = event == "workflow_dispatch" or (
        event == "push" and os.getenv("GITHUB_REF") == "refs/heads/main")
    acquire_bundle(release, run, bundle, os.environ["PREDECESSOR_ZIP_SHA256"],
                   allow_lookup=allow_lookup)

    archive = work / "image.tar.gz"
    with ZipFile(bundle) as files:
        manifest = json.loads(files.read("manifest.json"))
        revision = manifest["testedCommit"]  # PR test merge, distinct from the reviewed head.
        tag = f"ouf-source-onboarding:{revision}"
        require(manifest["schema"] == "ouf.onboarding-tested-image.v1" and
                manifest["repository"] == repository, "Unexpected image producer")
        require(manifest["reviewedSourceCommit"] == commit and manifest["testedTree"] == tree and
                manifest["workflowRunId"] == run, "Predecessor commit, tree or run mismatch")
        require(re.fullmatch(r"[0-9a-f]{40}", revision) and manifest["imageRevisionLabel"] == revision
                and manifest["imageTag"] == tag and manifest["imageId"] == image,
                "Predecessor image identity mismatch")
        require(manifest["archiveName"] == archive.name, "Unexpected image archive")
        with files.open(archive.name) as source, archive.open("wb") as dest:
            shutil.copyfileobj(source, dest)
    require(sha256(archive) == manifest["archiveSha256"], "Image archive checksum mismatch")

    subprocess.run(["docker", "load", "-i", archive], check=True, stdout=sys.stderr)
    require(output("docker", "image", "inspect", tag, "--format", "{{.Id}}") == image,
            "Loaded image ID differs from the installed release pin")
    require(output("docker", "image", "inspect", image, "--format",
                   '{{index .Config.Labels "org.opencontainers.image.revision"}}') == revision,
            "Loaded image revision differs from the tested commit")
    return image


if __name__ == "__main__":
    with TemporaryDirectory() as directory:
        print("image=" + load_predecessor(Path(directory)))
