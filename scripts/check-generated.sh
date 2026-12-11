#!/usr/bin/env bash
set -euo pipefail

TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT

leanfran generate --output-dir "$TMP"

diff -ruN src/grafir/ddb/generated "$TMP/grafir/ddb/generated"
git diff --exit-code -- src/grafir/ddb/generated
test -z "$(git ls-files --others --exclude-standard -- src/grafir/ddb/generated)"
