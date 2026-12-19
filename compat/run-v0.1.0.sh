#!/bin/sh
# Checks that code written for LangBraid 0.1.0 still works: compiles the 0.1.0 examples and runs
# the 0.1.0 test suite, unchanged, against the libraries built from this checkout.
#
# Run from the repository root, after `mvn install`:  sh compat/run-v0.1.0.sh
set -eu
cd "$(dirname "$0")"
rm -rf target/v0.1.0
mkdir -p target/v0.1.0
git -C .. archive 0.1.0 langbraid-test/src/test examples/src/main | tar -x -C target/v0.1.0
if [ ! -d target/v0.1.0/langbraid-test/src/test/java ]; then
    echo "The 0.1.0 sources were not found. Fetch the tags: git fetch --tags" >&2
    exit 1
fi
exec mvn -B -ntp ${MAVEN_ARGS:-} test
