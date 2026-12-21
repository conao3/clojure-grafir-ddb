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
  <a href="#installation-depsedn">Installation</a> |
  <a href="#aws-lambda-and-graalvm-native-image">Lambda & Native Image</a> |
  <a href="#verification">Verification</a> |
  <a href="#documentation">Documentation</a> |
  <a href="#development">Development</a> |
  <a href="#license">License</a>
</p>

# grafir-ddb

`grafir-ddb` (`io.github.conao3/grafir-ddb`) is an open-source Amazon DynamoDB adapter and AWS Lambda (`provided.al2023`) runtime helper for [grafir](https://github.com/conao3/clojure-grafir). It compiles GraphQL operations into inspectable DynamoDB request plans (`GetItem`, `Query`, `BatchGetItem`) before any network I/O, enforces Single-Table tenant key binding and projection minimization through a Lean 4 verified kernel, and talks to DynamoDB using only JDK `java.net.http.HttpClient` and SigV4 with zero AWS Java SDK v2 dependencies.

**Name Origin:** `grafir-ddb` pairs **grafir** (the inspectable Plan-IR GraphQL engine) with **DDB** (Amazon DynamoDB).

**Primary Use Case:** A JVM Clojure or GraalVM `native-image` AWS Lambda engineer inspects every DynamoDB `GetItem`, `Query`, and `BatchGetItem` request, tenant partition key binding, `ProjectionExpression`, and `FilterExpression` as plain EDN before touching AWS, catching unintended `Scan`s and cross-tenant key leaks in millisecond unit tests.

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
- The partition key is bound to `"U#u-42"` and the sort key condition is `begins_with(#a1, :v1)` with `"NOTE#"`; every attribute name goes through `ExpressionAttributeNames`, so reserved words never collide.
- The statically denied masked field `notes` is omitted from `ProjectionExpression`.
- A ctx without `:sub` (for example `{:user-id "u-42"}`) plans a `:ddb/empty` step: no request is sent, and no partial key such as `"U#"` is ever built.

To execute, give the adapter a client (`(grafir-ddb/adapter {:client (grafir-ddb/make-client)})`, configured from `DYNAMODB_ENDPOINT`, `AWS_REGION`, and `AWS_*` credentials) and call `grafir/execute`.

### Read consistency and capacity

Set `:ddb/consistent-read? true` on a field for strongly consistent table or
local secondary index reads. DynamoDB does not support strong consistency on
global secondary indexes.

Set `:ddb/return-consumed-capacity` on a field to `:total` or `:indexes` to
request capacity totals or table and index details. The option is visible
as `"ReturnConsumedCapacity"` in `grafir/explain` and is omitted by default.
To receive the reported values, pass `:on-consumed-capacity` to
`grafir-ddb/adapter`, or override it for one GraphQL execution with
`:adapter-ctx {:ddb/on-consumed-capacity callback}`. The callback takes the
DynamoDB operation name and one raw DynamoDB capacity map per table reported
for each response, including query pages, batch chunks, and successful
responses with unprocessed keys. This does not change GraphQL results.

## Installation (`deps.edn`)

```clojure
{:deps {io.github.conao3/grafir     {:mvn/version "0.3.0"}
        io.github.conao3/grafir-ddb {:mvn/version "0.1.1"}}}
```

## AWS Lambda and GraalVM `native-image`

`grafir.ddb.lambda` bridges API Gateway HTTP API (v2) and REST API (v1) events to `grafir.http/ring-handler` and includes a zero-dependency `provided.al2023` Custom Runtime loop (`run-runtime-loop!`) using `java.net.http.HttpClient`. All namespaces compile with zero reflection warnings.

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

`make test-native` builds a standalone `native-image` binary with no reflection or resource configuration and runs it offline (`grafir.core/explain`) and against a live `moto_server` through `ring-lambda-handler`: the binary starts and plans in 10 to 20 ms and answers a Lambda GraphQL invocation over SigV4-signed HTTP in about 15 to 20 ms (see [docs/architecture.md](docs/architecture.md#graalvm-native-image-smoke-test-make-test-native)).

The default `:context-fn` turns authorizer claims (`requestContext.authorizer.jwt.claims` for v2, `requestContext.authorizer.claims` for v1) into `{:sub <sub> :claims claims}`.

## Verification

Core access safety (fail-closed key templates, Scan rejection, static-deny projection omission, and 100-key `BatchGetItem` chunking) is proved in Lean 4 (`lean/`), mutation-audited with `leanassay` (`audit/`, 68 mutants, 62 killed, 6 stillborn, 0 holes, and 0 timeouts), and compiled to Clojure (`src/grafir/ddb/generated/`) via `leanfran`. End-to-end execution is verified against a live HTTP DynamoDB server (`moto_server` or `DYNAMODB_ENDPOINT`) and GraalVM `native-image`.

## Documentation

- [CHARTER.md](CHARTER.md): Immutable product purpose and invariants.
- [REQUIREMENTS.md](REQUIREMENTS.md): Ideal user-facing requirements.
- [docs/architecture.md](docs/architecture.md): Internal architecture, Lean kernel, and Lambda integration.

## Development

CI runs `make check`, which builds the Lean sources and checks proof hygiene under `lean/` using `lean/leankeel.toml`. The separate `make audit` target uses `lean-leanassay` at `da091b2d76c449ecb2894de1e7f9650c5a2edb0f`.

```bash
nix develop
make check        # formatting, Lean build and hygiene, code generation, lint, and tests
make audit        # Lean 4 mutation audit via leanassay
make test-ddb     # Live HTTP DynamoDB integration tests (moto_server or DYNAMODB_ENDPOINT)
make test-native  # GraalVM native-image smoke build and execution test
```

## License

Apache License 2.0. See [LICENSE](LICENSE).
