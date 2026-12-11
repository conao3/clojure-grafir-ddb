# Grafir-DDB Architecture

This document describes the internal architecture of `conao3/clojure-grafir-ddb`, implementing [CHARTER.md](../CHARTER.md) and [REQUIREMENTS.md](../REQUIREMENTS.md).

## Repository Layout

```text
conao3/clojure-grafir-ddb/
├── CHARTER.md
├── REQUIREMENTS.md
├── AGENTS.md
├── docs/architecture.md
├── flake.nix
├── Makefile
├── deps.edn
├── tests.edn
├── build.clj
├── leanfran.toml
├── lean/                          # Verified Kernel in Lean 4 (package `grafir_ddb`)
│   ├── lean-toolchain
│   ├── lakefile.toml
│   └── GrafirDdb/
│       └── Access.lean            # Key binding, Scan rejection, projection pruning, 100-key chunking
├── audit/                         # Separate Lake package for leanassay (#assay)
│   ├── lean-toolchain
│   ├── lakefile.toml
│   └── Audit/
│       └── Access.lean
├── src/grafir/ddb/
│   ├── generated/                 # Committed leanfran output (never edit by hand)
│   ├── kernel.clj                 # Clojure <-> Lean verified kernel bridge
│   ├── sigv4.clj                  # Pure JDK AWS Signature Version 4 signer
│   ├── codec.clj                  # DynamoDB JSON 1.0 AttributeValue codec + :ddb/json-attr
│   ├── client.clj                 # Pure java.net.http.HttpClient DynamoDB client
│   ├── plan.clj                   # Offline deterministic planner (GetItem, Query, BatchGetItem)
│   ├── adapter.clj                # grafir.adapter protocols implementation
│   ├── lambda.clj                 # API Gateway v1/v2 <-> Ring + provided.al2023 runtime loop
│   └── core.clj                   # Public API facade
├── test/grafir/ddb/               # Unit and live HTTP DynamoDB integration tests
├── smoke/                         # GraalVM native-image smoke entrypoint
└── scripts/
    ├── check-generated.sh
    ├── run-ddb-tests.sh
    └── run-native-smoke.sh
```

## Verified Kernel (`GrafirDdb.Access`)

Core DynamoDB safety decisions are implemented and proved in Lean 4, audited with `leanassay` (0 holes), and compiled to Clojure via `leanfran`:

1. **Key-template fail-closed validation**: `evalTemplate` rejects any template that is empty, contains a missing (`none`) dynamic part, or evaluates to an empty string, so `pk = "U#<sub>"` can never silently degrade into `"U#"`.
2. **Operation access safety (`validateAccess`)**: rejects `Scan`, requires a bound partition key for `GetItem`/`Query`/`BatchGetItem`, requires a bound sort key for `GetItem` on composite-key tables, and rejects an empty `BatchGetItem`.
3. **Projection non-interference (`buildProjection`)**: statically denied masked attributes and empty names never appear in the emitted projection list, inserting or removing statically denied entries never changes it, and requested allowed fields and required helper keys are preserved in first-seen order without duplicates.
4. **100-key `BatchGetItem` chunking (`dedupKeys`, `chunkKeys`, `chunkBatchKeys`)**: deduplicates keys in first-seen order and partitions them into chunks of size `1 <= len <= 100` (every chunk but the last one full) whose concatenation equals the deduplicated keys in exact order.

`grafir.ddb.kernel` lowers plain Clojure data into these functions and lifts the results: `eval-template` (string literals and `{:value v}` operands, `nil` on failure), `validate-access` (an `{:op ...}` map to an `:allow` or `:reject-*` keyword), `build-projection` (`{:name n :kind k}` entries to a vector of names), and `dedup-keys`, `chunk-keys`, `chunk-batch-keys` (string keys to vectors of chunks).

## Adapter Contract and Execution

`grafir.ddb.adapter` implements all four `grafir.adapter` protocols:

- `DataSourceAdapter`: compile-time validation of `:ddb/table`, `:ddb/pk`, `:ddb/sk`, `:ddb/args`, `:ddb/row-authz`; plan-time mask inference rejection; offline `plan-step`; HTTP `execute-step`.
- `PlanningAdapter`: classifies `:ddb` fields into `:root` or `:child` steps and extracts child parent key fields.
- `FieldValueAdapter`: resolves aliased attributes (`:ddb/attr`), `:ddb/json-attr` payloads, and GraphQL leaf scalar coercion (`String`, `ID`, custom scalars).
- `OperationAdapter`: passes shared client/request deadline context cleanly across read levels.

## AWS Lambda and GraalVM `native-image`

`grafir.ddb.lambda` provides:

- `apigw-v2->ring` / `ring->apigw-v2` and `apigw-v1->ring` / `ring->apigw-v1` adapters for `grafir.http/ring-handler`.
- `run-runtime-loop!` speaking directly to `AWS_LAMBDA_RUNTIME_API` over `java.net.http.HttpClient` for `provided.al2023` (`arm64`) native binaries.
