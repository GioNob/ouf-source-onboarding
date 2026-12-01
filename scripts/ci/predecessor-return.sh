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
    build=(docker build "${build_args[@]}" "$dir")
  fi
  mkdir "$dir"
  git archive "$sha" | tar -x -C "$dir"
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
case "${PREDECESSOR_MODE:-source}" in
  governed)
    test -z "${PREDECESSOR_IMAGE:-}"
    test "$previous" = "${PREDECESSOR_COMMIT:?}"
    previous_image=${LOADED_PREDECESSOR_IMAGE:?}
    test "$previous_image" = "${PREDECESSOR_IMAGE_ID:?}"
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
    else
      build_revision "$previous"
      previous_image=$(cat "$work/$previous.iid")
      provenance="sorgente, non governato"
    fi
    ;;
  *) echo 'Unknown predecessor mode' >&2; exit 1 ;;
esac
build_revision "$candidate"
candidate_image=$(cat "$work/$candidate.iid")
summary="D-080 — predecessore \`$previous\` ($provenance), immagine \`$previous_image\`. Candidato \`$candidate\`, immagine \`$candidate_image\`."
echo "$summary"
if [[ -n "${GITHUB_STEP_SUMMARY:-}" ]]; then
  echo "$summary" >> "$GITHUB_STEP_SUMMARY"
fi
node scripts/ci/predecessor-return.mjs "$previous_image" "$candidate_image"
