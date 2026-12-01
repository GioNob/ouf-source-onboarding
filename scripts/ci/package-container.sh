#!/usr/bin/env bash
set -euo pipefail

if (($# == 0)); then set -- -DskipTests package; fi

log=$(mktemp)
trap 'rm -f "$log"' EXIT

osgeo_download_interrupted() {
  awk '
    /^\[ERROR\] Failed to execute goal on project source-onboarding: Could not resolve dependencies / { resolution = 1; next }
    /^\[ERROR\] dependency: / {
      if (artifact || $3 !~ /^org\.geotools:/) other = 1
      artifact = $3
      next
    }
    /^\[ERROR\][[:space:]]+Could not transfer artifact / {
      if ($6 == artifact && / from\/to osgeo-release / &&
          (/: Premature end of Content-Length delimited message body/ || /: Remote host terminated the handshake$/)) interrupted = 1
      else other = 1
      next
    }
    /^\[ERROR\][[:space:]]+Could not find artifact / && $6 == artifact && / in central \(/ { next }
    $1 == "[ERROR]" && $2 == artifact && / was not found in https:\/\/repo\.maven\.apache\.org\/maven2 during a previous attempt/ { next }
    /^\[ERROR\][[:space:]]*(-> \[Help 1\]|\[Help 1\] |To see the full stack trace|Re-run Maven|For more information|$)/ { next }
    /^\[ERROR\]/ { other = 1 }
    END { exit !(resolution && interrupted && !other) }
  ' "$log"
}

# CI package v2: OSGeo can close the TLS handshake or truncate the dependency download.
# Keep the local Maven repository across four attempts within the calling CI step budget (15m container, 20m verify).
for delay in 5 15 60 0; do
  if mvn -B -ntp "$@" 2>&1 | tee "$log"; then
    exit 0
  else
    status=("${PIPESTATUS[@]}")
  fi
  if ((status[1] != 0)); then
    exit "${status[1]}"
  fi
  if ((delay == 0)) || ! osgeo_download_interrupted; then
    exit "${status[0]}"
  fi
  wait_seconds=$((delay + RANDOM % (delay / 5 + 1)))
  echo "OSGeo download interrupted. Retrying in ${wait_seconds}s."
  sleep "$wait_seconds"
done
