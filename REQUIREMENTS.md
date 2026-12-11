# Grafir-DDB Requirements

This document defines the ideal functional and quality requirements of `io.github.conao3/grafir-ddb` from the user's perspective. Each requirement carries an unordered 5-character lowercase alphanumeric ID (`REQ-xxxxx`).

## Planning and Access Safety

- **REQ-a8k2m Single-Table key templates and fail-closed binding**: Support declarative `:ddb/pk` and `:ddb/sk` templates combining string prefixes, `:ctx/*` principal/tenant keys, `:arg/*` GraphQL arguments, and parent record keys (including `:prefix`, `:concat`, `:begins-with`, `:between`, `:<`, `:<=`, `:>`, `:>=`). Reject `Scan` and reject any nil `:ctx/*` or `:arg/*` key template operand before emitting a network step.
- **REQ-f3p9w Compile-time validation of arguments and schema metadata**: Reject unmapped GraphQL arguments on `:ddb`-backed fields at schema compile time (requiring explicit `:ddb/args` or key template references), reject missing table/PK definitions, and reject non-DynamoDB-compilable authorization predicates (`:record-fn`) in `:ddb/row-authz`.
- **REQ-d7v4n Pure zero-I/O Plan IR inspection**: Compile every DynamoDB read step (`GetItem`, `Query`, `BatchGetItem`) into a deterministic EDN request map visible in `grafir/explain` without network access or AWS credentials, suitable for millisecond unit tests and pull-request snapshot diffs.

## Projection, Authorization, and Filtering

- **REQ-p5m1x Minimal ProjectionExpression and reserved-word safety**: Emit `ProjectionExpression` containing only selected fields, `:requires` attributes, and child-relation parent keys, aliasing all attribute names through `ExpressionAttributeNames` so DynamoDB reserved words (`name`, `status`, `data`, `user`, `role`, etc.) never cause syntax errors.
- **REQ-q9c6r Authorization, column masking, and inference protection**: Partially evaluate `grafir.auth` predicates against `ctx` and coerced `args` (`[:authenticated]`, `[:role]`, `[:self]`, `[:=]`, `[:in]`, `[:is-null]`, `[:ctx-fn]`, `:and`, `:or`, `:not`). Omit statically denied `:on-deny :mask` fields from `ProjectionExpression`. Compile `:ddb/row-authz` and schema-declared `:ddb/filters` into parameterized `FilterExpression`s. Reject filtering or key conditions over masked fields unless statically authorized for the request context.

## Batching, Pagination, and Codec

- **REQ-b2r8j Bounded BatchGetItem chunking and child queries**: Group sibling child point lookups into deduplicated `BatchGetItem` requests partitioned into chunks of at most 100 keys, retrying `UnprocessedKeys` with bounded backoff under the remaining request deadline. Support child `Query` relations (by parent key or GSI) with bounded per-parent limits.
- **REQ-c4t7k Connection pagination with ExclusiveStartKey cursors**: Support `:ddb/connection? true` returning `edges` (`node`, `cursor`) and `pageInfo` (`hasNextPage`, `endCursor`, `startCursor`) using opaque URL-safe Base64 `ExclusiveStartKey` cursors, enforcing explicit page limits when `FilterExpression` requires multiple DynamoDB query pages, and returning `BAD_USER_INPUT` on malformed cursors.
- **REQ-e6n3y Deterministic AttributeValue codec and JSON payload attributes**: Encode and decode DynamoDB JSON 1.0 `AttributeValue` types (`S`, `N`, `BOOL`, `NULL`, `M`, `L`, `SS`, `NS`, `B`, `BS`) deterministically, align leaf output values with GraphQL scalars (`String`, `ID`, `Int`, `Float`, `Boolean`, custom scalars), and support `:ddb/json-attr` (such as `data` holding an encoded JSON object) transparently for Single-Table `san*` schemas.

## Transport, Lambda, and Verification

- **REQ-s1h5z Zero-SDK HTTP SigV4 client and error safety**: Execute DynamoDB JSON 1.0 calls over JDK `java.net.http.HttpClient` with AWS Signature Version 4 signing (supporting standard `AWS_*` env vars, session tokens, and custom endpoints for local emulators). Propagate remaining request deadlines as HTTP timeouts, and mask raw DynamoDB errors from GraphQL responses while preserving causes and error metadata for `:on-error`.
- **REQ-l8w2v AWS Lambda HTTP/REST adapter and Custom Runtime helper**: Convert API Gateway HTTP API (v2) and REST API (v1) events to and from Ring request/response maps for `grafir.http/ring-handler`, and provide a zero-dependency `provided.al2023` Lambda Custom Runtime (`AWS_LAMBDA_RUNTIME_API`) loop compatible with GraalVM `native-image` and zero reflection warnings.
- **REQ-v4j9u Lean 4 verified access/chunk kernel and documented TCB**: Prove key-template fail-closed safety, Scan rejection, static-deny projection omission, and 100-key `BatchGetItem` chunking soundness/completeness in Lean 4 (`lean/`), audit with `leanassay` (0 holes), compile via `leanfran`, and verify end-to-end against a real HTTP DynamoDB server (`moto_server` or DynamoDB Local) and GraalVM `native-image`.
