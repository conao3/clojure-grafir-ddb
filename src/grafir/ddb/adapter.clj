(ns grafir.ddb.adapter
  "Implementation of the `grafir.adapter` protocols for DynamoDB (`:ddb`):
  `DataSourceAdapter`, `PlanningAdapter`, `FieldValueAdapter`, and
  `OperationAdapter`.

  Planning is delegated to `grafir.ddb.plan` (pure, zero I/O). Execution sends
  the planned requests through `grafir.ddb.client`, decodes items into rows
  keyed by both attribute and GraphQL field keywords, enforces residual
  `:ddb/row-authz` predicates on every returned row, and shapes connections.
  Child queries run on at most `:child-query-concurrency` virtual threads."
  (:require
    [grafir.adapter :as adapter]
    [grafir.auth :as auth]
    [grafir.ddb.client :as client]
    [grafir.ddb.codec :as codec]
    [grafir.ddb.plan :as plan]
    [grafir.schema.core :as schema])
  (:import
    (java.util.concurrent.atomic
      AtomicBoolean
      AtomicInteger
      AtomicReference)))


(set! *warn-on-reflection* true)


;; ---------------------------------------------------------------------------
;; Row decoding
;; ---------------------------------------------------------------------------

(defn- sort-set
  [s]
  (if (every? number? s)
    (sort s)
    (sort-by str s)))


(defn- align
  [{:keys [scalar list?]} v]
  (cond
    (nil? v) nil
    (and list? (set? v)) (mapv #(codec/align-scalar scalar %) (sort-set v))
    (and list? (sequential? v)) (mapv #(codec/align-scalar scalar %) v)
    :else (codec/align-scalar scalar v)))


(defn decode-row
  "Decode a raw DynamoDB item into a row with the `:ddb/decode` metadata of a
  step: attribute keywords, selected `:ddb/json?` payload fields, field
  aliases (`:ddb/attr`), and GraphQL scalar alignment."
  [raw {:keys [json-attr json-fields aliases scalars]}]
  (when (some? raw)
    (let [row (codec/decode-item raw)
          row (if json-attr
                (let [payload (codec/parse-json-object (get row (keyword json-attr)))]
                  (merge (select-keys payload json-fields) row))
                row)
          row (reduce (fn [r [f a]]
                        (let [ak (keyword a)]
                          (if (contains? r ak) (assoc r f (get r ak)) r)))
                      row
                      aliases)]
      (reduce (fn [r [f spec]]
                (if (contains? r f) (update r f #(align spec %)) r))
              row
              scalars))))


(defn- authorized?
  [step ctx row]
  (let [rule (:ddb/row-authz step)]
    (or (nil? rule) (auth/eval-record rule ctx row nil (:step/args step)))))


(defn- finish-row
  "The decoded row, or nil when residual row authorization rejects it."
  [step ctx raw]
  (let [row (decode-row raw (:ddb/decode step))]
    (when (and row (authorized? step ctx row))
      row)))


;; ---------------------------------------------------------------------------
;; Execution
;; ---------------------------------------------------------------------------

(defn- hook
  [exec-ctx opts]
  (or (:ddb/on-request exec-ctx) (:on-request opts)))


(defn- capacity-hook
  [exec-ctx opts]
  (or (:ddb/on-consumed-capacity exec-ctx) (:on-consumed-capacity opts)))


(defn- call!
  [exec-ctx opts c operation request deadline]
  (when-let [f (hook exec-ctx opts)]
    (f operation request))
  (client/invoke! c operation request {:deadline-ns deadline
                                       :on-consumed-capacity (capacity-hook exec-ctx opts)}))


(defn- run-query
  "Read `Query` pages until `want` rows are collected, the partition ends, or
  the page cap (`plan/page-cap`) is spent. A nil `max-pages` means
  `plan/default-max-pages`. `accept` maps a raw item to a row,
  or to nil to skip it, so items rejected by residual row authorization are
  made up for from later items and pages within the same cap. Returns
  `{:rows :full? :resume-key}`, where `:resume-key` is the `LastEvaluatedKey`
  to continue from when the cap was reached before `want` rows were found."
  [exec-ctx opts c request want max-pages deadline accept]
  (let [want (long want)
        cap (plan/page-cap request want (long (or max-pages plan/default-max-pages)))]
    (loop [page 0
           rows []
           start-key (get request "ExclusiveStartKey")]
      (let [req (cond-> (dissoc request "ExclusiveStartKey")
                  start-key (assoc "ExclusiveStartKey" start-key))
            resp (call! exec-ctx opts c "Query" req deadline)
            rows (into rows (comp (keep accept) (take (- want (count rows)))) (get resp "Items"))
            lek (not-empty (get resp "LastEvaluatedKey"))]
        (cond
          (>= (count rows) want) {:rows rows :full? true}
          (nil? lek) {:rows rows :full? false}
          (< (inc page) cap) (recur (inc page) rows lek)
          :else {:rows rows :full? false :resume-key lek})))))


(defn- empty-value
  [step]
  (cond
    (:ddb/connection? step) {:edges []
                             :pageInfo {:hasNextPage false
                                        :hasPreviousPage (boolean (get-in step [:ddb/connection :has-previous?]))
                                        :startCursor nil
                                        :endCursor nil}}
    (= :many (:ddb/cardinality step)) []
    :else nil))


(defn- cursor-of
  [opts step raw]
  (codec/encode-cursor (select-keys raw (get-in step [:ddb/decode :cursor-attrs]))
                       (select-keys opts [:cursor-key])))


(defn- execute-connection
  "One connection page. Rows rejected by residual authorization are dropped
  from `edges` but still advance the cursor, so a page may hold fewer edges."
  [exec-ctx opts c step request deadline]
  (let [limit (long (:ddb/limit step))
        {:keys [rows full? resume-key]} (run-query exec-ctx opts c request (inc limit) (:ddb/max-pages step)
                                                   deadline identity)
        kept (if (> (count rows) limit) (subvec rows 0 limit) rows)
        edges (into []
                    (keep (fn [raw]
                            (when-let [row (finish-row step exec-ctx raw)]
                              {:node row :cursor (cursor-of opts step raw)})))
                    kept)]
    {:edges edges
     :pageInfo {:hasNextPage (or full? (some? resume-key))
                :hasPreviousPage (boolean (get-in step [:ddb/connection :has-previous?]))
                :startCursor (:cursor (first edges))
                :endCursor (cond
                             resume-key (codec/encode-cursor resume-key (select-keys opts [:cursor-key]))
                             (seq kept) (cursor-of opts step (peek kept))
                             :else nil)}}))


(defn- execute-query
  [exec-ctx opts c step request deadline]
  (if (:ddb/connection? step)
    (execute-connection exec-ctx opts c step request deadline)
    (let [{:keys [rows]} (run-query exec-ctx opts c request (:ddb/limit step) (:ddb/max-pages step)
                                    deadline #(finish-row step exec-ctx %))]
      (if (= :many (:ddb/cardinality step))
        rows
        (first rows)))))


(defn- key-map
  "The DynamoDB key of `parent-row` for a key template, or nil when a key
  operand is missing (fail closed)."
  [{:keys [pk-attr pk-type pk sk-attr sk-type sk]} parent-row]
  (let [pk-s (plan/eval-bound pk parent-row)
        sk-s (when sk-attr (plan/eval-bound sk parent-row))]
    (when (and pk-s (or (nil? sk-attr) sk-s))
      (cond-> {pk-attr (if (= :N pk-type) {"N" pk-s} {"S" pk-s})}
        sk-attr (assoc sk-attr (if (= :N sk-type) {"N" sk-s} {"S" sk-s}))))))


(defn- parent-values
  [step parent-rows]
  (let [pk-field (:step/batch-parent-key step)]
    (distinct (keep #(get % pk-field) parent-rows))))


(defn- execute-batch-get
  [exec-ctx opts c step parent-rows deadline]
  (let [pk-field (:step/batch-parent-key step)
        tmpl (:ddb/key-template step)
        key-attrs (get-in step [:ddb/decode :key-attrs])
        by-parent (into {}
                        (keep (fn [row]
                                (let [v (get row pk-field)
                                      k (when (some? v) (key-map tmpl row))]
                                  (when k [v k]))))
                        parent-rows)
        request (:ddb/request step)
        f (hook exec-ctx opts)
        items (if (empty? by-parent)
                []
                (client/batch-get-item c (get request "TableName") (vec (vals by-parent))
                                       {:projection-expression (get request "ProjectionExpression")
                                        :expression-attribute-names (get request "ExpressionAttributeNames")
                                        :consistent-read? (get request "ConsistentRead")
                                        :return-consumed-capacity (get request "ReturnConsumedCapacity")
                                        :on-consumed-capacity (capacity-hook exec-ctx opts)
                                        :deadline-ns deadline
                                        :on-request (when f #(f "BatchGetItem" %))}))
        by-key (into {} (map (fn [raw] [(client/key-string (select-keys raw key-attrs)) raw])) items)]
    (into {}
          (map (fn [[v k]]
                 [v (some->> (get by-key (client/key-string k)) (finish-row step exec-ctx))]))
          by-parent)))


(defn- fill-key-placeholders
  [request pk-av sk-avs]
  (update request "ExpressionAttributeValues"
          (fn [values]
            (into (empty values)
                  (map (fn [[alias av]]
                         [alias (if-let [slot (:ddb/parent-key av)]
                                  (if (= :pk slot) pk-av (nth sk-avs (second slot)))
                                  av)]))
                  values))))


(def default-child-query-concurrency
  "Default bound on the parent keys queried at the same time by one step."
  8)


(defn- bounded-mapv
  "`(mapv f xs)` on at most `concurrency` virtual threads with the caller's
  dynamic bindings, in the order of `xs`. The first failure stops the
  remaining work and is rethrown once every worker has ended; interrupting
  the caller interrupts the workers."
  [^long concurrency f xs]
  (let [xs (vec xs)
        n (count xs)
        workers (min concurrency n)]
    (if (<= workers 1)
      (mapv f xs)
      (let [results (object-array n)
            next-index (AtomicInteger. 0)
            failure (AtomicReference.)
            interrupted (AtomicBoolean.)
            work (bound-fn []
                   (loop []
                     (let [i (.getAndIncrement next-index)]
                       (when (and (< i n) (nil? (.get failure)))
                         (aset results i (f (nth xs i)))
                         (recur)))))
            threads (object-array workers)
            interrupt-all! (fn []
                             (doseq [^Thread t threads]
                               (when t (.interrupt t))))
            run (fn []
                  (try
                    (work)
                    (catch Throwable t
                      (when (.compareAndSet failure nil t)
                        (interrupt-all!)))))]
        (dotimes [i workers]
          (aset threads i (.unstarted (Thread/ofVirtual) ^Runnable run)))
        (doseq [^Thread t threads]
          (.start t))
        (doseq [^Thread t threads]
          (loop []
            (when-not (try
                        (.join t)
                        true
                        (catch InterruptedException e
                          (.set interrupted true)
                          (.compareAndSet failure nil (client/ddb-error "Query" nil "Interrupted" (ex-message e) e))
                          (interrupt-all!)
                          false))
              (recur))))
        (when (.get interrupted)
          (.interrupt (Thread/currentThread)))
        (when-let [^Throwable t (.get failure)]
          (throw t))
        (vec results)))))


(defn- execute-child-query
  [exec-ctx opts c step parent-rows deadline]
  (let [pk-field (:step/batch-parent-key step)
        {:keys [pk-type pk sk-type sk]} (:ddb/key-template step)
        parents (vec (parent-values step parent-rows))
        max-parents (long (:ddb/max-parents step))
        _ (when (> (count parents) max-parents)
            (throw (ex-info (str "Child query over " (count parents) " parent keys exceeds :ddb/max-parents "
                                 max-parents)
                            {:grafir/error :ddb-max-parents-exceeded
                             :count (count parents)
                             :ddb/max-parents max-parents})))
        av (fn [t s] (if (= :N t) {"N" s} {"S" s}))
        run-one (fn [v]
                  (let [row {pk-field v}
                        pk-s (plan/eval-bound pk row)
                        sk-ss (mapv #(plan/eval-bound % row) sk)]
                    (if (or (nil? pk-s) (some nil? sk-ss))
                      (empty-value step)
                      (let [request (fill-key-placeholders (:ddb/request step)
                                                           (av pk-type pk-s)
                                                           (mapv #(av sk-type %) sk-ss))]
                        (execute-query exec-ctx opts c step request deadline)))))]
    (zipmap parents
            (bounded-mapv (long (or (:child-query-concurrency opts) default-child-query-concurrency))
                          run-one
                          parents))))


(defn- empty-batch
  [step parent-rows]
  (into {} (map (fn [v] [v (empty-value step)])) (parent-values step parent-rows)))


(defn execute-step
  "Execute a planned `:ddb` step. `exec-ctx` carries the request ctx, the
  adapter context (`:ddb/client`, `:ddb/on-request`, `:ddb/on-consumed-capacity`), and the remaining
  request budget as `:timeout-ms`."
  [opts default-client exec-ctx step parent-rows]
  (if (= :ddb/empty (:step/kind step))
    (if (:step/batch? step)
      (empty-batch step parent-rows)
      (empty-value step))
    (let [c (or (:ddb/client exec-ctx) (:client opts) (force default-client))
          deadline (client/deadline-ns c {:timeout-ms (:timeout-ms exec-ctx)})]
      (case (:step/kind step)
        :ddb/get-item
        (let [resp (call! exec-ctx opts c "GetItem" (:ddb/request step) deadline)]
          (some->> (get resp "Item") (finish-row step exec-ctx)))

        :ddb/query
        (execute-query exec-ctx opts c step (:ddb/request step) deadline)

        :ddb/batch-get
        (execute-batch-get exec-ctx opts c step parent-rows deadline)

        :ddb/child-query
        (execute-child-query exec-ctx opts c step parent-rows deadline)

        (throw (ex-info "Unknown :ddb step kind" {:step/kind (:step/kind step)}))))))


;; ---------------------------------------------------------------------------
;; Field reads
;; ---------------------------------------------------------------------------

(defn read-field
  "`FieldValueAdapter/read-field-value`: read a field by its GraphQL name,
  then by its `:ddb/attr` alias (for raw items returned by resolvers), and
  align the value with the field's GraphQL scalar."
  [{:keys [field-name field-def]} parent-val]
  (when (map? parent-val)
    (let [attr (get-in field-def [:adapter-meta :ddb/attr])
          v (cond
              (contains? parent-val field-name) (get parent-val field-name)
              (and attr (contains? parent-val (keyword attr))) (get parent-val (keyword attr))
              (contains? parent-val (name field-name)) (get parent-val (name field-name))
              (and attr (contains? parent-val attr)) (get parent-val attr)
              :else nil)
          t (:type field-def)
          named (schema/unwrap-type t)]
      (if (contains? #{:String :ID :Int :Float :Boolean} named)
        (align {:scalar named :list? (schema/list-type? t)} v)
        (if (set? v) (vec (sort-set v)) v)))))


;; ---------------------------------------------------------------------------
;; Adapter record
;; ---------------------------------------------------------------------------

(defrecord DdbAdapter
  [opts default-client]

  adapter/PlanningAdapter

  (plan-field-kind
    [_ field-info]
    (plan/plan-field-kind field-info))


  (plan-parent-key
    [_ field-info]
    (plan/plan-parent-key field-info))


  adapter/FieldValueAdapter

  (read-field-value
    [_ field-info parent-val]
    (read-field field-info parent-val))


  adapter/OperationAdapter

  (wrap-operation
    [_ exec-ctx _ thunk]
    (thunk (when-not (:ddb/client exec-ctx)
             {:ddb/client (or (:client opts) (force default-client))})))


  adapter/DataSourceAdapter

  (compile-type
    [_ type-name type-def schema-opts]
    (plan/compile-type-meta type-name type-def schema-opts))


  (compile-field
    [_ type-name field-name field-def schema-opts]
    (plan/compile-field-meta type-name field-name field-def schema-opts))


  (validate-plan-field
    [_ field-ir args auth-meta]
    (plan/validate-plan-field field-ir args auth-meta))


  (plan-step
    [_ step-ctx]
    (plan/plan-step opts step-ctx))


  (execute-step
    [_ exec-ctx step parent-rows]
    (execute-step opts default-client exec-ctx step parent-rows)))


(defn make-adapter
  "Create the DynamoDB adapter.

  Options:
  - `:client`      a client from `grafir.ddb.client/make-client`; when absent,
                   one is made lazily from `:client-opts` and the environment
                   on first execution (never during `grafir/explain`)
  - `:client-opts` options for the lazily made client
  - `:on-request`  optional `(fn [operation request] ...)` called before every
                   DynamoDB request (also settable per request as
                   `:ddb/on-request` in the adapter context)
  - `:on-consumed-capacity` optional `(fn [operation capacity-map] ...)` called
                   for each capacity map returned by DynamoDB (also settable
                   per request as `:ddb/on-consumed-capacity`)
  - `:child-query-concurrency` the most parent keys of one child `Query` step
                   read at the same time (default 8). Above 1, the callbacks
                   above may be called from several threads at once
  - `:cursor-key`  a string or byte array of at least 32 bytes. Connection
                   cursors are then signed with HMAC-SHA256, and a cursor that
                   is unsigned or altered is `BAD_USER_INPUT`

  The client can also be supplied per request as `:ddb/client` in Grafir's
  `:adapter-ctx`."
  ([]
   (make-adapter {}))
  ([opts]
   (let [opts (or opts {})]
     (when (and (some? (:client opts)) (not (client/client? (:client opts))))
       (throw (ex-info ":client must be made by grafir.ddb.client/make-client"
                       {:grafir/error :invalid-ddb-adapter-opts
                        :client (:client opts)})))
     (when (and (some? (:on-request opts)) (not (ifn? (:on-request opts))))
       (throw (ex-info ":on-request must be a function"
                       {:grafir/error :invalid-ddb-adapter-opts
                        :on-request (:on-request opts)})))
     (when (and (some? (:on-consumed-capacity opts)) (not (ifn? (:on-consumed-capacity opts))))
       (throw (ex-info ":on-consumed-capacity must be a function"
                       {:grafir/error :invalid-ddb-adapter-opts
                        :on-consumed-capacity (:on-consumed-capacity opts)})))
     (when-let [n (:child-query-concurrency opts)]
       (when-not (and (int? n) (pos? (long n)))
         (throw (ex-info ":child-query-concurrency must be a positive integer"
                         {:grafir/error :invalid-ddb-adapter-opts
                          :child-query-concurrency n}))))
     (when (some? (:cursor-key opts))
       (codec/cursor-key-bytes (:cursor-key opts)))
     (->DdbAdapter opts (delay (client/make-client (:client-opts opts)))))))
