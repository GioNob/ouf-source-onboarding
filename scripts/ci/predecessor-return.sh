#!/usr/bin/env bash
set -euo pipefail

ref=${PREDECESSOR:-20e90de2d8e6aee541243de2abba5a235adb1def}
[[ "$ref" =~ ^[0-9a-fA-F]{7,40}$ ]] || { echo 'Expected a predecessor commit SHA' >&2; exit 1; }
previous=$(git rev-parse --verify "${ref}^{commit}")
candidate=$(git rev-parse --verify 'HEAD^{commit}')
test "$previous" != "$candidate"
test "$candidate" = "${GITHUB_SHA:-$candidate}"

# Predecessor build v1: Central throttling can outlast Resolver's default 30s of backoff.
# Space three retries at 15/30/45s with up to 20% jitter across matrix jobs.
# Maven Resolver honors Retry-After or stops if it exceeds 5m. The build timeouts still bound the steps.
central_retry_interval=$((15000 + RANDOM % 3001))
central_retry_opts=(
  -Daether.connector.http.retryHandler.count.central=3
  "-Daether.connector.http.retryHandler.interval.central=$central_retry_interval"
  -Daether.connector.http.retryHandler.intervalMax.central=300000
)

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
build_revision() {
  local sha=$1 dir="$work/$1"
  mkdir "$dir"
  git -c core.autocrlf=false archive "$sha" | tar -x -C "$dir"
  if [[ "$sha" == "$previous" ]]; then
    local sdk_step='RUN cd authorization-sdk && sha256sum -c SOURCE_SHA256SUMS && timeout --signal=TERM --kill-after=30s 10m mvn -B -ntp clean install'
    local package_step='RUN timeout --signal=TERM --kill-after=30s 15m mvn -B -ntp -DskipTests package'
    local helper=scripts/ci/package-container.sh
    if grep -Fxq "$package_step" "$dir/Dockerfile"; then
      # Apply the candidate's download retry to the legacy build context only.
      test ! -e "$dir/$helper"
      mkdir -p "$dir/scripts/ci"
      git show "$candidate:$helper" > "$dir/$helper"
    fi
    awk -v sdk="$sdk_step" -v package="$package_step" -v helper="$helper" '
      $0 == "ARG MAVEN_OPTS" { has_maven_opts = 1 }
      $0 == sdk && !has_maven_opts { print "ARG MAVEN_OPTS" }
      $0 == package {
        print "COPY " helper " " helper
        sub(/mvn .*/, "bash " helper)
      }
      { print }
    ' "$dir/Dockerfile" > "$work/Dockerfile"
    mv "$work/Dockerfile" "$dir/Dockerfile"
  fi
  docker build --build-arg "MAVEN_OPTS=${central_retry_opts[*]}" --iidfile "$dir.iid" \
    --label "org.opencontainers.image.revision=$sha" "$dir"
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
