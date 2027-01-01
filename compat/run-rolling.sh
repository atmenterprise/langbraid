#!/bin/sh
# Checks a rolling upgrade from LangBraid 0.1.1, where both versions use the same store. The 0.1.1
# release, from Maven Central, must finish the runs that this checkout writes if they use nothing
# new, and must refuse the others without changing them.
#
# Run from the repository root, after `mvn install`:  sh compat/run-rolling.sh
#
# To write the test resources that 0.1.1 wrote again, which is only needed for a new scenario:
#     sh compat/run-rolling.sh --write-resources
set -eu
cd "$(dirname "$0")/rolling"
written="$(cd .. && pwd)/target/rolling"
rm -rf "$written"
mkdir -p "$written"

# Runs a test class of a module: with <new or old> <module> <test class> [Maven option...]
with() {
    version=$1
    module=$2
    test=$3
    shift 3
    echo "== $version: $module $test"
    if [ "$version" = old ]; then
        set -- "$@" -Dlangbraid.version=0.1.1
    fi
    mvn -B -ntp -q ${MAVEN_ARGS:-} "-Dmodule=$module" "-Dtest=$test" "$@" test
}

if [ "${1:-}" = --write-resources ]; then
    for resource in langbraid-test/v0.1.1-journals.json langbraid-server/v0.1.1-server-runs.json \
            langbraid-postgres/v0.1.1-table.sql; do
        with old "${resource%%/*}" StoredRunsWriterTest \
            "-Dlangbraid.stored-runs.write=src/test/resources/compat/${resource#*/}"
    done
    exit
fi

# Runs without new features.
with new langbraid-test StoredRunsWriterTest "-Dlangbraid.stored-runs.write=$written/runs.json"
with old langbraid-test StoredRunsFromV011Test "-Dlangbraid.stored-runs.read=$written/runs.json"

# Runs with them.
for module in langbraid-test langbraid-server; do
    with new $module StoredWithNewFeaturesTest "-Donly=src/new/$module" \
        "-Dlangbraid.stored-runs.write=$written/$module.json"
    with old $module StoredNewFeaturesReadTest "-Donly=src/old/$module" \
        "-Dlangbraid.stored-runs.read=$written/$module.json"
done

# A table and index that this version creates.
with new langbraid-postgres StoredWithNewFeaturesTest -Donly=src/new/langbraid-postgres \
    "-Dlangbraid.stored-runs.write=$written/table.sql"
with old langbraid-postgres StoredTableTest "-Dlangbraid.stored-runs.table=$written/table.sql" \
    "-Dlangbraid.stored-runs.read=$written/runs.json"
echo "0.1.1 can share a store with this version, as described in compat/README.md"
