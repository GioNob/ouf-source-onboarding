#!/usr/bin/env bash
set -euo pipefail

repo=.pairwise/ingestion-predecessor
revision=${INGESTION_PREDECESSOR_COMMIT:?Missing Ingestion source commit}
tree=0f815abdb41a6d96ab77beef68b9988d69586d07
test "$(git -C "$repo" rev-parse --verify 'HEAD^{commit}')" = "$revision"
test "$(git -C "$repo" rev-parse --verify 'HEAD^{tree}')" = "$tree"

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
context="$work/source"
mkdir "$context"
git -C "$repo" -c core.autocrlf=false archive "$revision" | tar -x -C "$context"

# Base image digests recorded in the PR 56 java21-postgresql17 Docker build log.
# Keep the pinned source Dockerfile's build and entrypoint, including its SDK source check.
dockerfile="$context/Dockerfile"
grep -Fxq 'FROM maven:3.9.11-eclipse-temurin-21 AS build' "$dockerfile"
grep -Fxq 'FROM eclipse-temurin:21-jre-alpine' "$dockerfile"
sed -i \
  -e 's/^FROM maven:3\.9\.11-eclipse-temurin-21 AS build$/FROM maven:3.9.11-eclipse-temurin-21@sha256:6fdc855a6ed81d288ca7ca37ac6ff5e9308b612485c0801d70b25a858c83d237 AS build/' \
  -e 's/^FROM eclipse-temurin:21-jre-alpine$/FROM eclipse-temurin:21-jre-alpine@sha256:5d7689f47d670aca766b9503a70bccc2d73b4eb9221ae8f714ae958313c4ce70/' \
  "$dockerfile"

bash "$(dirname "${BASH_SOURCE[0]}")/docker-build-with-maven-cache.sh" "$context" \
  --progress=plain --iidfile "$work/image.iid" \
  --label "org.opencontainers.image.revision=$revision" \
  --label "org.opencontainers.image.source=https://github.com/GioNob/ouf-ingestion-runtime" \
  --label "it.comune.trieste.ouf.git-tree=$tree" >&2
image=$(cat "$work/image.iid")
[[ "$image" =~ ^sha256:[0-9a-f]{64}$ ]]
test "$(docker image inspect --format '{{.Id}}' "$image")" = "$image"
test "$(docker image inspect --format '{{index .Config.Labels "org.opencontainers.image.revision"}}' "$image")" = "$revision"
test "$(docker image inspect --format '{{index .Config.Labels "it.comune.trieste.ouf.git-tree"}}' "$image")" = "$tree"
test "$(docker image inspect --format '{{.Config.User}}' "$image")" = '10002:10002'
printf 'Rebuilt Ingestion commit %s, Git tree %s, image %s\n' "$revision" "$tree" "$image" >&2
printf 'image=%s\n' "$image"
