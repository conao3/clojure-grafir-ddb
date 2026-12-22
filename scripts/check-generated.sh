#!/usr/bin/env bash
set -euo pipefail

repo_root="$(cd "$(dirname "$0")/.." && pwd)"
cd "$repo_root"

tmp_dir="$(mktemp -d)"
trap 'rm -rf "$tmp_dir"' EXIT

sed -e "s|output-dir = \"src\"|output-dir = \"$tmp_dir/src\"|" \
    -e "s|lake-dir = \"lean\"|lake-dir = \"$repo_root/lean\"|" \
    leanfran.toml > "$tmp_dir/leanfran.toml"

grep -Fq "output-dir = \"$tmp_dir/src\"" "$tmp_dir/leanfran.toml"
grep -Fq "lake-dir = \"$repo_root/lean\"" "$tmp_dir/leanfran.toml"

leanfran generate --dir "$tmp_dir" >/dev/null

diff -ruN "$repo_root/src/grafir/ddb/generated" "$tmp_dir/src/grafir/ddb/generated"

git diff --exit-code -- src/grafir/ddb/generated
test -z "$(git ls-files --others --exclude-standard -- src/grafir/ddb/generated)"
