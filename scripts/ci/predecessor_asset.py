"""Shared GitHub reads for D-130. Never substitute another run or repack a ZIP."""
import hashlib
import json
import subprocess
from urllib.parse import quote

REPO = "GioNob/ouf-source-onboarding"
BASE = f"repos/{REPO}"


def require(condition, message):
    if not condition:
        raise SystemExit(message)


def sha256(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def api(path, *, optional=False):
    result = subprocess.run(["gh", "api", f"{BASE}/{path}"], capture_output=True)
    if optional and result.returncode and b"(HTTP 404)" in result.stderr:
        return None
    require(result.returncode == 0, f"GitHub lookup failed for {path}")
    return json.loads(result.stdout)


def release_info(tag):
    release = api(f"releases/tags/{quote(tag, safe='')}", optional=True)
    if release is not None:
        require(release["tag_name"] == tag and release["prerelease"] and not release["draft"],
                "Unexpected predecessor release")
    return release


def download_asset(release, bundle):
    if release is None or not any(a["name"] == bundle.name for a in release["assets"]):
        return False
    subprocess.run(["gh", "release", "download", release["tag_name"], "-R", REPO,
                    "-p", bundle.name, "-D", bundle.parent], check=True)
    return True


def download_artifact(run, bundle):
    name = f"source-onboarding-governed-image-{run}"
    listing = api(f"actions/runs/{run}/artifacts?name={name}")
    require(listing["total_count"] == len(listing["artifacts"]) == 1,
            "Expected one governed image artifact")
    artifact = listing["artifacts"][0]
    require(artifact["name"] == name and str(artifact["workflow_run"]["id"]) == run
            and artifact["expired"] is False, "Wrong or expired governed image artifact")
    with bundle.open("xb") as dest:
        subprocess.run(["gh", "api", f"{BASE}/actions/artifacts/{artifact['id']}/zip"],
                       stdout=dest, check=True)
    digest = sha256(bundle)
    require(artifact["digest"] == f"sha256:{digest}", "Actions digest mismatch")
    return artifact["id"], digest
