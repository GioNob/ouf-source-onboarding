#!/usr/bin/env bash
set -euo pipefail

context=$1
shift
repository="$HOME/.m2/repository"
mkdir -p "$repository"
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT

# Inject CI settings into the Maven stage, including when building an archived revision.
awk '
  toupper($1) == "FROM" && $2 ~ /^maven:/ && tolower($3) == "as" && tolower($4) == "build" {
    print
    print "ARG MAVEN_OPTS"
    print "COPY --from=ci-maven-cache / /root/.m2/repository/"
    maven_stage = 1
    next
  }
  toupper($1) == "FROM" && maven_stage {
    print "FROM scratch AS ci-maven-cache-export"
    print "COPY --from=build /root/.m2/repository/ /"
    maven_stage = 0
    export_stage = 1
  }
  { print }
  END { if (!export_stage || maven_stage) exit 1 }
' "$context/Dockerfile" > "$work/Dockerfile" || {
  printf 'Expected a Maven build stage followed by a runtime stage in %s\n' "$context/Dockerfile" >&2
  exit 1
}

build_args=(--file "$work/Dockerfile" --build-context "ci-maven-cache=$repository" --build-arg MAVEN_OPTS)
docker build "${build_args[@]}" --target ci-maven-cache-export --output "type=local,dest=$work/repository" "$context"
# Both targets see the same inputs so BuildKit can reuse the Maven layers.
docker build "${build_args[@]}" "$@" "$context"
cp -R "$work/repository/." "$repository/"
