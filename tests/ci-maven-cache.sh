#!/usr/bin/env bash
set -euo pipefail

cd "$(dirname "${BASH_SOURCE[0]}")/.."

test_retry_after_360_seconds() {
  local workflow limit limits
  for workflow in .github/workflows/{module-ci,predecessor-return}.yml; do
    # Every job that sets Maven options must keep the limit.
    limits=$(sed -n 's/^[[:space:]]*-Daether\.connector\.http\.retryHandler\.intervalMax=\([^[:space:]]*\)$/\1/p' "$workflow")
    for limit in ${limits:-missing}; do
      if [[ ! $limit =~ ^[0-9]+$ ]] || (( limit < 360000 )); then
        printf '%s does not allow Resolver 1.9.24 to honor Retry-After: 360\n' "$workflow" >&2
        return 1
      fi
    done
  done
}

test_failed_build_preserves_downloads() (
  work=$(mktemp -d)
  trap 'rm -rf "$work"' EXIT
  mkdir -p "$work/context" "$work/repository"
  printf 'seeded\n' > "$work/repository/seed.jar"
  {
    head -n 1 Dockerfile
    cat <<'DOCKERFILE'
RUN test "$(cat /root/.m2/repository/seed.jar)" = seeded \
    && printf 'downloaded\n' > /root/.m2/repository/complete.jar \
    && touch /root/.m2/repository/pending.jar.part /root/.m2/repository/pending.jar.lastUpdated \
    && exit 23
FROM scratch
COPY --from=build /etc/os-release /os-release
DOCKERFILE
  } > "$work/context/Dockerfile"

  if CI_MAVEN_REPOSITORY="$work/repository" bash scripts/ci/docker-build-with-maven-cache.sh \
      "$work/context" --iidfile "$work/image.iid"; then
    printf 'The simulated Maven failure was masked\n' >&2
    return 1
  fi
  test ! -e "$work/image.iid"
  test "$(cat "$work/repository/complete.jar")" = downloaded
  test "$(cat "$work/repository/seed.jar")" = seeded
  test ! -e "$work/repository/pending.jar.part"
  test ! -e "$work/repository/pending.jar.lastUpdated"
)

test_retry_after_360_seconds
if [[ ${1:-} != --retry-only ]]; then
  test_failed_build_preserves_downloads
fi
