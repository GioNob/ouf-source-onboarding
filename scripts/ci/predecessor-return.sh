#!/usr/bin/env bash
set -euo pipefail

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

if [[ "${1:-}" == --warm-sdk-maven ]]; then
  sdk_maven=${2:?Missing SDK Maven repository path}
  maven_image=$(awk '$1 == "FROM" && $3 == "AS" && $4 == "build" { print $2; exit }' Dockerfile)
  test -n "$maven_image"
  mkdir -p "$sdk_maven"
  # Write repository provenance with the same Maven Resolver as the image builds.
  # Share external dependencies. Each image installs its SDK from its own verified sources.
  exec docker run --rm --user "$(id -u):$(id -g)" \
    --env HOME=/tmp --env "MAVEN_OPTS=-Duser.home=/tmp ${central_retry_opts[*]}" \
    --mount "type=bind,source=$PWD,target=/build" \
    --mount "type=bind,source=$(realpath "$sdk_maven"),target=/maven-repository" \
    --workdir /build --entrypoint bash "$maven_image" scripts/install-authorization-sdk.sh \
    -Dmaven.repo.local=/maven-repository -Dmaven.install.skip=true
fi

ref=${PREDECESSOR:-20e90de2d8e6aee541243de2abba5a235adb1def}
[[ "$ref" =~ ^[0-9a-fA-F]{7,40}$ ]] || { echo 'Expected a predecessor commit SHA' >&2; exit 1; }
previous=$(git rev-parse --verify "${ref}^{commit}")
candidate=$(git rev-parse --verify 'HEAD^{commit}')
test "$previous" != "$candidate"
test "$candidate" = "${GITHUB_SHA:-$candidate}"

sdk_maven=${OUF_PREDECESSOR_SDK_MAVEN:-}
build_context=()
if [[ -n "$sdk_maven" ]]; then
  test -d "$sdk_maven"
  build_context=(--build-context "sdk-maven=$sdk_maven")
fi

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
build_revision() {
  local sha=$1 dir="$work/$1"
  local sdk_step='RUN cd authorization-sdk && sha256sum -c SOURCE_SHA256SUMS && timeout --signal=TERM --kill-after=30s 10m mvn -B -ntp clean install'
  local package_step='RUN timeout --signal=TERM --kill-after=30s 15m mvn -B -ntp -DskipTests package'
  local helper=scripts/ci/package-container.sh legacy=0
  mkdir "$dir"
  git -c core.autocrlf=false archive "$sha" | tar -x -C "$dir"
  if [[ "$sha" == "$previous" ]]; then
    legacy=1
    if grep -Fxq "$package_step" "$dir/Dockerfile"; then
      # Apply the candidate's download retry to the legacy build context only.
      test ! -e "$dir/$helper"
      mkdir -p "$dir/scripts/ci"
      git show "$candidate:$helper" > "$dir/$helper"
    fi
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
  awk -v sdk="$sdk_step" -v package="$package_step" -v helper="$helper" \
    -v legacy="$legacy" -v seed="${sdk_maven:+1}" '
    $0 == "ARG MAVEN_OPTS" { has_maven_opts = 1 }
    $0 == sdk {
      if (legacy && !has_maven_opts) print "ARG MAVEN_OPTS"
      if (seed) print "COPY --from=sdk-maven / /root/.m2/repository/"
    }
    legacy && $0 == package {
      print "COPY " helper " " helper
      sub(/mvn .*/, "bash " helper)
    }
    { print }
  ' "$dir/Dockerfile" > "$work/Dockerfile"
  mv "$work/Dockerfile" "$dir/Dockerfile"
  docker build --build-arg "MAVEN_OPTS=${central_retry_opts[*]}" --iidfile "$dir.iid" \
    --label "org.opencontainers.image.revision=$sha" "${build_context[@]}" "$dir"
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
