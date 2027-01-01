#!/bin/sh
# Compiles modules of an earlier release, and runs their tests, unchanged, against the libraries
# built from this checkout. Used by run-v0.1.0.sh and run-v0.1.1.sh.
#
#     sh compat/run-release.sh <release> <module>...
set -eu
cd "$(dirname "$0")"
release=$1
shift
rm -rf "target/v$release"
mkdir -p "target/v$release"
if ! git -C .. rev-parse -q --verify "refs/tags/$release" > /dev/null; then
    echo "The $release tag was not found. Fetch the tags: git fetch --tags" >&2
    exit 1
fi
# Everything, because tests also read the schemas, the Python client and the example MCP tools.
git -C .. archive -o "compat/target/v$release.tar" "$release"
tar -x -C "target/v$release" -f "target/v$release.tar"
# Only examples have main code to check. The other modules' is replaced by the current libraries.
rm -rf "target/v$release"/langbraid-*/src/main
failed=
for module in "$@"; do
    echo "== $release $module"
    mvn -B -ntp ${MAVEN_ARGS:-} "-Drelease=$release" "-Dmodule=$module" test \
        || failed="$failed $module"
done
if [ -n "$failed" ]; then
    echo "Not compatible with $release:$failed" >&2
    exit 1
fi
