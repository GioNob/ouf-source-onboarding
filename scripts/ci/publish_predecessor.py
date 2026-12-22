"""Preserve a successful main build without executing its contents."""
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
from tempfile import TemporaryDirectory
from zipfile import ZipFile

from predecessor_asset import (REPO, api, download_artifact, download_asset,
                               release_info, require, sha256)


def verify_image(bundle, run, commit):
    tree = api(f"git/commits/{commit}")["tree"]["sha"]
    with ZipFile(bundle) as files:
        manifest = json.loads(files.read("manifest.json"))
        expected = {
            "schema": "ouf.onboarding-tested-image.v1", "repository": REPO,
            "reviewedSourceCommit": commit, "testedCommit": commit, "testedTree": tree,
            "workflowRunId": run, "imageRevisionLabel": commit,
            "imageTag": f"ouf-source-onboarding:{commit}", "archiveName": "image.tar.gz",
        }
        require(expected.items() <= manifest.items(), "Governed manifest identity mismatch")
        image = manifest["imageId"]
        require(re.fullmatch(r"sha256:[0-9a-f]{64}", image), "Invalid image ID")
        with files.open("image.tar.gz") as archive:
            require(hashlib.file_digest(archive, "sha256").hexdigest() == manifest["archiveSha256"],
                    "Governed archive checksum mismatch")
    return image


def publish(work, run, commit):
    require(re.fullmatch("[0-9]+", run) and re.fullmatch("[0-9a-f]{40}", commit),
            "Invalid source run or commit")
    source = api(f"actions/runs/{run}")
    require(source["head_sha"] == commit and source["head_branch"] == "main"
            and source["conclusion"] == "success" and source["event"] == "push"
            and source["path"] == ".github/workflows/module-ci.yml"
            and source["head_repository"]["full_name"] == REPO, "Unexpected source run")
    tag = f"predecessor/onboarding-{commit[:7]}"
    bundle = work / f"source-onboarding-governed-image-{run}.zip"
    artifact, digest = download_artifact(run, bundle)
    image = verify_image(bundle, run, commit)
    release = release_info(tag)
    ref = api(f"git/ref/tags/{tag}", optional=True)
    require((ref is None and release is None) or (ref and ref["object"]["sha"] == commit),
            "Predecessor tag collision")
    readback = work / "readback" / bundle.name
    readback.parent.mkdir()
    if download_asset(release, readback):
        require(sha256(readback) == digest, "Predecessor asset collision")
        print("GIA_PRESENTE", tag, digest)
        return
    if release is None:
        notes = work / "notes.md"
        notes.write_text(
            f"Onboarding predecessor (D-130)\n\n- commit: {commit}\n- run: {run}\n"
            f"- artifact: {artifact} ({bundle.stem})\n- SHA-256 zip: {digest}\n"
            f"- digest Actions: sha256:{digest}\n- image ID: {image}\n", encoding="utf-8")
        subprocess.run(["gh", "release", "create", tag, "-R", REPO, "--target", commit,
                        "--prerelease", "--latest=false", "--title", tag, "--notes-file", notes],
                       check=True)
    subprocess.run(["gh", "release", "upload", tag, bundle, "-R", REPO], check=True)
    # Byte equality also covers the verified manifest, image ID and archive.
    require(download_asset(release_info(tag), readback) and sha256(readback) == digest,
            "Predecessor readback mismatch")
    print("CONSERVATO", tag, bundle.name, digest)


if __name__ == "__main__":
    with TemporaryDirectory() as directory:
        publish(Path(directory), os.environ["SOURCE_RUN"], os.environ["SOURCE_SHA"])
