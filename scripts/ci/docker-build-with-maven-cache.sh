#!/usr/bin/env bash
set -euo pipefail

context=$1
shift
repository="${CI_MAVEN_REPOSITORY:-$HOME/.m2/repository}"
mkdir -p "$repository"
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT

# Inject CI settings into the Maven stage, including when building an archived revision.
awk -v offline="${CI_MAVEN_OFFLINE:-false}" '
  BEGIN {
    cache_mount = "--mount=type=cache,id=${CI_MAVEN_CACHE_ID},target=/root/.m2/repository"
  }
  toupper($1) == "FROM" && $2 ~ /^maven:/ && tolower($3) == "as" && tolower($4) == "build" {
    maven_image = $2
    print
    print "ARG MAVEN_OPTS"
    print "ARG CI_MAVEN_CACHE_ID"
    print "ENV MAVEN_OPTS=\"${MAVEN_OPTS} -Dmaven.repo.local=/root/.m2/repository\""
    if (offline == "true") print "ENV MAVEN_ARGS=--offline"
    print "RUN " cache_mount " --mount=type=bind,from=maven-repository,target=/ci-maven-seed cp -a /ci-maven-seed/. /root/.m2/repository/"
    maven_stage = 1
    next
  }
  toupper($1) == "FROM" && maven_stage {
    print "FROM " maven_image " AS ci-maven-cache-snapshot"
    print "ARG CI_MAVEN_CACHE_ID"
    print "RUN " cache_mount " cp -a /root/.m2/repository /ci-maven-repository" \
          " && find /ci-maven-repository -type f \\( -name \"*.lastUpdated\" -o -name \"*.part\" -o -name \"*.part.lock\" \\) -delete"
    print "FROM scratch AS ci-maven-cache-export"
    print "COPY --from=ci-maven-cache-snapshot /ci-maven-repository/ /"
    maven_stage = 0
    export_stage = 1
  }
  toupper($1) == "RUN" && maven_stage {
    sub(/^[[:space:]]*[^[:space:]]+[[:space:]]+/, "")
    print "RUN " (offline == "true" ? "--network=none " : "") cache_mount " " $0
    next
  }
  { print }
  END { if (!export_stage || maven_stage) exit 1 }
' "$context/Dockerfile" > "$work/Dockerfile" || {
  printf 'Expected a Maven build stage followed by a runtime stage in %s\n' "$context/Dockerfile" >&2
  exit 1
}

# The unique mount survives a failed RUN and is shared only by these two builds.
build_args=(--file "$work/Dockerfile" --build-arg MAVEN_OPTS --build-arg "CI_MAVEN_CACHE_ID=${work##*/}")
build_status=0
docker build "${build_args[@]}" --build-context "maven-repository=$repository" "$@" "$context" || build_status=$?

# The export stage reads the mount without depending on a successful Maven layer.
cache_status=0
if docker build "${build_args[@]}" --build-context "maven-repository=$repository" \
    --target ci-maven-cache-export --output "type=local,dest=$work/repository" "$context"; then
  cp -R "$work/repository/." "$repository/" || cache_status=$?
else
  cache_status=$?
fi
if (( build_status != 0 )); then
  exit "$build_status"
fi
exit "$cache_status"
