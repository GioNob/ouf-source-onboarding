#!/usr/bin/env bash
set -euo pipefail

ref=${PREDECESSOR:-82aabaa46eb015e79441b249b4308787866f34c0}
[[ "$ref" =~ ^[0-9a-fA-F]{7,40}$ ]] || { echo 'Expected a predecessor commit SHA' >&2; exit 1; }
previous=$(git rev-parse --verify "${ref}^{commit}")
candidate=$(git rev-parse --verify 'HEAD^{commit}')
test "$previous" != "$candidate"
test "$candidate" = "${GITHUB_SHA:-$candidate}"

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
cache_build="$(dirname "${BASH_SOURCE[0]}")/docker-build-with-maven-cache.sh"
build_revision() {
  local sha=$1 dir="$work/$1"
  mkdir "$dir"
  git archive "$sha" | tar -x -C "$dir"
  if [[ ${GITHUB_ACTIONS:-} == true ]]; then
    bash "$cache_build" "$dir" --iidfile "$dir.iid" --label "org.opencontainers.image.revision=$sha"
  else
    docker build --iidfile "$dir.iid" --label "org.opencontainers.image.revision=$sha" "$dir"
  fi
  local image
  image=$(cat "$dir.iid")
  test "$(docker image inspect --format '{{index .Config.Labels "org.opencontainers.image.revision"}}' "$image")" = "$sha"
  echo "Verified revision $sha, image $image"
}
if [[ -n ${PREDECESSOR_IMAGE:-} ]]; then
  [[ "$PREDECESSOR_IMAGE" =~ ^[a-z0-9][a-z0-9./:_-]*@sha256:[0-9a-f]{64}$ ]] || { echo 'Expected a digest-pinned predecessor image' >&2; exit 1; }
  docker pull "$PREDECESSOR_IMAGE"
  deployed_id=$(docker image inspect --format '{{.Id}}' "$PREDECESSOR_IMAGE")
  test "$(docker image inspect --format '{{index .Config.Labels "org.opencontainers.image.revision"}}' "$deployed_id")" = "$previous"
  echo "Verified deployed revision $previous, reference $PREDECESSOR_IMAGE, image $deployed_id"
  printf '%s\n' "$deployed_id" > "$work/$previous.iid"
else
  build_revision "$previous"
fi
build_revision "$candidate"
node scripts/ci/predecessor-return.mjs "$(cat "$work/$previous.iid")" "$(cat "$work/$candidate.iid")"
