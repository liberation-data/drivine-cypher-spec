#!/usr/bin/env bash
# Writes src/commonMain/kotlin/org/drivine/cypher/text/UnicodeTables.kt on Neo4j's own JVM: gen/UnicodeData.java, compiled
# for Java 21, run by the java of the Neo4j image the spec measures (liberation-data/drivine-cypher-spec#939), with the
# image's own classes on the class path for the map key tables (#966). With --check,
# it writes them to a scratch file and fails where they differ from the committed ones. Run it from compiler/, where Docker
# runs; it pulls the image where it isn't there.
#
#   gen/unicode-data.sh [--check] [<image>]
set -euo pipefail
check=false
if [ "${1:-}" = "--check" ]; then check=true; shift; fi
image="${1:-neo4j:2026.10.1}"
committed="src/commonMain/kotlin/org/drivine/cypher/text/UnicodeTables.kt"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
mkdir -p "$work/classes" "$work/out"
if command -v javac >/dev/null 2>&1; then
    javac --release 21 -d "$work/classes" gen/UnicodeData.java
else
    docker run --rm -v "$PWD/gen:/gen:ro" -v "$work/classes:/classes" eclipse-temurin:21-jdk javac --release 21 -d /classes /gen/UnicodeData.java
fi
docker image inspect "$image" >/dev/null 2>&1 || docker pull -q "$image" >/dev/null
digest="$(docker image inspect --format '{{index .RepoDigests 0}}' "$image" 2>/dev/null || echo "$image")"
docker run --rm --user "$(id -u):$(id -g)" -v "$work/classes:/classes:ro" -v "$work/out:/out" --entrypoint java "$image" \
    -cp '/classes:/var/lib/neo4j/lib/*' UnicodeData /out/UnicodeTables.kt "$image ($digest)"
if $check; then
    if diff -q "$committed" "$work/out/UnicodeTables.kt" >/dev/null; then
        echo "The committed Unicode tables are those $image's JVM writes."
    else
        echo "The committed Unicode tables differ from those $image's JVM writes:" >&2
        diff "$committed" "$work/out/UnicodeTables.kt" | head -20 >&2
        exit 1
    fi
else
    cp "$work/out/UnicodeTables.kt" "$committed"
    head -1 "$committed"
fi
