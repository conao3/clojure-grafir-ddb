(ns grafir.ddb.core
  "Public API of grafir-ddb.

  Register `(adapter)` under `:ddb` in a Grafir schema's `:adapters`, mark
  DynamoDB-backed types and fields with `:adapter :ddb` and `:ddb/*`
  metadata, and inspect every planned request with `grafir.core/explain`."
  (:require
    [grafir.ddb.adapter :as adapter]
    [grafir.ddb.client :as client]
    [grafir.ddb.codec :as codec]))


(set! *warn-on-reflection* true)


(defn adapter
  "Create the DynamoDB adapter (see `grafir.ddb.adapter/make-adapter`)."
  ([] (adapter/make-adapter))
  ([opts] (adapter/make-adapter opts)))


(defn make-client
  "Create a DynamoDB client (see `grafir.ddb.client/make-client`)."
  ([] (client/make-client))
  ([opts] (client/make-client opts)))


(defn encode-cursor
  "Encode a DynamoDB key map as an opaque URL-safe Base64 cursor."
  [key-map]
  (codec/encode-cursor key-map))


(defn decode-cursor
  "Decode an opaque cursor, throwing a public `BAD_USER_INPUT` error when it
  is malformed."
  [cursor]
  (codec/decode-cursor cursor))


(defn encode-item
  "Encode a Clojure map as a DynamoDB item."
  [m]
  (codec/encode-item m))


(defn decode-item
  "Decode a DynamoDB item, optionally merging the JSON object of
  `{:json-attr attr}` into it."
  ([item] (codec/decode-item item))
  ([item opts] (codec/decode-item item opts)))
