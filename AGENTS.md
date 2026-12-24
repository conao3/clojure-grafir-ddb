# AGENTS.md

## Design documents

Read both before changing code:

- [CHARTER.md](CHARTER.md) defines the product purpose and invariants.
- [REQUIREMENTS.md](REQUIREMENTS.md) defines the user-facing behavior the package must satisfy.

[docs/architecture.md](docs/architecture.md) describes the current implementation, Schema Metadata reference, and Trusted Computing Base (TCB).

## Conventions

- Documentation, code comments, test names, and commit messages are in English.
- Do not use em dashes or middle dots in prose, code comments, or documentation; separate prose clauses with commas, colons, parentheses, or `/`, and separate side-by-side links with ` | `.
- Product names use lowercase (`grafir-ddb`, `grafir`), and the README display name omits the `clojure-` repository prefix.
- Target platform is JVM Clojure 1.12.x on JDK 25 and GraalVM `native-image` (`provided.al2023` `arm64`) with `deps.edn` (`:dev`, `:test`, `:smoke`, `:build`), `kaocha`, `clj-kondo`, and `cljstyle` (`.cljstyle.edn`).
- Zero AWS Java SDK v2 or Netty runtime dependencies; use JDK `java.net.http.HttpClient` and `javax.crypto`/`java.security` with zero reflection warnings (`*warn-on-reflection*`).
- As a library distributed to Clojars (`io.github.conao3/grafir-ddb`), `flake.nix` provides `devShells.default` and omits `packages.default`; verify packaged JAR and POM artifacts with `nix develop -c make jar`.
- For fast interactive Clojure navigation and test iteration, use `cljember` (`cljember code slice --symbols ns/fn --output text`, `cljember repl eval-code`, `cljember test run-changed --output text` / `run-namespaces`), and always run `make check` before committing.
- Commit directly to `master` in verified logical units after `make check` passes.

## Lean, `leanfran`, and `audit/`

- Core verified decision logic lives in `lean/` (package `grafir_ddb`, modules `GrafirDdb.*`) using flat integer-indexed arrays and simple inductive types so `deriving DecidableEq`, structural termination proofs, and full `leanassay` mutant coverage work cleanly.
- `leanfran.toml` compiles Lean modules into `src/grafir/ddb/generated/` via `leanfran generate`. Generated files are committed and never edited by hand. `make check-generated` verifies zero diff.
- `audit/` is a separate Lake package requiring `../lean` by path and `lean-leanassay` at `da091b2d76c449ecb2894de1e7f9650c5a2edb0f`. Every generated function called from Clojure has a `#assay` audit entry in `audit/Audit/*.lean` with zero `HOLE` findings. Run `make audit` after changing any Lean function or theorem (CI also runs `make audit` when `lean/` or `audit/` changes).

### Theorem classification (`lean/GrafirDdb/Access.lean`: 58 theorems total)

1. **Independent safety and structural properties (33)**: fail-closed missing (absent or blank) operands, prefix non-degradation, `Scan` rejection, partition/sort key requirements, non-empty batches, duplicate elimination and order preservation, static-deny omission and insertion/deletion non-interference, chunk bounds (`1 <= size <= 100`), full non-final chunks, and exact concatenation completeness (`foldl_text`, `pushInduction`, and 31 exported safety theorems).
2. **Specification and definitional equivalences (18)**: `isBlankCode_iff`, `isBlank_iff`, `KeyPart.text_lit`, `KeyPart.text_dyn`, `KeyPart.isMissing_eq`, `KeyPart.isMissing_lit`, `joinParts_eq`, `any_isMissing_iff`, `any_isMissing_eq`, `evalTemplate_spec`, `evalTemplate_all_present`, `validateAccess_spec`, `validateAccess_allow_iff`, `dedupKeys_push`, `buildProjection_spec`, `buildProjection_mem`, `chunkList_succ_cons`, `chunkBatchKeys_eq`.
3. **Variable-free concrete-value checks (7)**: `isBlankCode_boundaries`, `isBlank_empty`, `KeyPart.isMissing_none`, `evalTemplate_empty`, `dedupKeys_empty`, `maxBatchGetKeys_eq`, `chunkBatchKeys_empty`.

| Function | Called from | Theorems (1: independent / 2: spec equiv / 3: concrete) | `#assay` |
|---|---|---|---|
| `GrafirDdb.Access.evalTemplate`, `joinParts`, `KeyPart.text`, `KeyPart.isMissing`, `isBlank`, `isBlankCode` | `grafir.ddb.kernel/eval-template`, `operand-missing?` | (1) `foldl_text`, `evalTemplate_none_of_missing`, `evalTemplate_prefix_missing`, `evalTemplate_prefix_blank`, `evalTemplate_nonempty`, `KeyPart.isMissing_blank`; (2) `evalTemplate_spec`, `evalTemplate_all_present`, `isBlankCode_iff`, `isBlank_iff`, `KeyPart.text_lit`, `KeyPart.text_dyn`, `KeyPart.isMissing_eq`, `KeyPart.isMissing_lit`, `joinParts_eq`, `any_isMissing_iff` (not audited: it holds for any `isMissing`), `any_isMissing_eq`; (3) `evalTemplate_empty`, `isBlankCode_boundaries`, `isBlank_empty`, `KeyPart.isMissing_none` | `audit/Audit/Access.lean`: 95 mutants, 92 killed, 0 holes, 0 untested, 3 stillborn |
| `GrafirDdb.Access.validateAccess` | `grafir.ddb.kernel/validate-access` | (1) `validateAccess_rejects_scan`, `validateAccess_requires_pk`, `validateAccess_missing_pk`, `validateAccess_getItem_composite_requires_sk`, `validateAccess_batchGet_nonempty`; (2) `validateAccess_spec`, `validateAccess_allow_iff` | `audit/Audit/Access.lean`: 26 mutants, 26 killed, 0 holes, 0 untested |
| `GrafirDdb.Access.dedupKeys` | `grafir.ddb.kernel/dedup-keys` | (1) `pushInduction`, `dedupKeys_mem`, `dedupKeys_nodup`, `dedupKeys_of_nodup`; (2) `dedupKeys_push`; (3) `dedupKeys_empty` | `audit/Audit/Access.lean`: 3 mutants, 3 killed, 0 holes, 0 untested |
| `GrafirDdb.Access.buildProjection` | `grafir.ddb.kernel/build-projection` | (1) `buildProjection_no_staticDeny`, `buildProjection_omits_denied`, `buildProjection_preserves_allowed`, `buildProjection_nodup`, `buildProjection_nonempty_names`, `buildProjection_filter_staticDeny`, `buildProjection_insert_staticDeny`; (2) `buildProjection_spec`, `buildProjection_mem` | `audit/Audit/Access.lean`: 4 mutants, 4 killed, 0 holes, 0 untested |
| `GrafirDdb.Access.chunkList`, `chunkKeys`, `chunkBatchKeys`, `maxBatchGetKeys` | `grafir.ddb.kernel/chunk-keys`, `chunk-batch-keys` | (1) `chunkList_flatten`, `chunkList_bounds`, `chunkList_full`, `chunkKeys_bounds`, `chunkKeys_flatten`, `chunkKeys_full`, `chunkKeys_nodup`, `chunkBatchKeys_bounds`, `chunkBatchKeys_flatten`, `chunkBatchKeys_full` (not audited: no generated input exceeds 100 keys), `chunkBatchKeys_nodup`; (2) `chunkList_succ_cons`, `chunkBatchKeys_eq`; (3) `maxBatchGetKeys_eq`, `chunkBatchKeys_empty` | `audit/Audit/Access.lean`: 18 mutants, 13 killed, 0 holes, 0 untested, 5 stillborn |

### Unverified host boundaries

Host code outside `lean/` is verified by dedicated Clojure suites (see [docs/architecture.md#trusted-computing-base-tcb](docs/architecture.md#trusted-computing-base-tcb)):
- `grafir.ddb.kernel` lowering/lifting: `test/grafir/ddb/kernel_test.clj`
- `grafir.ddb.plan` template parsing, compile-time cross-type checks, `FilterExpression`, cursor key checks, and mask inference guards: `test/grafir/ddb/plan_test.clj`
- `grafir.ddb.codec` 38-digit `N` bounds, JSON payload merge, scalar alignment, and canonical and signed cursors: `test/grafir/ddb/codec_test.clj`
- `grafir.ddb.sigv4`, `grafir.ddb.client`, and `grafir.ddb.adapter` signing, option validation, attempt timeouts, CRC32, retries, page caps, bounded parallel child queries, and live HTTP execution: `test/grafir/ddb/sigv4_test.clj`, `test/grafir/ddb/client_test.clj`, `test/grafir/ddb/integration_test.clj`
- `grafir.ddb.lambda` API Gateway v1/v2, `provided.al2023` runtime loop, and GraalVM `native-image`: `test/grafir/ddb/lambda_test.clj`, `smoke/grafir/ddb/smoke_main.clj`

## Commands

- `nix develop`: development shell with JDK 25, Clojure, `clj-kondo`, `cljstyle`, Lean 4, `leanfran`, `leankeel`, `moto_server` (Apache-2.0 DynamoDB HTTP emulator), and GraalVM CE (`native-image`). On `aarch64-linux` it lacks `leanfran` and `leankeel`.
- `nix develop .#native`: only the tools of `make test-native` and `make test-ddb`.
- `make check-fast`: `nix fmt -- --ci`, `lake -d lean build --wfail`, the six `leankeel` proof hygiene rules in `lean/leankeel.toml` for `lean/`, `make check-generated`, `clj-kondo`, `cljstyle check`, and `kaocha` unit tests.
- `make check`: runs `make check-fast` plus `make test-ddb` (live HTTP integration tests against loopback `moto_server` or `DYNAMODB_ENDPOINT`).
- `make generate`: rebuilds `lean/` and runs `leanfran generate`.
- `make audit`: runs `lake -d audit build --wfail` with `assay.failOnHole` enabled.
- `make test-ddb`: runs live DynamoDB HTTP integration tests (`GRAFIR_DDB_ALLOW_REMOTE_TESTS=1` required for non-loopback `DYNAMODB_ENDPOINT`).
- `make test-native`: builds and runs the GraalVM `native-image` smoke binary (CI runs it weekly and on `workflow_dispatch` on `x86_64` and `arm64` Linux).
- `make jar`: builds Clojars JAR and POM artifacts under `target/`.
- `make format`: runs `nix fmt` and `cljstyle fix` (excluding generated Lean output).
