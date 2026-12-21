# AGENTS.md

## Design documents

Read both before changing code:

- [CHARTER.md](CHARTER.md) defines the product purpose and invariants.
- [REQUIREMENTS.md](REQUIREMENTS.md) defines the user-facing behavior the package must satisfy.

[docs/architecture.md](docs/architecture.md) describes the current implementation.

## Conventions

- Documentation, code comments, test names, and commit messages are in English.
- Do not use em dashes or middle dots in prose, code comments, or documentation; separate prose clauses with commas, colons, parentheses, or `/`.
- Target platform is JVM Clojure 1.12.x on JDK 25 and GraalVM `native-image` (`provided.al2023` `arm64`) with `deps.edn`, `kaocha`, `clj-kondo`, and `cljstyle`.
- Zero AWS Java SDK v2 or Netty runtime dependencies; use JDK `java.net.http.HttpClient` and `javax.crypto`/`java.security` with zero reflection warnings (`*warn-on-reflection*`).
- Commit directly to `master` in verified logical units after `make check` passes.

## Lean, `leanfran`, and `audit/`

- Core verified decision logic lives in `lean/` (package `grafir_ddb`, modules `GrafirDdb.*`) using flat integer-indexed arrays and simple inductive types so `deriving DecidableEq`, structural termination proofs, and full `leanassay` mutant coverage work cleanly.
- `leanfran.toml` compiles Lean modules into `src/grafir/ddb/generated/` via `leanfran generate`. Generated files are committed and never edited by hand. `make check-generated` verifies zero diff.
- `audit/` is a separate Lake package requiring `../lean` by path and `lean-leanassay` at `da091b2d76c449ecb2894de1e7f9650c5a2edb0f`. Every generated function called from Clojure has a `#assay` audit entry in `audit/Audit/*.lean` with zero `HOLE` findings. Run `make audit` after changing any Lean function or theorem.

| Function | Called from | Theorems | `#assay` |
|---|---|---|---|
| `GrafirDdb.Access.evalTemplate`, `joinParts`, `KeyPart.text`, `KeyPart.isMissing` | `grafir.ddb.kernel/eval-template` | `evalTemplate_spec`, `evalTemplate_none_of_missing`, `evalTemplate_prefix_missing`, `evalTemplate_empty`, `evalTemplate_nonempty`, `evalTemplate_all_present`, `KeyPart.text_lit`, `KeyPart.text_dyn`, `KeyPart.isMissing_iff`, `joinParts_eq`, `any_isMissing_iff` | `audit/Audit/Access.lean`: 17 mutants, 16 killed, 0 holes, 0 untested, 1 stillborn |
| `GrafirDdb.Access.validateAccess` | `grafir.ddb.kernel/validate-access` | `validateAccess_spec`, `validateAccess_rejects_scan`, `validateAccess_requires_pk`, `validateAccess_missing_pk`, `validateAccess_getItem_composite_requires_sk`, `validateAccess_batchGet_nonempty`, `validateAccess_allow_iff` | `audit/Audit/Access.lean`: 26 mutants, 26 killed, 0 holes, 0 untested |
| `GrafirDdb.Access.dedupKeys` | `grafir.ddb.kernel/dedup-keys` | `dedupKeys_empty`, `dedupKeys_push`, `dedupKeys_mem`, `dedupKeys_nodup`, `dedupKeys_of_nodup` | `audit/Audit/Access.lean`: 3 mutants, 3 killed, 0 holes, 0 untested |
| `GrafirDdb.Access.buildProjection` | `grafir.ddb.kernel/build-projection` | `buildProjection_spec`, `buildProjection_mem`, `buildProjection_no_staticDeny`, `buildProjection_omits_denied`, `buildProjection_preserves_allowed`, `buildProjection_nodup`, `buildProjection_nonempty_names`, `buildProjection_filter_staticDeny`, `buildProjection_insert_staticDeny` | `audit/Audit/Access.lean`: 4 mutants, 4 killed, 0 holes, 0 untested |
| `GrafirDdb.Access.chunkList`, `chunkKeys`, `chunkBatchKeys`, `maxBatchGetKeys` | `grafir.ddb.kernel/chunk-keys`, `chunk-batch-keys` | `chunkList_succ_cons`, `chunkList_flatten`, `chunkList_bounds`, `chunkList_full`, `chunkKeys_bounds`, `chunkKeys_flatten`, `chunkKeys_full`, `chunkKeys_nodup`, `maxBatchGetKeys_eq`, `chunkBatchKeys_eq`, `chunkBatchKeys_bounds`, `chunkBatchKeys_flatten`, `chunkBatchKeys_full` (not audited: no generated input exceeds 100 keys), `chunkBatchKeys_empty`, `chunkBatchKeys_nodup` | `audit/Audit/Access.lean`: 18 mutants, 13 killed, 0 holes, 0 untested, 5 stillborn |

## Commands

- `nix develop`: development shell with JDK 25, Clojure, `clj-kondo`, `cljstyle`, Lean 4, `leanfran`, `leankeel`, `moto_server` (Apache-2.0 DynamoDB HTTP emulator), and GraalVM CE (`native-image`).
- `make check-fast`: `nix fmt -- --ci`, `lake -d lean build --wfail`, the six `leankeel` proof hygiene rules in `lean/leankeel.toml` for `lean/`, `make check-generated`, `clj-kondo`, `cljstyle check`, and `kaocha` unit tests.
- `make check`: runs `make check-fast` plus `make test-ddb` (live HTTP integration tests against `moto_server` or `DYNAMODB_ENDPOINT`).
- `make generate`: rebuilds `lean/` and runs `leanfran generate`.
- `make audit`: runs `lake -d audit build --wfail` with `assay.failOnHole` enabled. leanassay reports redundant theorem clauses as warnings.
- `make test-ddb`: runs live DynamoDB HTTP integration tests.
- `make test-native`: builds and runs the GraalVM `native-image` smoke binary.
- `make format`: runs `nix fmt` and `cljstyle fix` (excluding generated Lean output).
