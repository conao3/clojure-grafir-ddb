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
- `audit/` is a separate Lake package requiring `../lean` by path and `lean-leanassay` by commit. Every generated function called from Clojure has a `#assay` audit entry in `audit/Audit/*.lean` with zero `HOLE` findings. Run `make audit` after changing any Lean function or theorem.

## Commands

- `nix develop`: development shell with JDK 25, Clojure, `clj-kondo`, `cljstyle`, Lean 4, `leanfran`, `moto_server` (Apache-2.0 DynamoDB HTTP emulator), and GraalVM CE (`native-image`).
- `make check-fast`: `nix fmt -- --ci`, `lake -d lean build --wfail`, `make check-generated`, `clj-kondo`, `cljstyle check`, and `kaocha` unit tests.
- `make check`: runs `make check-fast` plus `make test-ddb` (live HTTP integration tests against `moto_server` or `DYNAMODB_ENDPOINT`).
- `make generate`: rebuilds `lean/` and runs `leanfran generate`.
- `make audit`: runs `lake -d audit build --wfail` (`leanassay` mutation audit).
- `make test-ddb`: runs live DynamoDB HTTP integration tests.
- `make test-native`: builds and runs the GraalVM `native-image` smoke binary.
- `make format`: runs `nix fmt` and `cljstyle fix` (excluding generated Lean output).
