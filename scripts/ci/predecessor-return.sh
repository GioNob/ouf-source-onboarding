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

deployed_ref=e3a215a3b11884c84c785062be054b508528bdd7
historical_deployed_ref=1ecfa0a01bb9309dbc5ea75f45662c94b5c69398
ref=${PREDECESSOR:-$deployed_ref}
[[ "$ref" =~ ^[0-9a-fA-F]{7,40}$ ]] || { echo 'Expected a predecessor commit SHA' >&2; exit 1; }
previous=$(git rev-parse --verify "${ref}^{commit}")
candidate=$(git rev-parse --verify 'HEAD^{commit}')
test "$previous" != "$candidate"
test "$candidate" = "${GITHUB_SHA:-$candidate}"

export MAVEN_OPTS="${MAVEN_OPTS:-} ${central_retry_opts[*]}"

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
cache_build="$(dirname "${BASH_SOURCE[0]}")/docker-build-with-maven-cache.sh"

central_parent_pom() {
  # Limit recovery to Maven Central parent POM resolution.
  local coordinates group artifact version
  coordinates=$(sed -nE 's/^.*\[FATAL\] Non-resolvable parent POM .*Could not transfer artifact ([[:alnum:]_.-]+:[[:alnum:]_.-]+:pom:[[:alnum:]_.-]+) from\/to central \(https:\/\/repo\.maven\.apache\.org\/maven2\): status code: 429,.*$/\1/p' "$1" | sort -u)
  [[ "$coordinates" =~ ^([[:alnum:]_-]+\.)*[[:alnum:]_-]+:[[:alnum:]_][[:alnum:]_.-]*:pom:[[:alnum:]_][[:alnum:]_.-]*$ ]] || return 1
  IFS=: read -r group artifact _ version <<< "$coordinates"
  printf 'https://repo.maven.apache.org/maven2/%s/%s/%s/%s-%s.pom\n' "${group//./\/}" "$artifact" "$version" "$artifact" "$version"
}

wait_for_central() {
  local url=$1 deadline=$2 base delay minimum=0 response status retry_after retry_at
  for base in 5 15 60; do
    delay=$((base + RANDOM % (base / 5 + 1)))
    ((delay >= minimum)) || delay=$minimum
    # Keep time for the readiness request and leave the rebuild inside the same budget.
    ((SECONDS + delay + 10 < deadline)) || return 1
    printf 'Maven Central rate-limited the build. Checking the POM again in %ss.\n' "$delay"
    sleep "$delay" || return 1
    response=$(curl --disable --silent --show-error --max-time 10 --output /dev/null \
      --write-out '%{http_code} %header{retry-after}' "$url") || return 1
    read -r status retry_after <<< "$response"
    case "$status" in
      200) return 0 ;;
      429) ;;
      *) return 1 ;;
    esac
    minimum=0
    if [[ "$retry_after" =~ ^[0-9]{1,9}$ ]]; then
      minimum=$((10#$retry_after))
    elif [[ -n "$retry_after" ]]; then
      [[ "$retry_after" =~ [0-9]{2}:[0-9]{2}:[0-9]{2} ]] || return 1
      retry_at=$(date -u -d "$retry_after" +%s) || return 1
      minimum=$((retry_at - $(date -u +%s)))
    fi
  done
  return 1
}

build_revision() {
  local sha=$1 dir="$work/$1"
  local pom image deadline remaining
  local -a status build
  local -a build_args=(--progress=plain --iidfile "$dir.iid" --label "org.opencontainers.image.revision=$sha")
  if [[ ${GITHUB_ACTIONS:-} == true ]]; then
    build=(bash "$cache_build" "$dir" "${build_args[@]}")
  else
    build=(docker build --build-arg MAVEN_OPTS "${build_args[@]}" "$dir")
  fi
  local package_step='RUN timeout --signal=TERM --kill-after=30s 15m mvn -B -ntp -DskipTests package'
  local helper=scripts/ci/package-container.sh
  mkdir "$dir"
  git -c core.autocrlf=false archive "$sha" | tar -x -C "$dir"
  if [[ "$sha" == "$previous" ]]; then
    if grep -Fxq "$package_step" "$dir/Dockerfile"; then
      # Apply the candidate's download retry to the legacy build context only.
      test ! -e "$dir/$helper"
      mkdir -p "$dir/scripts/ci"
      git show "$candidate:$helper" > "$dir/$helper"
      sed -i '/^RUN timeout --signal=TERM --kill-after=30s 15m mvn -B -ntp -DskipTests package$/c\COPY scripts/ci/package-container.sh scripts/ci/package-container.sh\nRUN timeout --signal=TERM --kill-after=30s 15m bash scripts/ci/package-container.sh' "$dir/Dockerfile"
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
  # predecessor-central-parent.v1 allows one rebuild in a 30-minute per-revision
  # budget. This keeps recovery bounded inside the existing 60-minute CI job.
  remaining=$((30 * 60 - 5))
  deadline=$((SECONDS + remaining + 5))
  if timeout --kill-after=5s "${remaining}s" "${build[@]}" 2>&1 | tee "$dir.build.log"; then
    :
  else
    status=("${PIPESTATUS[@]}")
    [[ ${status[*]} == '1 0' ]] || return 1
    pom=$(central_parent_pom "$dir.build.log") || return 1
    if ! wait_for_central "$pom" "$deadline"; then
      echo "Maven Central POM recovery blocked or exhausted for $sha" >&2
      return 1
    fi
    rm -f "$dir.iid"
    remaining=$((deadline - SECONDS - 5))
    ((remaining > 0)) || return 1
    echo "Maven Central POM available. Rebuilding $sha (attempt 2/2)."
    timeout --kill-after=5s "${remaining}s" "${build[@]}"
  fi
  image=$(cat "$dir.iid")
  test "$(docker image inspect --format '{{index .Config.Labels "org.opencontainers.image.revision"}}' "$image")" = "$sha"
  echo "Verified revision $sha, image $image"
}
mode=${PREDECESSOR_MODE:-source}
case "$mode" in
  governed)
    test -z "${PREDECESSOR_IMAGE:-}"
    test "$previous" = "${PREDECESSOR_COMMIT:?}"
    previous_image=${LOADED_PREDECESSOR_IMAGE:?}
    test "$previous_image" = "${PREDECESSOR_IMAGE_ID:?}"
    test "$(docker image inspect --format '{{.Id}}' "$previous_image")" = "$previous_image"
    provenance="ONB-58P-01, immagine governata di Onboarding #81, run ${PREDECESSOR_RUN:?}, artefatto ${PREDECESSOR_ARTIFACT:?}"
    ;;
  source)
    if [[ -n ${PREDECESSOR_IMAGE:-} ]]; then
      [[ "$PREDECESSOR_IMAGE" =~ ^[a-z0-9][a-z0-9./:_-]*@sha256:[0-9a-f]{64}$ ]] || { echo 'Expected a digest-pinned predecessor image' >&2; exit 1; }
      docker pull "$PREDECESSOR_IMAGE"
      previous_image=$(docker image inspect --format '{{.Id}}' "$PREDECESSOR_IMAGE")
      test "$(docker image inspect --format '{{index .Config.Labels "org.opencontainers.image.revision"}}' "$previous_image")" = "$previous"
      echo "Verified deployed revision $previous, reference $PREDECESSOR_IMAGE, image $previous_image"
      provenance="riferimento OCI $PREDECESSOR_IMAGE"
    elif [[ "$previous" == "$deployed_ref" || "$previous" == "$historical_deployed_ref" ]]; then
      test "$previous" = "${PREDECESSOR_COMMIT:-$previous}"
      previous_image=${PREDECESSOR_IMAGE_ID:?Missing governed Onboarding image ID}
      test "$previous_image" = "${LOADED_PREDECESSOR_IMAGE:-$previous_image}"
      test "$(docker image inspect --format '{{.Id}}' "$previous_image")" = "$previous_image"
      provenance='immagine governata di Onboarding'
      if [[ -n ${PREDECESSOR_RUN:-} && -n ${PREDECESSOR_ARTIFACT:-} ]]; then
        provenance+=", run $PREDECESSOR_RUN, artefatto $PREDECESSOR_ARTIFACT"
      fi
    else
      build_revision "$previous"
      previous_image=$(cat "$work/$previous.iid")
      provenance="sorgente, non governato"
    fi
    ;;
  *) echo 'Unknown predecessor mode' >&2; exit 1 ;;
esac
if [[ "$previous" == "$deployed_ref" ]]; then
  export OUF_ONB_RETURN_BASELINE=56
elif [[ "$previous" == "$historical_deployed_ref" ]]; then
  export OUF_ONB_RETURN_BASELINE=49
fi
build_revision "$candidate"
candidate_image=$(cat "$work/$candidate.iid")
summary="D-080 — predecessore \`$previous\` ($provenance), immagine \`$previous_image\`. Candidato \`$candidate\`, immagine \`$candidate_image\`."
echo "$summary"
if [[ -n "${GITHUB_STEP_SUMMARY:-}" ]]; then
  echo "$summary" >> "$GITHUB_STEP_SUMMARY"
fi
node scripts/ci/predecessor-return.mjs "$previous_image" "$candidate_image"
