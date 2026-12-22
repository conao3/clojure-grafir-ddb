# grafir-ddb Architecture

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
├── .cljstyle.edn
├── tests.edn
├── build.clj
├── leanfran.toml
├── lean/                          # Verified kernel in Lean 4 (package `grafir_ddb`)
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
    ├── run-ddb-tests.sh           # Starts moto_server unless loopback DYNAMODB_ENDPOINT is set
    └── run-native-smoke.sh        # make test-native: AOT, native-image, explain and e2e runs
```

## Verified Kernel (`GrafirDdb.Access`)

Core DynamoDB safety decisions are implemented and proved in Lean 4, audited with `leanassay` (0 holes), and compiled to Clojure via `leanfran`:

1. **Key-template fail-closed validation**: `evalTemplate` rejects any template that is empty, contains a missing (`none`) dynamic part, or evaluates to an empty string, so `pk = "U#<sub>"` can never silently degrade into `"U#"`.
2. **Operation access safety (`validateAccess`)**: rejects `Scan`, requires a bound partition key for `GetItem`/`Query`/`BatchGetItem`, requires a bound sort key for `GetItem` on composite-key tables, and rejects an empty `BatchGetItem`.
3. **Projection non-interference (`buildProjection`)**: statically denied masked attributes and empty names never appear in the emitted projection list, inserting or removing statically denied entries never changes it, and requested allowed fields and required helper keys are preserved in first-seen order without duplicates.
4. **100-key `BatchGetItem` chunking (`dedupKeys`, `chunkKeys`, `chunkBatchKeys`)**: deduplicates keys in first-seen order and partitions them into chunks of size `1 <= len <= 100` (every chunk but the last one full) whose concatenation equals the deduplicated keys in exact order.

`grafir.ddb.kernel` lowers plain Clojure data into these functions and lifts the results: `eval-template` (string literals and `{:value v}` operands, `nil` on failure), `validate-access` (an `{:op ...}` map to an `:allow` or `:reject-*` keyword), `build-projection` (`{:name n :kind k}` entries to a vector of names), and `dedup-keys`, `chunk-keys`, `chunk-batch-keys` (string keys to vectors of chunks).

## Trusted Computing Base (TCB)

The safety guarantees of `grafir-ddb` combine mechanized Lean 4 proofs over the pure decision kernel with property, unit, and live HTTP integration tests over the Clojure host boundary (`REQ-v4j9u`).

### Proved in Lean 4 and Audited with `leanassay`

- `lean/GrafirDdb/Access.lean` (49 theorems: 31 independent safety and structural invariants, 14 specification equivalences, and 4 concrete-value checks), verified with `lake -d lean build --wfail` and all six `leankeel` hygiene rules (`hasSorry`, `customAxiom`, `nonStandardAxiom`, `unsafeDecl`, `externDecl`, `implementedBy` all set to `deny`).
- `audit/Audit/Access.lean`: 68 mutants across all generated entrypoints (62 killed, 6 stillborn, 0 holes, 0 untested).

### Trusted Toolchain and Runtime

- Lean 4 (`v4.35.0`) type checker and `leanfran` (`0.22.0`) Clojure backend (`make check-generated` enforces zero drift between `lean/` and `src/grafir/ddb/generated/`).
- Clojure `1.12.8` on JDK 25 / GraalVM CE 25 (`*warn-on-reflection*` enabled in every namespace) and `grafir` `0.3.1` (`grafir.auth`, `grafir.http`, `grafir.schema.core`).

### Unverified Host Boundary and Verification Suites

| Host component | Responsibilities outside Lean proofs | Verification suite |
|---|---|---|
| `grafir.ddb.kernel` | Lowering Clojure maps/keywords to generated `leanfran` constructors and lifting outputs | `test/grafir/ddb/kernel_test.clj` (`test.check` property models) |
| `grafir.ddb.plan` | Parsing `:ddb/pk` / `:ddb/sk` forms, treating blank strings as missing (`present`), reserved-argument collision checks, compiling `FilterExpression` and `:ddb/row-authz`, validating `ExclusiveStartKey` cursors, blocking masked/guarded key and cursor inference | `test/grafir/ddb/plan_test.clj`, `test/grafir/ddb/readme_test.clj` |
| `grafir.ddb.codec` | 38-digit / `-130..125` exponent `N` bounds, `Ratio` conversion, `AttributeValue` tag type checks, `:ddb/json-attr` merging, canonical Base64 JSON cursors, GraphQL scalar alignment | `test/grafir/ddb/codec_test.clj` (unit + `test.check` round-trip), `test/grafir/ddb/integration_test.clj` |
| `grafir.ddb.adapter` | Bounded `Query` page loop, per-row residual `grafir.auth/eval-record` filtering, `startCursor` / `endCursor` shaping, numeric vs string set ordering, `BatchGetItem` key wiring | `test/grafir/ddb/codec_test.clj`, `test/grafir/ddb/client_test.clj`, `test/grafir/ddb/integration_test.clj` |
| `grafir.ddb.sigv4`, `grafir.ddb.client` | RFC 3986 URI normalization, header/credential control-character rejection, AWS SigV4 signing, deadline-bounded exponential backoff, `UnprocessedKeys` and closed keep-alive retries, `HttpClient` lifecycle (`close!`), error masking | `test/grafir/ddb/sigv4_test.clj` (AWS & botocore vectors), `test/grafir/ddb/client_test.clj` (`closing_peer`), `test/grafir/ddb/integration_test.clj` |
| `grafir.ddb.lambda` | API Gateway v1/v2 <-> Ring conversion (cookies, multi-value headers, Base64 400 handling), cold-start `ring-handler` construction with `:timeout-ms-fn`, `provided.al2023` runtime loop error/fatal/interrupt handling | `test/grafir/ddb/lambda_test.clj`, `smoke/grafir/ddb/smoke_main.clj` (`make test-native`) |

## Schema Metadata

`:ddb/*` keys survive `grafir` schema compilation through the adapter's `compile-type` / `compile-field` results (`:adapter-meta`). In `grafir` 0.3.1, types carrying `:ddb/*` keys or returned by `:ddb` fields automatically infer `:adapter :ddb` when `:ddb` is registered in `:adapters` (declaring `:adapter :ddb` explicitly on DynamoDB-backed types remains idiomatic).

Type keys (`plan/compile-type-meta`):

| Key | Meaning |
|---|---|
| `:ddb/table` | Default table of fields returning this type |
| `:ddb/pk-attr`, `:ddb/sk-attr` | Table key attribute names (default `pk`; `sk` when a sort key is used) |
| `:ddb/table-key-attrs` | Table key attributes added to GSI/LSI cursors (default `[pk sk]`) |
| `:ddb/json-attr` | `S` attribute holding a JSON object; fields marked `:ddb/json? true` live inside it |
| `:ddb/attrs` | Unexposed attributes (for `:parent/*` keys, `:requires`, and row authorization) |
| `:ddb/row-authz` | Row predicate applied to every read of this type |

Value-field keys on non-access fields (`plan/compile-field-meta`):

| Key | Meaning |
|---|---|
| `:ddb/attr` | DynamoDB attribute name for this field (defaults to the GraphQL field name) |
| `:ddb/json?` | Reads the field from the enclosing type's `:ddb/json-attr` JSON object (`:on-deny :mask` is rejected because JSON attributes cannot be partially projected) |

Access-field keys (`plan/compile-access-meta`, triggered whenever a field carries any access key; `:ddb/attr` and `:ddb/json?` may also coexist where applicable):

| Key | Meaning |
|---|---|
| `:ddb/table` | Table name for this field (overrides the target type's `:ddb/table`) |
| `:ddb/pk` | Required key template: a string, number, `:ctx/k`, `:arg/k`, `:parent/k`, or `[:prefix ...]` / `[:concat ...]` over those |
| `:ddb/sk` | Exact template, or `[:begins-with t]`, `[:between lo hi]`, `[:< t]`, `[:<= t]`, `[:> t]`, `[:>= t]` |
| `:ddb/op` | `:get-item`, `:query`, or `:batch-get`; inferred when absent; `:scan` is always rejected through `kernel/validate-access` |
| `:ddb/index`, `:ddb/pk-attr`, `:ddb/sk-attr` | GSI/LSI name and its key attributes (`:ddb/pk-attr` is required with an index) |
| `:ddb/table-key-attrs` | Base table key attributes added to index cursors for this field (overrides type-level `:ddb/table-key-attrs`) |
| `:ddb/pk-type`, `:ddb/sk-type` | `:S` (default) or `:N` (validated against DynamoDB's 38-digit, `-130..125` exponent bounds) |
| `:ddb/args` | `{arg op}`, `{arg {:attr a :op op}}`, or `{arg :key}` |
| `:ddb/filters` | `{filter-key ops-set}` or `{filter-key {:attr a :ops #{...}}}` for the `:filter` argument |
| `:ddb/row-authz` | `grafir.auth` predicate compiled into `FilterExpression` on `Query` and evaluated per row; `:record-fn` is rejected |
| `:ddb/connection?` | Relay connection over `edges { node cursor }` and `pageInfo` |
| `:ddb/max-pages` | `Query` page budget of a filtered read (default 5) |
| `:ddb/page-size` | `Limit` of each `Query` page (default `limit`, or `limit + 1` on connections) |
| `:ddb/max-in-values` | Bound of an `:in` filter or `:ddb/row-authz` `:in` list (default 100; lists split into `IN` groups of 100) |
| `:ddb/scan-forward` | Default sort direction (overridden by `sortDir` / `scanForward`) |
| `:ddb/consistent-read?` | Sends `ConsistentRead: true` (supported on base tables and LSIs, not GSIs) |
| `:ddb/return-consumed-capacity` | `:none`, `:total`, or `:indexes`, emitted as `ReturnConsumedCapacity` |

Operation inference: list or connection fields and to-one fields with an index or a sort key condition are `Query`; a to-one root field over table keys is `GetItem`; a to-one field with a `:parent/*` key is `BatchGetItem`. A child field references at most one `:parent/*` field, because `grafir` batches a child step by one parent key. When that parent field has a `:ddb/attr` alias, the step is keyed by the attribute keyword, which both decoded rows and raw items returned by resolvers carry.

Every GraphQL argument of an access field must be either an applicable planner-reserved argument (`filter` with `:ddb/filters`; `after` / `cursor` on connections; `limit` / `first` on lists and connections; `sortDir` / `scanForward` on queries) or an unreserved argument mapped by `:ddb/pk`, `:ddb/sk`, `:ddb/args`, or `:ddb/row-authz`. Mapping a reserved argument name in a key template, `:ddb/args`, or `:ddb/row-authz` fails schema compilation so an argument is never interpreted twice. Non-access, non-resolver fields of a `:ddb` type take no arguments.

## Planning (`grafir.ddb.plan/plan-step`)

`plan-step` is pure and deterministic. For one field selection it:

1. Binds `:ctx/*` and `:arg/*` operands (blank strings count as missing) and evaluates templates with `kernel/eval-template`.
2. Decides access with `kernel/validate-access`. A missing operand produces a `:ddb/empty` step (`:ddb/empty-reason :missing-key-operand`) that sends nothing.
3. Partially evaluates row authorization with `grafir.auth/simplify-rule`: `:deny` produces a `:ddb/empty` step (`:row-authz-denied`). On `Query` steps, a residual predicate compiles into `FilterExpression` (`:self`, `:=`, `:in`, `:is-null`, `:and`, `:or`, `:not`); on `GetItem`, `BatchGetItem`, and `Query` steps alike, the residual rule is kept as `:ddb/row-authz` for post-decode per-row enforcement (with every attribute read by the rule projected as a helper and aliased into `:ddb/decode`). On GSI/LSI `Query` steps, `FilterExpression` forbids only the queried index's key attributes (`key-attrs`), allowing filters on projected base-table `pk` and `sk` attributes as DynamoDB permits.
4. Builds the projection with `kernel/build-projection`: selected fields (statically denied ones as `:static-deny`), `grafir`-injected parent keys and `:requires` (as helpers), key attributes, cursor attributes of connections, and attributes read by row authorization. The JSON attribute is projected only when a `:ddb/json?` field is selected.
5. Aliases every attribute as `#aN` (key condition attributes first, then first-seen order) and every value as `:vN`. Only placeholders that appear in an expression are emitted, and `ExpressionAttributeValues` is omitted when empty, as DynamoDB requires.

Step kinds: `:ddb/get-item`, `:ddb/query`, `:ddb/batch-get`, `:ddb/child-query`, and `:ddb/empty`. Each step carries `:ddb/request` (the exact JSON-ready request; child steps hold `{:ddb/parent-key slot}` placeholders and `:ddb/key-template`), `:ddb/decode`, `:ddb/limit`, and `:ddb/cardinality`.

`validate-plan-field` rejects, unless the rule folds statically to `:allow`: filter arguments, filter `:ddb/args`, and partition or sort key conditions over `:on-deny :mask` fields (`:masked-column-in-filter`), plus connections whose cursor attributes include any `:on-deny :mask` or guarded `:auth` field (`:masked-column-in-cursor`). Filters and row authorization over `:ddb/json?` fields are rejected at schema/plan time because DynamoDB cannot evaluate predicates inside serialized JSON strings.

Cursors are canonical URL-safe Base64 JSON `ExclusiveStartKey` maps (`codec/encode-cursor`). Non-canonical encodings (extra padding, trailing bytes, unsorted or duplicate JSON keys) and cursors whose key attributes, key types, or bound partition key do not match fail with a public `BAD_USER_INPUT` error (`plan/validate-cursor-key!` attaches a private `:ddb/cursor-reason` to `ex-data` for `:on-error` diagnostics without exposing it in GraphQL `extensions`).

## Execution (`grafir.ddb.adapter`)

- `GetItem` and `Query` send `:ddb/request` unchanged. Note that DynamoDB evaluates `Query` `"Limit"` **before** applying `FilterExpression`. `run-query` reads pages until it collects the wanted items (`limit`, plus 1 on connections), the partition ends, or the page cap is reached (`:ddb/max-pages` when `FilterExpression` is active; `max(max-pages, ceil(want / Limit) + 2)` when unfiltered).
- On connections (`:ddb/connection? true`), `hasNextPage` is true when the extra item was found or when the page budget ended with a remaining `LastEvaluatedKey` (`:resume-key`, which becomes `endCursor` even if the scanned window yielded zero matching edges). `startCursor` is taken from the first authorized edge (`(:cursor (first edges))`) so keys of rows dropped by residual `:ddb/row-authz` are not exposed there.
- On non-connection `:many` list fields, execution stops at the `:ddb/max-pages` budget and drops rows rejected by residual `:ddb/row-authz` without unbounded read-ahead, so sparse filters or residual row authorization may return fewer than `limit` items. Use `:ddb/connection? true` when callers need cursor continuation across sparse partitions.
- `BatchGetItem` computes each parent's key from `:ddb/key-template` (fail closed per parent) and calls `client/batch-get-item`, which deduplicates and chunks keys with `kernel/chunk-batch-keys` and retries `UnprocessedKeys` with bounded backoff under the request deadline.
- Child queries run one `Query` per distinct parent key value under the shared operation deadline.
- Field-level `:ddb/return-consumed-capacity` accepts `:none`, `:total`, or `:indexes`. The adapter's `:on-consumed-capacity` callback (or `:ddb/on-consumed-capacity` in `:adapter-ctx`) receives `[operation capacity-map]` for each reported table in every successful response.
- Rows are decoded (`codec/decode-item`), merged with selected JSON payload fields (top-level attributes win), given their `:ddb/attr` aliases, aligned with GraphQL scalars (`codec/align-scalar`, sorting numeric sets numerically and other sets lexicographically), and filtered by residual `grafir.auth/eval-record`.
- `read-field-value` reads by field name and then by `:ddb/attr`, so resolver results (such as a mutation returning the item it wrote) need no manual decoding step.
- `wrap-operation` resolves the client once per operation from `:ddb/client` in `:adapter-ctx`, the adapter's `:client`, or a lazily created environment client (never created during `explain`).

## Transport (`grafir.ddb.client`, `grafir.ddb.sigv4`)

Requests are SigV4-signed `POST` calls (`content-type`, `host`, `x-amz-date`, optional `x-amz-security-token`, `x-amz-target`) over an HTTP/1.1 `java.net.http.HttpClient`. `sigv4/sign` rejects control characters (CR/LF/NUL) in credentials and headers as well as whitespace or delimiters in `access-key-id`, `region`, and `service`, and preserves trailing slashes on dot-segment paths (`/.`, `/..`).

The remaining request budget (`:timeout-ms` from `grafir`) bounds each `HttpRequest` timeout. HTTP 5xx, HTTP 429, modeled throttling errors, HTTP 200 malformed JSON (`InvalidResponse`), `HttpConnectTimeoutException`, and connection-level `IOException`s (including a pooled keep-alive connection closed by the peer) are retried with lock-free jittered exponential backoff (`ThreadLocalRandom`) while budget remains; read timeouts and credential errors are not retried. `client/close!` closes an internally created `HttpClient` while leaving a caller-supplied `:http-client` open. All failures throw a masked `ex-info` (`"Database query failed"`, `{:grafir/error :ddb-error :grafir/error-kind :database ...}`) with the original error as cause.

## AWS Lambda (`grafir.ddb.lambda`)

- `apigw-v2->ring` / `ring->apigw-v2` and `apigw-v1->ring` / `ring->apigw-v1` convert events (Base64 bodies, merged `cookie` headers and `cookies` arrays, multi-value headers and query parameters with single-value fallbacks when multi-value maps are empty, multi-value `Set-Cookie` headers isolated in v1 `multiValueHeaders`, and sequential response bodies) and expose authorizer claims as `:apigw/claims`.
- `ring-lambda-handler` constructs `grafir.http/ring-handler` **once** at initialization using `grafir` 0.3.1's `:timeout-ms-fn`, composing any caller `:timeout-ms-fn`, `:grafir/timeout-ms`, and `:timeout-ms` with `Lambda-Runtime-Deadline-Ms` minus `:deadline-margin-ms` so the Lambda deadline can never be bypassed. Malformed Base64 request bodies return an HTTP 400 `BAD_REQUEST` JSON response instead of raising an unhandled invocation error.
- `run-runtime-loop!` validates `:handler` / `:init` up front, polls `/2018-06-01/runtime/invocation/next` (validating non-blank request IDs and parsing deadlines safely), logs `:init` and handler stack traces (with request ID) as well as non-2xx Runtime API POST statuses to `stderr`, rethrows fatal `VirtualMachineError`s (other than `StackOverflowError`) and `ThreadDeath` after attempting error reporting, and restores thread interrupt status on `InterruptedException`. Each Runtime API request retries connection-level `IOException`s at most twice (10 ms, then 20 ms) after freeze/thaw keep-alive drops, never retrying HTTP status responses or timeouts.

## GraalVM `native-image` Smoke Test (`make test-native`)

`scripts/run-native-smoke.sh` builds and runs `grafir.ddb.smoke-main` in a temporary directory using portable POSIX and Python helpers (`x86_64-linux` and `aarch64-darwin`):

1. AOT-compiles the entrypoint and every namespace it loads (`-M:smoke`, direct linking, `*warn-on-reflection*`); any reflection warning fails the run.
2. Runs `native-image --initialize-at-build-time=<packages> -H:+ReportExceptionStackTraces`, where `<packages>` are the top-level packages of the AOT class tree (`borkdude,clojure,grafir,leanfran,malli`). No `META-INF/native-image` reflection, resource, or proxy configuration is needed.
3. Runs the binary in `explain` mode: compiles a Single-Table schema and asserts tenant key binding, static-deny projection omission, an empty plan for an anonymous caller, and a fail-closed `:ddb/empty` step (`:missing-key-operand`) when `:sub` is missing.
4. Starts an ephemeral `moto_server` (unless `DYNAMODB_ENDPOINT` is set) and runs the binary in `e2e` mode through `grafir.ddb.lambda/ring-lambda-handler`, asserting JSON payload fields, masking, two connection pages, and `UNAUTHENTICATED` without claims.

Ranges over 3 runs on `x86_64` Linux (6 cores) with GraalVM CE 25.0.5.1 (in-process figures from the last run):

| Measurement | Native binary | JVM (AOT classes) |
|---|---|---|
| Binary size | 44.25 MiB (image heap 24.6 MiB, code 19.0 MiB) | |
| Build time | AOT 11 to 13 s, `native-image` 6 to 7 min (peak RSS 2.7 GiB) | |
| `explain` wall clock (process start to exit) | 9 to 16 ms | 2940 to 2960 ms |
| `explain` in process: `compile-schema` / 4 explains | 1.3 ms / 1.6 ms | 50 ms / 71 ms |
| `e2e` wall clock (including table creation and seeding) | 287 to 344 ms | 4320 to 5170 ms |
| `e2e` first / second Lambda invocation | 14 to 20 ms / 11 to 16 ms | 227 to 244 ms / 70 to 98 ms |

Most of the native `e2e` wall clock is `moto_server` table creation and seeding (250 to 290 ms). The measurements above were taken on `x86_64` Linux rather than the `provided.al2023` `arm64` deployment target.

## Known Limits

- Per-field metadata validation runs in `compile-field-meta` (`compile-schema`), while target-type `:ddb/table` inheritance and connection `edges { node }` shape checks run when `plan-step` inspects a field selection (even though `grafir` 0.3.1 supplies `:all-types` in `schema-opts`).
- `FieldValueAdapter/read-field-value` receives no type definition, so a resolver returning a raw item with an undecoded JSON attribute must decode it with `grafir.ddb.core/decode-item` and `{:json-attr ...}`.
- A JSON payload attribute cannot be partially projected; `:on-deny :mask` is rejected on `:ddb/json?` fields.
