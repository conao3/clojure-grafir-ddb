#!/usr/bin/env bash
set -euo pipefail

repo_root="$(cd "$(dirname "$0")/.." && pwd)"
cd "$repo_root"

tmp_dir="$(mktemp -d "$repo_root/.check-generated.XXXXXX")"
trap 'rm -rf "$tmp_dir"' EXIT

cp -a "$repo_root/lean" "$tmp_dir/lean"
rm -rf "$tmp_dir/lean/.lake"
cp "$repo_root/leanfran.toml" "$tmp_dir/leanfran.toml"

leanfran generate --dir "$tmp_dir" >/dev/null

diff -ruN "$repo_root/src/grafir/ddb/generated" "$tmp_dir/src/grafir/ddb/generated"

git diff --exit-code -- src/grafir/ddb/generated
test -z "$(git ls-files --others --exclude-standard -- src/grafir/ddb/generated)"
