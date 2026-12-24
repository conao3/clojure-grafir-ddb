# grafir-ddb Project Charter

`grafir-ddb` (`io.github.conao3/grafir-ddb`) is an open-source DynamoDB adapter and AWS Lambda runtime helper for [grafir](https://github.com/conao3/clojure-grafir) on JVM Clojure and GraalVM `native-image`.

## Purpose

Make DynamoDB access patterns, tenant partition key binding, projection minimization, and batching inspectable as plain Clojure data before a GraphQL operation touches AWS DynamoDB, without requiring AWS Java SDK v2.

- Developers inspect every `GetItem`, `Query`, and `BatchGetItem` request (table, index, key condition, projection expression, filter expression, and attribute maps) in millisecond zero-I/O unit tests and pull-request diffs via `grafir/explain`.
- Single-Table Design patterns (`pk = "U#<sub>"`, `sk begins_with "ITEM#"`) and tenant isolation are enforced at schema compile time and plan time rather than by manual resolver discipline.
- Runtime execution uses only standard JDK `java.net.http.HttpClient` and SigV4 signing with zero reflection warnings, targeting both JVM Clojure and GraalVM `native-image` (`provided.al2023` `arm64` AWS Lambda).

## Principles

Regardless of how the implementation evolves, preserve these four invariants.

### No Unintended Scans and Fail-Closed Key Binding

- Every DynamoDB read operation resolves to an explicit `GetItem`, `Query`, or `BatchGetItem` with a bound partition key; `Scan` is rejected at compile time and plan time.
- Any partition key or sort key template referencing a missing (`nil` or blank) `:ctx/*` or `:arg/*` operand fails closed before network I/O rather than emitting a partial prefix such as `"U#"`.
- Unmapped GraphQL arguments on DynamoDB-backed fields are rejected at schema compile time.

### Minimal Projections and Mask Non-Interference

- `ProjectionExpression` includes only requested fields, authorization `:requires` attributes, and child-relation parent keys, with deterministic expression attribute name aliasing so DynamoDB reserved words never collide.
- Statically denied `:on-deny :mask` attributes are omitted from `ProjectionExpression` before I/O; dynamically masked attributes are never allowed in filter, key condition, or cursor predicates unless statically authorized for the request context.

### Bounded Batching and Honest DynamoDB Semantics

- Parent-to-child point lookups deduplicate keys and batch into `BatchGetItem` chunks of at most 100 keys with bounded `UnprocessedKeys` retry under the remaining request deadline.
- Pagination exposes `ExclusiveStartKey` opaque cursors and explicit page-scan limits when `FilterExpression` is active, never hiding unbounded DynamoDB read consumption.

### Zero AWS SDK Dependency and Native-Image Hygiene

- No AWS Java SDK v2 or Netty runtime dependencies; DynamoDB JSON 1.0 requests and AWS Lambda Custom Runtime (`provided.al2023`) loops use standard JDK HTTP and crypto APIs with zero reflection warnings.
- Core access-pattern, key-template fail-closed, projection non-interference, and 100-key chunking invariants are proved in Lean 4 (`lean/`), mutation-audited with `leanassay` (`audit/`), and compiled to Clojure via `leanfran`.

## Document and Implementation Roles

- This Charter defines immutable purpose and invariants, and [REQUIREMENTS.md](REQUIREMENTS.md) defines ideal user-facing requirements. Both describe only the ideal state and contain no milestones or work plans.
- Internal module layout and data structures are documented in [docs/architecture.md](docs/architecture.md) and code.
