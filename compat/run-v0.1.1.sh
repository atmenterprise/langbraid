#!/bin/sh
# Checks that code written for LangBraid 0.1.1 still works: compiles the 0.1.1 examples and runs
# the 0.1.1 tests, unchanged, against the libraries built from this checkout.
#
# Run from the repository root, after `mvn install`:  sh compat/run-v0.1.1.sh
# To check only some modules, name them:  sh compat/run-v0.1.1.sh langbraid-server
if [ $# -eq 0 ]; then
    set -- examples langbraid-core langbraid-test langbraid-anthropic langbraid-openai \
        langbraid-gemini langbraid-ollama langbraid-huggingface \
        langbraid-otel langbraid-otel-setup langbraid-mcp langbraid-server
fi
exec sh "$(dirname "$0")/run-release.sh" 0.1.1 "$@"
