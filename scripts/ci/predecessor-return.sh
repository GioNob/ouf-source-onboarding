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
  git -c core.autocrlf=false archive "$sha" | tar -x -C "$dir"
  if [[ "$sha" == "$previous" ]]; then
    local package_step='RUN timeout --signal=TERM --kill-after=30s 15m mvn -B -ntp -DskipTests package'
    local helper=scripts/ci/package-container.sh
    if grep -Fxq "$package_step" "$dir/Dockerfile"; then
      # Apply the candidate's download retry to the legacy build context only.
      test ! -e "$dir/$helper"
      mkdir -p "$dir/scripts/ci"
      git show "$candidate:$helper" > "$dir/$helper"
      awk -v step="$package_step" -v helper="$helper" '
        $0 == step {
          print "COPY " helper " " helper
          sub(/mvn .*/, "bash " helper)
        }
        {print}
      ' "$dir/Dockerfile" > "$work/Dockerfile"
      mv "$work/Dockerfile" "$dir/Dockerfile"
    fi
  fi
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
