#!/usr/bin/env bash
set -euo pipefail

cd "$(dirname "${BASH_SOURCE[0]}")/.."

workflow_step() {
  awk -v action="$2" '
    $0 == "      - uses: actions/cache/" action "@v4" { found = 1; next }
    found && /^      - / { exit }
    found { print }
  ' "$1"
}

test_cache_saved_after_failed_build_step() {
  local workflow=$1 build_step=$2 restore save primary prefix
  local failure_guard="        if: \${{ !cancelled() && steps.maven-cache.outcome == 'success' && steps.maven-cache.outputs.cache-hit != 'true' }}"
  restore=$(workflow_step "$workflow" restore)
  save=$(workflow_step "$workflow" save)
  primary=$(sed -n 's/^          key: //p' <<< "$restore")
  prefix=$(sed -n '/^          restore-keys: |$/{n;s/^ *//;p;}' <<< "$restore")

  # A failed build must reach save, and a different run must be able to restore its cache.
  if ! awk -v build_step="$build_step" '
    /^      - uses: actions\/cache\/restore@v4$/ { restore = NR }
    $0 == "      - name: " build_step { build = NR }
    /^      - uses: actions\/cache\/save@v4$/ { save = NR }
    END { exit !(restore && restore < build && build < save) }
  ' "$workflow" \
      || ! grep -Fxq '        id: maven-cache' <<< "$restore" \
      || ! grep -Fxq "$failure_guard" <<< "$save" \
      || ! grep -Fxq '          key: ${{ steps.maven-cache.outputs.cache-primary-key }}' <<< "$save" \
      || ! grep -Fxq '          path: ~/.m2/repository' <<< "$restore" \
      || ! grep -Fxq '          path: ~/.m2/repository' <<< "$save" \
      || [[ -z $prefix || $primary != "$prefix"'${{ github.run_id }}-${{ github.run_attempt }}' ]]; then
    printf '%s does not save Maven downloads after a failed build for restore by a later run\n' "$workflow" >&2
    return 1
  fi
}

test_retry_after_360_seconds() {
  local workflow=$1 status=$2 image options
  image=$(awk 'NR == 1 { print $2 }' Dockerfile)
  options=$(awk '
    /^[[:space:]]*MAVEN_OPTS: >-$/ { found = 1; next }
    found && $1 !~ /^-D/ { exit }
    found { sub(/^[[:space:]]+/, ""); print }
  ' "$workflow" | paste -sd ' ' -)
  test -n "$options"
  docker run --rm --network none --env "MAVEN_OPTS=$options" \
    --mount "type=bind,source=$PWD/tests/CiMavenRetryAfter.java,target=/test/CiMavenRetryAfter.java,readonly" \
    "$image" java /test/CiMavenRetryAfter.java "$status"
}

if [[ ${1:-} != --retry-only ]]; then
  test_cache_saved_after_failed_build_step .github/workflows/module-ci.yml 'Build non-root container'
  test_cache_saved_after_failed_build_step .github/workflows/predecessor-return.yml 'Build both revisions and exercise the return on candidate data'
  if [[ ${1:-} != --workflow-only ]]; then
    bash tests/ci-maven-cache.sh
  fi
fi
if [[ ${1:-} != --cache-only && ${1:-} != --workflow-only ]]; then
  test_retry_after_360_seconds .github/workflows/module-ci.yml 429 &
  rate_limit_test=$!
  test_retry_after_360_seconds .github/workflows/predecessor-return.yml 503 &
  unavailable_test=$!
  retry_status=0
  wait "$rate_limit_test" || retry_status=1
  wait "$unavailable_test" || retry_status=1
  exit "$retry_status"
fi
