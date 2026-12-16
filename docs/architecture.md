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
│   └── GrafirDdb/Access.lean      # Key binding, Scan rejection, projection pruning, 100-key chunking
├── audit/                         # Separate Lake package for leanassay (#assay)
│   └── Audit/Access.lean
├── src/grafir/ddb/
│   ├── generated/                 # Committed leanfran output (never edit by hand)
│   ├── kernel.clj                 # Clojure <-> Lean verified kernel bridge
│   ├── sigv4.clj                  # Pure JDK AWS Signature Version 4 signer
│   ├── codec.clj                  # AttributeValue codec, :ddb/json-attr, scalar alignment, cursors
│   ├── client.clj                 # java.net.http.HttpClient DynamoDB JSON 1.0 client
│   ├── plan.clj                   # Schema validation and offline planner (zero I/O)
│   ├── adapter.clj                # grafir.adapter protocols and step execution
│   ├── lambda.clj                 # API Gateway v1/v2 <-> Ring and provided.al2023 runtime loop
│   └── core.clj                   # Public API facade
├── test/grafir/ddb/               # Unit tests and ^:integration live DynamoDB tests
├── smoke/grafir/ddb/smoke_main.clj  # GraalVM native-image smoke entrypoint (`:smoke` alias)
└── scripts/
    ├── check-generated.sh
    ├── run-ddb-tests.sh           # Starts moto_server unless DYNAMODB_ENDPOINT is set
    └── run-native-smoke.sh        # make test-native: AOT, native-image, explain and e2e runs
```

## Verified Kernel (`GrafirDdb.Access`)

Core DynamoDB safety decisions are implemented and proved in Lean 4, audited with `leanassay` (0 holes), and compiled to Clojure via `leanfran`:

1. **Key-template fail-closed validation**: `evalTemplate` rejects any template that is empty, contains a missing (`none`) dynamic part, or evaluates to an empty string, so `pk = "U#<sub>"` can never silently degrade into `"U#"`.
2. **Operation access safety (`validateAccess`)**: rejects `Scan`, requires a bound partition key for `GetItem`/`Query`/`BatchGetItem`, requires a bound sort key for `GetItem` on composite-key tables, and rejects an empty `BatchGetItem`.
3. **Projection non-interference (`buildProjection`)**: statically denied masked attributes and empty names never appear in the emitted projection list, inserting or removing statically denied entries never changes it, and requested allowed fields and required helper keys are preserved in first-seen order without duplicates.
4. **100-key `BatchGetItem` chunking (`dedupKeys`, `chunkKeys`, `chunkBatchKeys`)**: deduplicates keys in first-seen order and partitions them into chunks of size `1 <= len <= 100` (every chunk but the last one full) whose concatenation equals the deduplicated keys in exact order.

`grafir.ddb.kernel` lowers plain Clojure data into these functions and lifts the results: `eval-template` (string literals and `{:value v}` operands, `nil` on failure), `validate-access` (an `{:op ...}` map to an `:allow` or `:reject-*` keyword), `build-projection` (`{:name n :kind k}` entries to a vector of names), and `dedup-keys`, `chunk-keys`, `chunk-batch-keys` (string keys to vectors of chunks).

## Schema Metadata

`:ddb/*` keys survive Grafir schema compilation only through the adapter's `compile-type` / `compile-field` results (`:adapter-meta`), and Grafir calls `compile-type` only for types that declare `:adapter :ddb`. Type-level keys therefore need `:adapter :ddb` on the type; every field of such a type inherits the adapter.

Type keys (`plan/compile-type-meta`):

| Key | Meaning |
|---|---|
| `:ddb/table` | Default table of fields returning this type |
| `:ddb/pk-attr`, `:ddb/sk-attr` | Table key attribute names (default `pk`; `sk` when a sort key is used) |
| `:ddb/table-key-attrs` | Table key attributes added to GSI cursors (default `[pk sk]`) |
| `:ddb/json-attr` | `S` attribute holding a JSON object; fields marked `:ddb/json? true` live inside it |
| `:ddb/attrs` | Unexposed attributes (for `:parent/*` keys, `:requires`, and row authorization) |
| `:ddb/row-authz` | Row predicate applied to every read of this type |

A field carrying any access key is an access field (`plan/compile-field-meta`):

| Key | Meaning |
|---|---|
| `:ddb/pk` | Required key template: a string, number, `:ctx/k`, `:arg/k`, `:parent/k`, or `[:prefix ...]` / `[:concat ...]` over those |
| `:ddb/sk` | Exact template, or `[:begins-with t]`, `[:between lo hi]`, `[:< t]`, `[:<= t]`, `[:> t]`, `[:>= t]` |
| `:ddb/op` | `:get-item`, `:query`, or `:batch-get`; inferred when absent; `:scan` is always rejected through `kernel/validate-access` |
| `:ddb/index`, `:ddb/pk-attr`, `:ddb/sk-attr` | GSI/LSI name and its key attributes (`:ddb/pk-attr` is required with an index) |
| `:ddb/pk-type`, `:ddb/sk-type` | `:S` (default) or `:N` |
| `:ddb/args` | `{arg op}`, `{arg {:attr a :op op}}`, or `{arg :key}` |
| `:ddb/filters` | `{filter-key ops-set}` or `{filter-key {:attr a :ops #{...}}}` for the `:filter` argument |
| `:ddb/row-authz` | `grafir.auth` predicate compiled into `FilterExpression`; `:record-fn` is rejected |
| `:ddb/connection?` | Relay connection over `edges { node cursor }` and `pageInfo` |
| `:ddb/max-pages` | `Query` page budget of a filtered read (default 5) |
| `:ddb/page-size` | `Limit` of each `Query` page (default the item count wanted) |
| `:ddb/max-in-values` | Bound of an `:in` filter list (default 100; lists are split into `IN` groups of 100) |
| `:ddb/scan-forward` | Default sort direction (overridden by the `sortDir` / `scanForward` arguments) |
| `:ddb/consistent-read?` | Sends `ConsistentRead` |

Operation inference: list or connection fields and to-one fields with an index or a sort key condition are `Query`; a to-one root field over table keys is `GetItem`; a to-one field with a `:parent/*` key is `BatchGetItem`. A child field references exactly one `:parent/*` field, because Grafir batches a child step by one parent key. When that parent field has a `:ddb/attr` alias, the step is keyed by the attribute keyword, which both decoded rows and raw items returned by resolvers carry.

Every GraphQL argument of an access field must be a key template operand, a `:ddb/args` entry, an argument read by `:ddb/row-authz`, or an applicable reserved argument (`filter` with `:ddb/filters`; `after` / `cursor` on connections; `limit` / `first` on lists and connections; `sortDir` / `scanForward` on queries). Non-access, non-resolver fields of a `:ddb` type take no arguments. Anything else fails schema compilation.

## Planning (`grafir.ddb.plan/plan-step`)

`plan-step` is pure and deterministic. For one field selection it:

1. Binds `:ctx/*` and `:arg/*` operands (blank strings count as missing) and evaluates templates with `kernel/eval-template`.
2. Decides access with `kernel/validate-access`. A missing operand produces a `:ddb/empty` step (`:ddb/empty-reason :missing-key-operand`) that sends nothing.
3. Partially evaluates row authorization with `grafir.auth/simplify-rule`: `:deny` produces a `:ddb/empty` step (`:row-authz-denied`); a residual predicate compiles into `FilterExpression` (`:self`, `:=`, `:in`, `:is-null`, `:and`, `:or`, `:not`) and is also kept as `:ddb/row-authz` for per-row enforcement (with the field's coerced arguments and the `:ddb/attr` aliases of every field the rule reads).
4. Builds the projection with `kernel/build-projection`: selected fields (statically denied ones as `:static-deny`), Grafir-injected parent keys and `:requires` (as helpers), key attributes, cursor attributes of connections, and attributes read by row authorization. The JSON attribute is projected only when a `:ddb/json?` field is selected.
5. Aliases every attribute as `#aN` (key condition attributes first, then first-seen order) and every value as `:vN`. Only placeholders that appear in an expression are emitted, and `ExpressionAttributeValues` is omitted when empty, as DynamoDB requires.

Step kinds: `:ddb/get-item`, `:ddb/query`, `:ddb/batch-get`, `:ddb/child-query`, and `:ddb/empty`. Each step carries `:ddb/request` (the exact JSON-ready request; child steps hold `{:ddb/parent-key slot}` placeholders and `:ddb/key-template`), `:ddb/decode`, `:ddb/limit`, and `:ddb/cardinality`.

`validate-plan-field` rejects, unless the masked field's rule folds statically to `:allow`: filter arguments and filter `:ddb/args` over `:on-deny :mask` fields, sort key conditions driven by arguments over masked sort keys, and connections whose cursor attributes include masked fields (`:masked-column-in-filter` / `:masked-column-in-cursor`, which Grafir reports publicly). Filters and row authorization over `:ddb/json?` fields are rejected, because DynamoDB cannot evaluate them.

Cursors are URL-safe Base64 JSON `ExclusiveStartKey` maps (`codec/encode-cursor`). A malformed cursor, or one whose attributes or partition key differ from the bound key, is a public `BAD_USER_INPUT` error. For index connections, declare `:ddb/table-key-attrs` for the base table keys when they differ from the defaults. Explicitly declared base table key attributes must all be present in the cursor.

## Execution (`grafir.ddb.adapter`)

- `GetItem` and `Query` send `:ddb/request` unchanged. `Query` reads pages until it holds the wanted items (`limit`, plus one for connections), the partition ends, or the page budget is spent (`:ddb/max-pages` with a filter). Connections answer `hasNextPage` from the extra item, or from a `LastEvaluatedKey` left when the budget ran out (then `endCursor` resumes from that key).
- `BatchGetItem` computes each parent's key from `:ddb/key-template` (fail closed per parent) and calls `client/batch-get-item`, which deduplicates and chunks keys with `kernel/chunk-batch-keys` and retries `UnprocessedKeys` with bounded backoff under the request deadline.
- Child queries run one `Query` per distinct parent key value.
- Field-level `:ddb/return-consumed-capacity` accepts `:none`, `:total`, or `:indexes`; when declared, the plan includes the corresponding `ReturnConsumedCapacity` wire value. The adapter's `:on-consumed-capacity` callback receives an operation name and a capacity map for each reported table in every successful response. `:ddb/on-consumed-capacity` in `:adapter-ctx` overrides the adapter callback. Capacity is not part of GraphQL data.
- Rows are decoded (`codec/decode-item`), merged with selected JSON payload fields (top-level attributes win), given their `:ddb/attr` aliases, aligned with GraphQL scalars (`codec/align-scalar`), and dropped when the residual row predicate is false (`grafir.auth/eval-record`).
- `read-field-value` reads by field name and then by `:ddb/attr`, so resolver results (such as a mutation returning the item it wrote) need no decoding step.
- `wrap-operation` resolves the client once per operation. The client comes from `:ddb/client` in Grafir's `:adapter-ctx`, the adapter's `:client`, or a lazily made environment client (never created by `explain`).

## Transport (`grafir.ddb.client`, `grafir.ddb.sigv4`)

Requests are SigV4-signed `POST`s (`content-type`, `host`, `x-amz-date`, optional `x-amz-security-token`, `x-amz-target`) over an HTTP/1.1 `java.net.http.HttpClient`. The remaining request budget (`:timeout-ms` from Grafir) is the `HttpRequest` timeout of every attempt. HTTP 5xx, HTTP 429, modeled throttling errors, and connection-level `IOException`s (including a pooled keep-alive connection the peer closed) are retried with exponential backoff while the budget lasts; timeouts are not retried. Failures throw `ex-info "Database query failed"` with `{:grafir/error :ddb-error :grafir/error-kind :database :operation :status :error-type}` and the original error as cause; they are never public, so clients see `Internal server error` and `:on-error` sees the cause.

## AWS Lambda (`grafir.ddb.lambda`)

- `apigw-v2->ring` / `ring->apigw-v2` and `apigw-v1->ring` / `ring->apigw-v1` convert events (base64 bodies, cookies, multi-value headers and query parameters) and expose authorizer claims as `:apigw/claims`.
- `ring-lambda-handler` builds a `grafir.http/ring-handler` per invocation with `:timeout-ms` bounded by `Lambda-Runtime-Deadline-Ms` minus `:deadline-margin-ms`, because `grafir.http/ring-handler` 0.2.0 takes its timeout only from its options.
- `run-runtime-loop!` polls `/2018-06-01/runtime/invocation/next` and posts to `.../response`, `.../error`, or `/runtime/init/error`. Each Runtime API request is sent again, at most twice with a 10 ms then 20 ms backoff, after a connection-level `IOException` (such as `HTTP/1.1 header parser received no bytes`, `Connection reset`, or `Broken pipe` from a pooled keep-alive connection that the Runtime API closed while the execution environment was frozen). `HttpTimeoutException`s and HTTP status responses are never retried, so a result is posted again only when its connection failed.

## GraalVM `native-image` Smoke Test (`make test-native`)

`scripts/run-native-smoke.sh` builds and runs `grafir.ddb.smoke-main` in a temporary directory, so the working tree stays clean:

1. AOT-compiles the entrypoint and every namespace it loads (`-M:smoke`, direct linking, `*warn-on-reflection*`); any reflection warning fails the run.
2. Runs `native-image --initialize-at-build-time=<packages> -H:+ReportExceptionStackTraces`, where `<packages>` are the top-level packages of the AOT class tree (`borkdude,clojure,grafir,leanfran,malli`). Clojure namespaces load through static initializers, so they are initialized at build time; every top-level form of the smoke namespace is pure for that reason. No `META-INF/native-image` reflection, resource, or proxy configuration is needed: all interop is type-hinted and nothing is read from the classpath at run time. `--no-fallback` is not passed, because GraalVM 25 always builds a standalone image and ignores it.
3. Runs the binary in `explain` mode: compiles a Single-Table schema (`:auth-mode :strict`, `[:prefix "U#" :ctx/sub]` / `[:begins-with "NOTE#"]` keys, a `:ddb/json-attr :data` type, an `:on-deny :mask` field, and a `:ddb/connection? true` field) and plans queries with `grafir.core/explain` (zero I/O: `GrafirDdb.Access` plus Grafir's `Grafir.Cost` and `Grafir.Cycle` kernels), asserting tenant key binding, static-deny projection omission, an empty plan for an anonymous caller, and a fail-closed `:ddb/empty` step (`:missing-key-operand`) for an authenticated principal without `:sub`.
4. Starts an ephemeral `moto_server` (unless `DYNAMODB_ENDPOINT` is set) and runs the binary in `e2e` mode: creates and seeds a table with SigV4-signed `java.net.http.HttpClient` calls, then answers API Gateway v2 GraphQL `POST` events through `grafir.ddb.lambda/ring-lambda-handler` (`grafir.http`, `clojure.data.json`, the `GrafirDdb.Access` and `Grafir.Shaper` kernels), asserting JSON payload fields, masking, two connection pages, and `UNAUTHENTICATED` without claims.

Each mode prints `NATIVE_SMOKE_OK`; the same AOT classes also run on the JVM for comparison. Ranges over three runs on x86_64 Linux (6 cores) with GraalVM CE 25.0.5.1 (in-process figures from the last run):

| Measurement | Native binary | JVM (AOT classes) |
|---|---|---|
| Binary size | 44.25 MiB (image heap 24.6 MiB, code 19.0 MiB) | |
| Build time | AOT 11 to 13 s, `native-image` 6 to 7 min (peak RSS 2.7 GiB) | |
| `explain` wall clock (process start to exit) | 9 to 16 ms | 2940 to 2960 ms |
| `explain` in process: `compile-schema` / 4 explains | 1.3 ms / 1.6 ms | 50 ms / 71 ms |
| `e2e` wall clock (including table creation and seeding) | 287 to 344 ms | 4320 to 5170 ms |
| `e2e` first / second Lambda invocation | 14 to 20 ms / 11 to 16 ms | 227 to 244 ms / 70 to 98 ms |

Most of the native `e2e` time is `moto_server` table creation and seeding (250 to 290 ms). `run-runtime-loop!`, the API Gateway v1 converters, and HTTPS are compiled into the image but not exercised by the smoke run, and the measurements are x86_64 rather than the `provided.al2023` `arm64` target.

## Known Limits

- Grafir 0.2.0 passes `compile-field` no other type, so a field's `:ddb/table` may come from its target type only at plan time, where a missing table is a schema error.
- `FieldValueAdapter/read-field-value` receives no type definition, so a resolver returning a raw item with an undecoded JSON attribute must decode it with `grafir.ddb.core/decode-item` and `{:json-attr ...}`.
- A JSON payload attribute cannot be partially projected; `:on-deny :mask` is rejected on `:ddb/json?` fields.
