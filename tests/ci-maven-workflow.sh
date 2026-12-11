#!/usr/bin/env bash
set -euo pipefail

cd "$(dirname "${BASH_SOURCE[0]}")/.."

workflow_step() {
  awk -v step="$2" '
    $0 == step { found = 1; next }
    found && /^      - / { exit }
    found { print }
  ' "$1"
}

test_cache_saved_after_failed_build_step() {
  local workflow=$1 build_step=$2 check_step=${3:-} restore save primary prefix check
  local failure_guard="        if: \${{ !cancelled() && steps.maven-cache.outcome == 'success' && steps.maven-cache.outputs.cache-hit != 'true' }}"
  restore=$(workflow_step "$workflow" '      - uses: actions/cache/restore@v4')
  save=$(workflow_step "$workflow" '      - uses: actions/cache/save@v4')
  primary=$(sed -n 's/^          key: //p' <<< "$restore")
  prefix=$(sed -n '/^          restore-keys: |$/{n;s/^ *//;p;}' <<< "$restore")
  if [[ -n $check_step ]]; then
    check=$(workflow_step "$workflow" "      - name: $check_step")
    grep -Fxq '        id: maven-cache-contents' <<< "$check"
    grep -Fxq "$failure_guard" <<< "$check"
    failure_guard="        if: \${{ !cancelled() && steps.maven-cache-contents.outputs.has-artifacts == 'true' }}"
  fi

  # A failed build must reach save, and a different run must be able to restore its cache.
  if ! awk -v build_step="$build_step" -v check_step="$check_step" '
    /^      - uses: actions\/cache\/restore@v4$/ { restore = NR }
    $0 == "      - name: " build_step { build = NR }
    $0 == "      - name: " check_step { check = NR }
    /^      - uses: actions\/cache\/save@v4$/ { save = NR }
    END { exit !(restore && restore < build && build < save && (!length(check_step) || (build < check && check < save))) }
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

test_predecessor_uses_module_cache() {
  local module_restore predecessor_restore module_prefix module_fallback
  module_restore=$(workflow_step .github/workflows/module-ci.yml '      - uses: actions/cache/restore@v4')
  predecessor_restore=$(workflow_step .github/workflows/predecessor-return-matrix.yml '      - uses: actions/cache/restore@v4')
  module_prefix=$(sed -n '/^          restore-keys: |$/{n;p;}' <<< "$module_restore")
  if [[ -z $module_prefix ]] || ! grep -Fxq "$module_prefix" <<< "$predecessor_restore"; then
    printf 'A cold predecessor matrix entry cannot restore the Maven cache from module CI\n' >&2
    return 1
  fi
  module_fallback='            ${{ runner.os }}-${{ runner.arch }}-maven-module-ci-'
  if ! grep -Fxq "$module_fallback" <<< "$module_restore" \
      || ! grep -Fxq "$module_fallback" <<< "$predecessor_restore"; then
    printf 'A POM change prevents reuse of earlier module CI Maven dependencies\n' >&2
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
  test_cache_saved_after_failed_build_step .github/workflows/predecessor-return-matrix.yml \
    'Resolve both images and exercise the return on candidate data' 'Check for reusable Maven artifacts'
  test_predecessor_uses_module_cache
  if [[ ${1:-} != --workflow-only ]]; then
    bash tests/ci-maven-cache.sh
  fi
fi
if [[ ${1:-} != --cache-only && ${1:-} != --workflow-only ]]; then
  test_retry_after_360_seconds .github/workflows/module-ci.yml 429 &
  rate_limit_test=$!
  test_retry_after_360_seconds .github/workflows/predecessor-return-matrix.yml 503 &
  unavailable_test=$!
  retry_status=0
  wait "$rate_limit_test" || retry_status=1
  wait "$unavailable_test" || retry_status=1
  exit "$retry_status"
fi
