#!/usr/bin/env bash
set -euo pipefail
repo=.pairwise/ingestion-predecessor
revision=${INGESTION_PREDECESSOR_COMMIT:?Missing Ingestion source commit}
test "$(git -C "$repo" rev-parse HEAD)" = "$revision"
image=${PREDECESSOR_IMAGE_ID:?Missing rebuilt Ingestion image ID}
test "$(docker image inspect --format '{{.Id}}' "$image")" = "$image"
test "$(docker image inspect --format '{{index .Config.Labels "org.opencontainers.image.revision"}}' "$image")" = "$revision"
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
container=$(docker create "$image")
trap 'docker rm "$container" >/dev/null; rm -rf "$work"' EXIT
docker cp "$container:/app/app.jar" "$work/app.jar"
(cd "$work" && jar xf app.jar)
classpath='BOOT-INF/classes:BOOT-INF/lib/*'
javac -cp "$work/BOOT-INF/classes:$work/BOOT-INF/lib/*" -d "$work" scripts/ci/CollectionPredecessor.java
cp target/collection-predecessor.json "$work/bundle.json"
chmod -R a+rX "$work"
docker run --rm --network none -v "$work:/probe:ro" -w /probe --entrypoint java "$image" -cp ".:$classpath" CollectionPredecessor
