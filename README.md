<p align="center">
  <img src="docs/assets/banner.png" alt="grafir-ddb: Inspectable DynamoDB adapter and AWS Lambda runtime helper for grafir" width="880">
</p>

<p align="center"><strong>Inspectable DynamoDB adapter and AWS Lambda runtime helper for grafir</strong></p>

<p align="center">
  <a href="https://clojars.org/io.github.conao3/grafir-ddb"><img src="https://img.shields.io/clojars/v/io.github.conao3/grafir-ddb.svg" alt="Clojars"></a>
  <a href="https://github.com/conao3/clojure-grafir-ddb/releases"><img src="https://img.shields.io/github/v/release/conao3/clojure-grafir-ddb" alt="GitHub Release"></a>
  <a href="https://github.com/conao3/clojure-grafir-ddb/actions/workflows/ci.yml"><img src="https://img.shields.io/github/actions/workflows/ci.yml/badge.svg?branch=master" alt="CI"></a>
  <a href="LICENSE"><img src="https://img.shields.io/github/license/conao3/clojure-grafir-ddb" alt="License: Apache-2.0"></a>
  <a href="deps.edn"><img src="https://img.shields.io/badge/Clojure-1.12.8-5881D8" alt="Clojure 1.12.8"></a>
  <a href="lean/lean-toolchain"><img src="https://img.shields.io/badge/Lean-v4.35.0-blue" alt="Lean v4.35.0"></a>
  <a href="https://github.com/conao3/clojure-grafir-ddb/stargazers"><img src="https://img.shields.io/github/stars/conao3/clojure-grafir-ddb?style=flat" alt="GitHub stars"></a>
</p>

<p align="center">
  <a href="#quick-example">Quick Example</a> |
  <a href="#features">Features</a> |
  <a href="#installation-depsedn">Installation</a> |
  <a href="#aws-lambda-and-graalvm-native-image">Lambda & Native Image</a> |
  <a href="#defaults-and-limitations">Defaults & Limitations</a> |
  <a href="#verification">Verification</a> |
  <a href="#documentation">Documentation</a> |
  <a href="#development">Development</a> |
  <a href="#license">License</a>
</p>

# grafir-ddb

Hand-written DynamoDB GraphQL resolvers bury access patterns inside imperative code: a missing `:sub` claim can turn `(str "U#" (:sub ctx))` into a bare `"U#"` prefix, masked columns still cross the wire before post-filtering, and accidental `Scan` or N+1 lookups stay hidden until queries hit AWS. Adding AWS Java SDK v2 and Netty on top increases cold-start time, binary size, and reflection configuration on AWS Lambda.

`grafir-ddb` (`io.github.conao3/grafir-ddb`) compiles [grafir](https://github.com/conao3/clojure-grafir) GraphQL operations into plain EDN DynamoDB requests (`GetItem`, `Query`, `BatchGetItem`) before any network I/O, checks key binding and projection rules through a Lean 4 verified kernel, and executes signed DynamoDB JSON 1.0 calls and `provided.al2023` Lambda loops over standard JDK `java.net.http.HttpClient`.

Run the offline README plan check from a checkout with one command (zero AWS credentials or network calls):

```bash
nix develop -c clojure -M:test --focus grafir.ddb.readme-test
```

| Scenario | Before (manual resolver + AWS SDK v2) | After (`grafir-ddb` Plan IR + JDK HTTP) |
|---|---|---|
| Missing tenant operand (`{:user-id "u-42"}` without `:sub`) | `(str "U#" (:sub ctx))` builds `"U#"` at runtime | `grafir/explain` emits `{:step/kind :ddb/empty, :ddb/empty-reason :missing-key-operand, :ddb/missing-operands [:ctx/sub]}` and sends 0 requests |
| Unauthorized `:on-deny :mask` field (`notes` for `:member`) | Attribute is read from DynamoDB and stripped in memory | Omitted from `ProjectionExpression` (`"#a2, #a3, #a0, #a1"` over `note_id`, `title`, `pk`, `sk` only) |
| Unintended `Scan` or N+1 child lookups | Discovered in production metrics or logs | `Scan` fails schema compilation; `:parent/*` lookups deduplicate into 100-key `BatchGetItem` chunks |
| AWS Lambda runtime footprint | AWS Java SDK v2 + Netty + reflection configs | JDK `HttpClient` + `javax.crypto` SigV4 with 0 reflection warnings on JVM and GraalVM `native-image` |

**Name Origin:** `grafir-ddb` pairs **grafir** (the inspectable Plan-IR GraphQL engine) with **DDB** (Amazon DynamoDB).

## Quick Example

```clojure
(require '[grafir.core :as grafir]
         '[grafir.ddb.core :as grafir-ddb])

(def compiled
  (grafir/compile-schema
    {:adapters {:ddb (grafir-ddb/adapter)}
     :auth-mode :strict
     :types {:Note {:adapter :ddb
                    :ddb/table "app-main"
                    :fields {:id    {:type [:non-null :ID] :ddb/attr :note_id}
                             :title {:type [:non-null :String]}
                             :notes {:type :String
                                     :auth [:role :admin]
                                     :on-deny :mask}}}
             :Query {:fields {:notes {:type [:list :Note]
                                      :auth [:authenticated]
                                      :max 50
                                      :args {:limit {:type :Int :default 20}}
                                      :adapter :ddb
                                      :ddb/op :query
                                      :ddb/pk [:prefix "U#" :ctx/sub]
                                      :ddb/sk [:begins-with "NOTE#"]}}}}}))

(-> (grafir/explain compiled
      "query ListNotes($limit: Int = 20) { notes(limit: $limit) { id title notes } }"
      {:variables {:limit 20}
       :ctx {:sub "u-42" :roles #{:member}}})
    :plan/steps
    first
    :ddb/request)
;; => {"TableName" "app-main"
;;     "KeyConditionExpression" "#a0 = :v0 AND begins_with(#a1, :v1)"
;;     "ProjectionExpression" "#a2, #a3, #a0, #a1"
;;     "ExpressionAttributeNames" {"#a0" "pk" "#a1" "sk" "#a2" "note_id" "#a3" "title"}
;;     "ExpressionAttributeValues" {":v0" {"S" "U#u-42"} ":v1" {"S" "NOTE#"}}
;;     "Limit" 20
;;     "ScanIndexForward" true}
```

`grafir/explain` returns an immutable Plan IR EDN map without AWS credentials or network access:
- The partition key is bound to `"U#u-42"` and the sort key condition is `begins_with(#a1, :v1)` with `"NOTE#"`; every attribute name goes through `ExpressionAttributeNames`, so DynamoDB reserved words never collide.
- The statically denied masked field `notes` is omitted from `ProjectionExpression`.
- A ctx without `:sub` (for example `{:user-id "u-42"}`) plans a `:ddb/empty` step that names the missing operand (`:ddb/missing-operands [:ctx/sub]`): no request is sent, and no partial key such as `"U#"` is ever built.

To execute against DynamoDB, supply a client (`(grafir-ddb/adapter {:client (grafir-ddb/make-client)})`, configured from `DYNAMODB_ENDPOINT`, `AWS_REGION`, and `AWS_*` credentials) and call `grafir/execute`.

## Features

See [Schema Metadata in `docs/architecture.md`](docs/architecture.md#schema-metadata) for the complete `:ddb/*` type and field reference:

- **Single-Table key templates (`:ddb/pk`, `:ddb/sk`)**: Combine literals, `:ctx/*` claims, `:arg/*` GraphQL arguments, and `:parent/*` keys with `:prefix`, `:concat`, `:=`, `:begins-with`, `:between`, `:<`, `:<=`, `:>`, and `:>=` over `:S` or `:N` key attributes.
- **Secondary indexes (`:ddb/index`)**: Query GSIs and LSIs with `:ddb/pk-attr`, `:ddb/sk-attr`, and `:ddb/table-key-attrs` cursor validation.
- **Relay connections (`:ddb/connection?`)**: Paginate `edges { node cursor }` and `pageInfo` using canonical URL-safe Base64 `ExclusiveStartKey` cursors, optionally signed with HMAC-SHA256 (`:cursor-key`), and bounded `:ddb/max-pages` filter scans.
- **JSON payload attributes (`:ddb/json-attr`, `:ddb/json?`)**: Project a single `S` JSON attribute (such as `data`) only when payload fields are selected, while top-level attributes always take precedence.
- **Row authorization and filters (`:ddb/row-authz`, `:ddb/filters`, `:ddb/args`)**: Partially evaluate `grafir.auth` rules at plan time, compile residual predicates and filters into `FilterExpression`, re-verify returned rows in process, and block filter, key, or cursor inference over unauthorized masked or guarded fields.
- **100-key `BatchGetItem` and child queries (`:parent/*`)**: Deduplicate sibling point lookups into chunks of at most 100 keys with bounded `UnprocessedKeys` backoff under the remaining request deadline, and run child `Query` steps on a bounded number of virtual threads within `:ddb/max-parents`; `grafir/explain` shows the resulting `:ddb/max-requests`.
- **Read consistency and capacity telemetry (`:ddb/consistent-read?`, `:ddb/return-consumed-capacity`)**: Request strong consistency on tables or LSIs, and inspect or stream per-table `ConsumedCapacity` maps via `:on-consumed-capacity` (or per-request `:ddb/on-consumed-capacity` in `:adapter-ctx`) without altering GraphQL responses.

## Installation (`deps.edn`)

```clojure
{:deps {io.github.conao3/grafir     {:mvn/version "0.3.1"}
        io.github.conao3/grafir-ddb {:mvn/version "0.1.1"}}}
```

Public namespaces:
- `grafir.ddb.core`: everything a schema and its mutation resolvers need: `adapter`, `make-client`, `put-item`, `update-item`, `delete-item`, `encode-item`, `decode-item`, `encode-cursor`, `decode-cursor`.
- `grafir.ddb.client`: the low-level signed client (`invoke!`, `get-item`, `query`, `batch-get-item`, the item writes above) and its lifecycle (`close!`).
- `grafir.ddb.admin`: table management (`create-table`, `delete-table`, `describe-table`) for emulators, fixtures, and provisioning scripts.
- `grafir.ddb.lambda`: API Gateway v1/v2 Ring converters, `ring-lambda-handler`, and `run-runtime-loop!`.

## AWS Lambda and GraalVM `native-image`

`grafir.ddb.lambda` converts API Gateway HTTP API (v2) and REST API (v1) events to and from Ring maps, builds `grafir.http/ring-handler` once at cold start with per-invocation deadline propagation (`:timeout-ms-fn`), and provides a zero-dependency `provided.al2023` Custom Runtime loop (`run-runtime-loop!`). All namespaces compile with zero reflection warnings.

```clojure
(require '[grafir.ddb.lambda :as lambda])

(defn -main
  [& _]
  (lambda/run-runtime-loop!
    {:init (fn []
             (lambda/ring-lambda-handler
               {:schema compiled          ; adapter built with (grafir-ddb/adapter {:client (grafir-ddb/make-client)})
                :api-version :auto        ; :v2 (HTTP API), :v1 (REST API), or :auto
                :timeout-ms 10000}))}))   ; also bounded by Lambda-Runtime-Deadline-Ms
```

The default `:context-fn` extracts authorizer claims (`requestContext.authorizer.jwt.claims` for v2, `requestContext.authorizer.claims` for v1) into `{:sub <sub> :claims claims}`.

The loop reports an `:init` failure to `/runtime/init/error` and rethrows it, so the process exits non-zero. A response that the Runtime API rejects with HTTP 4xx (413 above 6 MB) ends as an invocation error and the loop goes on, while HTTP 5xx throws. `:xray-trace-property? true` exposes `Lambda-Runtime-Trace-Id` as the `com.amazonaws.xray.traceHeader` system property.

`make test-native` builds a standalone GraalVM CE 25 `native-image` binary with no reflection or resource configuration files and exercises both offline `grafir.core/explain` and live `moto_server` invocations through `ring-lambda-handler`. On 6-core `x86_64` Linux (GraalVM CE 25.0.5.1), the binary starts and plans 4 queries in 9 to 16 ms and answers a signed Lambda GraphQL invocation in 14 to 20 ms (`provided.al2023` `arm64` is the target deployment runtime; see [docs/architecture.md](docs/architecture.md#graalvm-native-image-smoke-test-make-test-native)).

## Defaults and Limitations

- **Region and credentials**: `make-client` reads `AWS_REGION` / `AWS_DEFAULT_REGION` and throws when neither `:region` nor those variables are set, unless a custom endpoint is given (which then signs for `us-east-1`). Credentials come from `:credentials` (a map or 0-arg provider function) or `AWS_ACCESS_KEY_ID`, `AWS_SECRET_ACCESS_KEY`, and `AWS_SESSION_TOKEN`; EC2/ECS IMDS and `~/.aws` profile files are not queried.
- **Timeouts, retries, and page caps**: Default `:timeout-ms` is `10000`, `:attempt-timeout-ms` is `3000` (one HTTP attempt of a read; a write that times out may have been applied, so it keeps the whole budget and is not sent again), `:connect-timeout-ms` is `5000`, `:max-retries` is `3` (`:base-backoff-ms` `25`), `:max-unprocessed-retries` is `8`, `:ddb/max-pages` is `5`, `:ddb/max-parents` is `1000`, and `:child-query-concurrency` is `8`. `:verify-crc32? true` checks `x-amz-crc32` on successful responses. DynamoDB evaluates `Query` `Limit` before `FilterExpression`; non-connection `:many` list queries read on past filtered and unauthorized rows but stop at their page budget, while `:ddb/connection? true` returns `hasNextPage` and a resumable `endCursor`.
- **Endpoint TLS**: `:endpoint` and `DYNAMODB_ENDPOINT` accept `http://` URLs only for loopback hosts (`moto_server`, DynamoDB Local), so `x-amz-security-token` and item data are never sent in cleartext by accident. `:allow-insecure-endpoint? true` accepts other hosts, such as a container network.
- **Cursors, scalar precision, and set ordering**: Pagination cursors are canonical URL-safe Base64 JSON `ExclusiveStartKey` maps validated against the bound partition key and key types; they are not encrypted. With the adapter option `:cursor-key` (a secret of at least 32 bytes) they are signed, and unsigned or altered cursors are `BAD_USER_INPUT`. GraphQL `:Float` aligns DynamoDB 38-digit `N` numbers to IEEE-754 `double` (use a custom scalar when exact `BigDecimal` precision is required). Decoded numeric sets (`NS`) sort numerically and other sets sort lexicographically.
- **Adapter vs low-level client boundary**: `Scan` rejection, fail-closed key templates, and mask non-interference are enforced by `grafir.ddb.core/adapter`. The item writes of `grafir.ddb.core`, `grafir.ddb.client`, and `grafir.ddb.admin` send signed DynamoDB operations without schema checks so mutation resolvers and fixtures can write items directly.

## Verification

Core access safety (fail-closed key templates, `Scan` rejection, static-deny projection omission, and 100-key `BatchGetItem` chunking) is proved in Lean 4 (`lean/`), mutation-audited with `leanassay` (`audit/`, 146 mutants, 138 killed, 8 stillborn, 0 holes, and 0 timeouts), and compiled to Clojure (`src/grafir/ddb/generated/`) via `leanfran`. See [Trusted Computing Base in `docs/architecture.md`](docs/architecture.md#trusted-computing-base-tcb) for the exact boundary between Lean proofs and Clojure test suites.

## Documentation

- [CHARTER.md](CHARTER.md): Immutable product purpose and invariants.
- [REQUIREMENTS.md](REQUIREMENTS.md): User-facing functional and quality requirements.
- [docs/architecture.md](docs/architecture.md): Internal architecture, Schema Metadata reference, Trusted Computing Base (TCB), and Lambda integration.

## Development

CI runs `make check`, `make jar`, and (when Lean or audit files change) `make audit`, plus `make test-native` on `x86_64` and `arm64` Linux every week and on demand.

```bash
nix develop
make check        # formatting, Lean build and hygiene, code generation, lint, and unit + moto_server tests
make audit        # Lean 4 mutation audit via leanassay
make test-ddb     # Live HTTP DynamoDB integration tests (loopback moto_server or DYNAMODB_ENDPOINT)
make test-native  # GraalVM native-image smoke build and execution test
make jar          # Build Clojars JAR and POM artifacts
```

## License

Apache License 2.0. See [LICENSE](LICENSE).
