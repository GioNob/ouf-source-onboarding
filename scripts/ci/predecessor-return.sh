#!/usr/bin/env bash
set -euo pipefail

ref=${PREDECESSOR:-20e90de2d8e6aee541243de2abba5a235adb1def}
[[ "$ref" =~ ^[0-9a-fA-F]{7,40}$ ]] || { echo 'Expected a predecessor commit SHA' >&2; exit 1; }
previous=$(git rev-parse --verify "${ref}^{commit}")
candidate=$(git rev-parse --verify 'HEAD^{commit}')
test "$previous" != "$candidate"
test "$candidate" = "${GITHUB_SHA:-$candidate}"

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
build_revision() {
  local sha=$1 dir="$work/$1"
  mkdir "$dir"
  git archive "$sha" | tar -x -C "$dir"
  docker build --iidfile "$dir.iid" --label "org.opencontainers.image.revision=$sha" "$dir"
  local image
  image=$(cat "$dir.iid")
  test "$(docker image inspect --format '{{index .Config.Labels "org.opencontainers.image.revision"}}' "$image")" = "$sha"
  echo "Verified revision $sha, image $image"
}
if [[ "$previous" == 20e90de2d8e6aee541243de2abba5a235adb1def ]]; then
  previous_image=${PREDECESSOR_IMAGE_ID:?Missing governed image ID}
  test "$(docker image inspect --format '{{.Id}}' "$previous_image")" = "$previous_image"
else
  build_revision "$previous"
  previous_image=$(cat "$work/$previous.iid")
fi
build_revision "$candidate"
node scripts/ci/predecessor-return.mjs "$previous_image" "$(cat "$work/$candidate.iid")"
