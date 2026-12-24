(ns grafir.ddb.kernel
  "Bridge between idiomatic Clojure data and the verified access kernel
  (`grafir.ddb.generated.grafir-ddb.access`, compiled from the Lean module
  `GrafirDdb.Access`).

  Each function validates and lowers its input into the shapes of the Lean
  functions, calls the generated code, and lifts the result back into plain
  Clojure data. The decisions themselves (fail-closed key templates, including
  which operand values count as missing, `Scan`
  rejection, projection non-interference, and 100-key `BatchGetItem` chunking)
  are made by the generated code only."
  (:require
    [grafir.ddb.generated.grafir-ddb.access :as access]))


(set! *warn-on-reflection* true)


(def max-batch-get-keys
  "The largest number of keys of one `BatchGetItem` request."
  (long (access/max-batch-get-keys)))


;; Key templates

(defn- collection?
  [v]
  (or (coll? v)
      (instance? java.util.Collection v)
      (instance? java.util.Map v)
      (.isArray (class v))))


(defn- operand-string
  "The key text of a non-nil dynamic operand. Keywords contribute their name
  (with namespace), other scalars their `str`. A collection (map, vector,
  set, sequence, or array) has no key text and is rejected."
  ^String [v]
  (cond
    (string? v) v
    (keyword? v) (subs (str v) 1)
    (collection? v) (throw (ex-info "Key template operand must be a scalar, not a collection"
                                    {:grafir/error :invalid-ddb-key-operand
                                     :operand-type (.getName (class v))}))
    :else (str v)))


(defn- lower-key-part
  [part]
  (cond
    (string? part) {:tag :lit :s part}
    (and (map? part) (contains? part :value)) {:tag :dyn
                                               :val (some-> (:value part) operand-string)}
    :else (throw (ex-info "Key template part must be a string literal or {:value v}"
                          {:part part}))))


(defn operand-missing?
  "Whether the dynamic operand value `v` is missing: `nil`, or a value whose
  key text is empty or whitespace only. Collections are rejected."
  [v]
  (boolean (access/key-part-is-missing (lower-key-part {:value v}))))


(defn eval-template
  "Evaluate a key template fail-closed.

  `parts` is a sequence whose elements are string literals or dynamic operands
  `{:value v}`. Returns the concatenated key string, or `nil` when the template
  is empty, any operand is missing (`nil`, empty, or whitespace only), or the
  key would be empty. Templates such as `[\"U#\" {:value nil}]` and
  `[\"U#\" {:value \"  \"}]` therefore yield `nil`, never `\"U#\"`. A
  collection operand throws `:invalid-ddb-key-operand`."
  [parts]
  (access/eval-template (mapv lower-key-part parts)))


;; Access patterns

(def ^:private ops
  #{:get-item :query :batch-get :scan})


(defn validate-access
  "Decide whether a DynamoDB read operation may run.

  Takes `{:op op :composite-key? b :pk-bound? b :sk-bound? b :batch-size n}`
  where `op` is one of `:get-item`, `:query`, `:batch-get`, or `:scan`. Missing
  booleans count as `false` and a missing `:batch-size` as 0. Returns one of
  `:allow`, `:reject-scan`, `:reject-missing-pk`, `:reject-missing-sk`, or
  `:reject-empty-batch`. `:scan` is always rejected."
  [{:keys [op composite-key? pk-bound? sk-bound? batch-size]}]
  (when-not (contains? ops op)
    (throw (ex-info "Unknown DynamoDB operation" {:op op :ops ops})))
  (let [batch-size (or batch-size 0)]
    (when-not (and (integer? batch-size) (not (neg? (long batch-size))))
      (throw (ex-info "Batch size must be a non-negative integer" {:batch-size batch-size})))
    (access/validate-access op
                            (boolean composite-key?)
                            (boolean pk-bound?)
                            (boolean sk-bound?)
                            batch-size)))


(defn allowed?
  "Whether `validate-access` allows the operation."
  [request]
  (= :allow (validate-access request)))


;; Projections

(def ^:private attr-kinds
  #{:allowed :static-deny :helper})


(defn- lower-attr-req
  [{attr-name :name kind :kind :or {kind :allowed} :as req}]
  (when-not (contains? attr-kinds kind)
    (throw (ex-info "Unknown attribute kind" {:attr req :kinds attr-kinds})))
  {:name (cond
           (string? attr-name) attr-name
           (keyword? attr-name) (subs (str attr-name) 1)
           (nil? attr-name) ""
           :else (throw (ex-info "Attribute name must be a string or keyword" {:attr req})))
   :kind kind})


(defn build-projection
  "The attribute names of a `ProjectionExpression`.

  `reqs` is a sequence of `{:name n :kind k}` where `k` is `:allowed`
  (default), `:helper` (authorization `:requires` attributes and parent keys),
  or `:static-deny` (statically masked). Returns a vector of the non-empty names
  that are not statically denied, without duplicates, in first-seen order.
  Statically denied entries never change the result."
  [reqs]
  (access/build-projection (mapv lower-attr-req reqs)))


;; BatchGetItem chunking

(defn- lower-keys
  [ks]
  (mapv (fn [k]
          (if (string? k)
            k
            (throw (ex-info "Batch key must be a string" {:key k}))))
        ks))


(defn dedup-keys
  "The keys without duplicates, in first-seen order."
  [ks]
  (access/dedup-keys (lower-keys ks)))


(defn chunk-keys
  "Deduplicate `ks` and partition them, in order, into vectors of at least one
  and at most `max-chunk` keys (`max-chunk` 0 counts as 1). Every chunk but the
  last one is full."
  [max-chunk ks]
  (when-not (and (integer? max-chunk) (not (neg? (long max-chunk))))
    (throw (ex-info "Chunk size must be a non-negative integer" {:max-chunk max-chunk})))
  (access/chunk-keys max-chunk (lower-keys ks)))


(defn chunk-batch-keys
  "Deduplicate `ks` and partition them, in order, into `BatchGetItem` chunks
  of 1 to 100 keys. Returns `[]` for no keys."
  [ks]
  (access/chunk-batch-keys (lower-keys ks)))
