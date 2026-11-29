#!/usr/bin/env bash
set -euo pipefail

ref=${PREDECESSOR:-20e90de2d8e6aee541243de2abba5a235adb1def}
[[ "$ref" =~ ^[0-9a-fA-F]{7,40}$ ]] || { echo 'Expected a predecessor commit SHA' >&2; exit 1; }
previous=$(git rev-parse --verify "${ref}^{commit}")
candidate=$(git rev-parse --verify 'HEAD^{commit}')
test "$previous" != "$candidate"
test "$candidate" = "${GITHUB_SHA:-$candidate}"

# Predecessor build v2: a cold SDK download hit Central's 429 after the v1 retry budget.
# Five retries at 25/50/75/100/125s, with up to 20% jitter, spend at most 450s
# in fallback waits for one request. Resolver honors Retry-After up to 5m per wait.
# The existing 10m SDK and 15m package timeouts bound all requests in each step.
central_retry_interval=$((25000 + RANDOM % 5001))
central_retry_opts=(
  -Daether.connector.http.retryHandler.count.central=5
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
    # Require the complete historical APT block before patching this build context.
    if grep -Fxq 'RUN apt-get -o Acquire::Retries=0 update \' "$dir/Dockerfile"; then
      patch --batch --forward --fuzz=0 --no-backup-if-mismatch "$dir/Dockerfile" <<'PATCH'
@@ -13,3 +13,4 @@
-RUN apt-get -o Acquire::Retries=0 update \
+RUN sed -i -E 's#http://(archive|security)\.ubuntu\.com/#https://\1.ubuntu.com/#g' /etc/apt/sources.list.d/ubuntu.sources \
+ && apt-get -o Acquire::Retries=0 update --error-on=any \
  && apt-get -o Acquire::Retries=0 install -y --no-install-recommends --only-upgrade apt=3.2.1ubuntu0.1 libapt-pkg7.0=3.2.1ubuntu0.1 \
  && rm -rf /var/lib/apt/lists/*
PATCH
    fi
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
