#!/bin/sh
# Checks that code written for LangBraid 0.1.0 still works: compiles the 0.1.0 examples and runs
# the 0.1.0 test suite, unchanged, against the libraries built from this checkout.
#
# Run from the repository root, after `mvn install`:  sh compat/run-v0.1.0.sh
exec sh "$(dirname "$0")/run-release.sh" 0.1.0 examples langbraid-test
