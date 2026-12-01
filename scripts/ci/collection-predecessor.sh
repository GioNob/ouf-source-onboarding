#!/usr/bin/env bash
set -euo pipefail
repo=.pairwise/ingestion-predecessor
revision=c91d215202dcfb15ba6688bad912f1e37fb91d0a
test "$(git -C "$repo" rev-parse HEAD)" = "$revision"
work=$(mktemp -d)
image=${PREDECESSOR_IMAGE_ID:?Missing governed image ID}
test "$(docker image inspect --format '{{.Id}}' "$image")" = "$image"
container=$(docker create "$image")
trap 'docker rm "$container" >/dev/null; rm -rf "$work"' EXIT
docker cp "$container:/app/app.jar" "$work/app.jar"
(cd "$work" && jar xf app.jar)
classpath='BOOT-INF/classes:BOOT-INF/lib/*'
javac -cp "$work/BOOT-INF/classes:$work/BOOT-INF/lib/*" -d "$work" scripts/ci/CollectionPredecessor.java
cp target/collection-predecessor.json "$work/bundle.json"
chmod -R a+rX "$work"
docker run --rm --network none -v "$work:/probe:ro" -w /probe --entrypoint java "$image" -cp ".:$classpath" CollectionPredecessor
