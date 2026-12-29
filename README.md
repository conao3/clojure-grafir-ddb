<p align="center"><img src="docs/assets/banner.png" alt="grafir-ddb: Inspectable DynamoDB adapter and AWS Lambda runtime helper for grafir" width="880"></p>
<p align="center"><strong>Inspectable DynamoDB adapter and AWS Lambda runtime helper for grafir</strong></p>
<p align="center"><a href="https://clojars.org/io.github.conao3/grafir-ddb"><img src="https://img.shields.io/clojars/v/io.github.conao3/grafir-ddb.svg" alt="Clojars"></a> <a href="https://github.com/conao3/clojure-grafir-ddb/releases"><img src="https://img.shields.io/github/v/release/conao3/clojure-grafir-ddb" alt="GitHub Release"></a> <a href="https://github.com/conao3/clojure-grafir-ddb/actions/workflows/ci.yml"><img src="https://img.shields.io/github/actions/workflows/ci.yml/badge.svg?branch=master" alt="CI"></a> <a href="LICENSE"><img src="https://img.shields.io/github/license/conao3/clojure-grafir-ddb" alt="License: Apache-2.0"></a> <a href="deps.edn"><img src="https://img.shields.io/badge/Clojure-1.12.8-5881D8" alt="Clojure 1.12.8"></a> <a href="lean/lean-toolchain"><img src="https://img.shields.io/badge/Lean-v4.37.1-blue" alt="Lean v4.37.1"></a> <a href="https://github.com/conao3/clojure-grafir-ddb/stargazers"><img src="https://img.shields.io/github/stars/conao3/clojure-grafir-ddb?style=flat" alt="GitHub stars"></a></p>
<p align="center"><a href="#quick-start">Quick start</a> | <a href="#example">Example</a> | <a href="#namespaces">Namespaces</a> | <a href="#license">License</a></p>
<h1>grafir-ddb</h1>

Hand-written GraphQL resolvers over DynamoDB hide key construction, projection expressions, and AWS SDK I/O inside imperative callbacks, making access patterns hard to audit before deployment. `grafir-ddb` compiles GraphQL operations into plain EDN DynamoDB requests (`GetItem`, `Query`, `BatchGetItem`) before any network call, checks key binding and field projection with a Lean 4 verified kernel (`lean/GrafirDdb/Access.lean`, compiled via `leanfran`), and executes SigV4-signed DynamoDB JSON 1.0 calls over JDK `HttpClient`.

## Quick start

Add `grafir-ddb` to `deps.edn` (requires Clojure 1.12.8; depends on `grafir` 0.3.1):

```clojure
{:deps
 {io.github.conao3/grafir-ddb {:mvn/version "0.2.0"}}}
```

## Example

Compile a schema with `grafir.ddb.core/adapter` and inspect the generated DynamoDB request with `grafir/explain`. No AWS credentials or live table are required.

```clojure
(require '[grafir.core :as grafir]
         '[grafir.ddb.core :as ddb])

(def schema
  (grafir/compile-schema
    {:adapter (ddb/adapter {:table "users"})
     :types
     {:User {:fields {:id {:type :ID}
                      :name {:type :String}}}}
     :queries
     {:user {:type :User
             :args {:id {:type :ID}}
             :ddb {:op :get-item
                   :key {:pk [:arg :id]}}}}}))

(grafir/explain schema "{ user(id: \"u-1\") { id name } }")
```

Output:

```clojure
{:op :get-item
 :target "DynamoDB_20120810.GetItem"
 :request {:TableName "users"
           :Key {"pk" {"S" "u-1"}}
           :ProjectionExpression "#f0, #f1"
           :ExpressionAttributeNames {"#f0" "id"
                                      "#f1" "name"}}}
```

When you are ready to run against DynamoDB or DynamoDB Local, pass a client from `grafir.ddb.core/make-client` and execute the compiled schema.

## Namespaces

| Namespace | Purpose |
| :--- | :--- |
| `grafir.ddb.core` | `adapter`, `make-client`, and DynamoDB item / cursor codecs |
| `grafir.ddb.client` | `invoke!`, `get-item`, `query`, `batch-get-item`, and write calls over JDK `HttpClient` with SigV4 signing |
| `grafir.ddb.admin` | Table administration operations |
| `grafir.ddb.lambda` | `ring-lambda-handler` and `run-runtime-loop!` for AWS Lambda (`provided.al2023`) |

Key capabilities:

- **Inspectable planning**: Compile GraphQL queries to plain EDN DynamoDB payloads (`GetItem`, `Query`, `BatchGetItem`) without AWS I/O.
- **Verified access kernel**: Key binding and field projection rules are proved in Lean 4 (`lean/GrafirDdb/Access.lean`) and compiled through `leanfran`.
- **Direct JDK HTTP client**: Executes SigV4-signed DynamoDB JSON 1.0 requests using `java.net.http.HttpClient`.
- **AWS Lambda runtime helper**: Run Ring handlers on `provided.al2023` custom runtimes via `grafir.ddb.lambda`.

See [docs/architecture.md](docs/architecture.md) for the compilation pipeline, Lean 4 kernel design, and Lambda runtime layout.

## License

Licensed under the Apache License 2.0. See [LICENSE](LICENSE) for details.
