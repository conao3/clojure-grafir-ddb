(ns grafir.ddb.plan
  "Offline, deterministic, zero-I/O DynamoDB planner.

  Schema metadata (`:ddb/*` keys on fields and types) is validated at schema
  compile time (`compile-field-meta`, `compile-type-meta`). At plan time
  `plan-step` turns one GraphQL field selection into a plain EDN step holding
  the exact DynamoDB JSON request (`GetItem`, `Query`, or the per-chunk shape
  of `BatchGetItem`) without touching the network.

  Every safety decision goes through the verified kernel
  (`grafir.ddb.kernel`): key templates are evaluated fail-closed
  (`eval-template`), access patterns are checked (`validate-access`, which
  always rejects `Scan`), and `ProjectionExpression` attribute lists are built
  by `build-projection`, which omits statically denied masked fields."
  (:require
    [clojure.string :as str]
    [grafir.auth :as auth]
    [grafir.ddb.codec :as codec]
    [grafir.ddb.kernel :as kernel]
    [grafir.schema.core :as schema]))


(set! *warn-on-reflection* true)


(def reserved-args
  "GraphQL arguments interpreted by the planner itself. GraphQL names cannot
  contain `-`, so `:sortDir` and `:scanForward` are the spellings usable in a
  schema; `:sort-dir` and `:scan-forward` are accepted for Clojure callers."
  #{:filter :cursor :after :limit :first :scan-forward :sort-dir :scanForward :sortDir})


(def default-max-pages
  "Default bound on DynamoDB `Query` pages read for one filtered field."
  5)


(def default-max-parents
  "Default bound on the distinct parent keys (one `Query` series each) of one
  child query step."
  1000)


(def default-max-in-values
  "Default maximum number of values of an `:in` filter."
  100)


(def ^:private dynamo-in-max
  "DynamoDB's limit on `IN` operands per comparison."
  100)


(def filter-ops
  "Supported `:ddb/filters` and `:ddb/args` operators."
  #{:= :!= :< :<= :> :>= :begins-with :contains :in :is-null :exists})


(def ^:private filter-op-aliases
  {:eq := :ne :!= :neq :!= :lt :< :lte :<= :gt :> :gte :>=
   :beginsWith :begins-with :begins_with :begins-with
   :isNull :is-null :is_null :is-null})


(def ^:private sk-condition-ops
  #{:= :begins-with :between :< :<= :> :>=})


(def ^:private access-keys
  #{:ddb/table :ddb/op :ddb/pk :ddb/sk :ddb/pk-attr :ddb/sk-attr :ddb/index :ddb/pk-type
    :ddb/sk-type :ddb/args :ddb/filters :ddb/row-authz :ddb/connection? :ddb/max-pages
    :ddb/scan-forward :ddb/max-in-values :ddb/table-key-attrs :ddb/consistent-read?
    :ddb/page-size :ddb/return-consumed-capacity :ddb/max-parents})


(defn- schema-error
  "A schema configuration error (never public)."
  [msg data]
  (ex-info msg (assoc data :grafir/error (or (:grafir/error data) :invalid-ddb-schema))))


(defn- public-input-error
  [msg data]
  (ex-info msg (merge {:grafir/public? true
                       :extensions {:code "BAD_USER_INPUT"}}
                      data)))


(defn- attr-string
  "The DynamoDB attribute name of a keyword or string."
  ^String [x]
  (cond
    (keyword? x) (subs (str x) 1)
    (string? x) x
    :else nil))


(defn- valid-attr!
  [x where]
  (let [s (attr-string x)]
    (when (or (nil? s) (str/blank? s))
      (throw (schema-error (str "Invalid DynamoDB attribute name " (pr-str x) " in " where)
                           {:value x})))
    s))


;; ---------------------------------------------------------------------------
;; Key templates
;; ---------------------------------------------------------------------------

(defn- operand-part
  [x]
  (when (keyword? x)
    (case (namespace x)
      "ctx" {:ctx x}
      "arg" {:arg (keyword (name x))}
      "parent" {:parent (keyword (name x))}
      nil)))


(defn parse-template
  "Parse a key template into a vector of parts: `{:lit s}`, `{:ctx :ctx/k}`,
  `{:arg :k}`, or `{:parent :k}`.

  Accepted forms: a non-empty string, a number, an operand keyword
  (`:ctx/sub`, `:arg/id`, `:parent/author_id`), or
  `[:prefix part ...]` / `[:concat part ...]` over those forms."
  [t where]
  (cond
    (and (string? t) (not= "" t)) [{:lit t}]
    (number? t) [{:lit (str t)}]
    (operand-part t) [(operand-part t)]
    (and (vector? t) (contains? #{:prefix :concat} (first t)) (seq (rest t)))
    (into [] (mapcat #(parse-template % where)) (rest t))
    :else (throw (schema-error (str "Invalid DynamoDB key template " (pr-str t) " in " where)
                               {:grafir/error :invalid-ddb-key-template
                                :template t}))))


(defn parse-sk
  "Parse a sort key spec into `{:op op :templates [parts ...]}` where `op` is
  `:=` (exact), `:begins-with`, `:between`, `:<`, `:<=`, `:>`, or `:>=`."
  [sk where]
  (if (and (vector? sk) (contains? sk-condition-ops (first sk)))
    (let [[op & operands] sk
          arity (if (= :between op) 2 1)]
      (when-not (= arity (count operands))
        (throw (schema-error (str "Sort key condition " (pr-str sk) " in " where
                                  " takes " arity " operand(s)")
                             {:grafir/error :invalid-ddb-key-template
                              :template sk})))
      {:op op :templates (mapv #(parse-template % where) operands)})
    {:op := :templates [(parse-template sk where)]}))


(defn- template-refs
  [parts k]
  (into #{} (keep k) parts))


(defn- sk-parts
  [sk]
  (mapcat identity (:templates sk)))


(defn- read-ctx
  [ctx k]
  (if (contains? ctx k)
    (get ctx k)
    (get ctx (keyword (name k)))))


(defn- read-arg
  [args k]
  (if (contains? args k)
    (get args k)
    (get args (name k))))


(defn bind-template
  "Bind the `:ctx/*` and `:arg/*` operands of `parts` for the kernel, keeping
  `{:parent k}` operands for execution time."
  [parts ctx args]
  (mapv (fn [p]
          (cond
            (contains? p :lit) (:lit p)
            (contains? p :ctx) {:value (read-ctx ctx (:ctx p))}
            (contains? p :arg) {:value (read-arg args (:arg p))}
            :else p))
        parts))


(defn- missing-operands
  "The `:ctx/*` and `:arg/*` operand names of `parts` whose value the kernel
  counts as missing (`nil`, empty, or whitespace only). Names only, never
  values."
  [parts ctx args]
  (into (sorted-set)
        (keep (fn [p]
                (cond
                  (contains? p :ctx) (when (kernel/operand-missing? (read-ctx ctx (:ctx p)))
                                       (:ctx p))
                  (contains? p :arg) (when (kernel/operand-missing? (read-arg args (:arg p)))
                                       (keyword "arg" (name (:arg p))))
                  :else nil)))
        parts))


(defn- parent-operand?
  [bound]
  (boolean (some #(and (map? %) (contains? % :parent)) bound)))


(defn eval-bound
  "Evaluate a bound template fail-closed with the verified kernel, filling
  `{:parent k}` operands from `parent-row`. Returns the key string or nil."
  ([bound]
   (eval-bound bound nil))
  ([bound parent-row]
   (kernel/eval-template
     (mapv (fn [p]
             (if (and (map? p) (contains? p :parent))
               {:value (get parent-row (:parent p))}
               p))
           bound))))


(defn- key-av
  "The `AttributeValue` of a key string of type `:S` or `:N`."
  [key-type ^String s]
  (case key-type
    :N (try
         {"N" (codec/canonical-number-string s)}
         (catch Exception _
           (throw (public-input-error (str "Key value " (pr-str s) " is not a valid DynamoDB number")
                                      {:grafir/error :invalid-key-value}))))
    {"S" s}))


;; ---------------------------------------------------------------------------
;; Schema compile time
;; ---------------------------------------------------------------------------

(defn- normalize-op
  [op]
  (get filter-op-aliases op op))


(defn- normalize-filters
  [filters where]
  (when-not (map? filters)
    (throw (schema-error (str ":ddb/filters must be a map in " where) {:filters filters})))
  (into (sorted-map)
        (map (fn [[fk spec]]
               (let [{:keys [attr ops]} (cond
                                          (map? spec) {:attr (or (:attr spec) fk)
                                                       :ops (or (:ops spec) (some-> (:op spec) vector) filter-ops)}
                                          (set? spec) {:attr fk :ops spec}
                                          (keyword? spec) (if (contains? filter-ops (normalize-op spec))
                                                            {:attr fk :ops [spec]}
                                                            {:attr spec :ops filter-ops})
                                          (true? spec) {:attr fk :ops filter-ops}
                                          :else (throw (schema-error (str "Invalid :ddb/filters entry for "
                                                                          (pr-str fk) " in " where)
                                                                     {:filter fk})))
                     ops (into (sorted-set) (map normalize-op) ops)]
                 (when-let [bad (seq (remove filter-ops ops))]
                   (throw (schema-error (str "Unsupported :ddb/filters operator(s) " (pr-str bad)
                                             " for " (pr-str fk) " in " where)
                                        {:grafir/error :invalid-ddb-filter-op
                                         :filter fk})))
                 [fk {:attr (valid-attr! attr where) :ops ops}])))
        filters))


(defn- normalize-ddb-args
  [ddb-args where]
  (when-not (map? ddb-args)
    (throw (schema-error (str ":ddb/args must be a map in " where) {:args ddb-args})))
  (into (sorted-map)
        (map (fn [[ak spec]]
               [ak (cond
                     (= :key spec) {:kind :key}
                     (keyword? spec) (let [op (normalize-op spec)]
                                       (if (contains? filter-ops op)
                                         {:kind :filter :attr (attr-string ak) :op op}
                                         {:kind :filter :attr (valid-attr! spec where) :op :=}))
                     (map? spec) (let [op (normalize-op (or (:op spec) :=))]
                                   (when-not (contains? filter-ops op)
                                     (throw (schema-error (str "Unsupported :ddb/args operator " (pr-str op)
                                                               " for " (pr-str ak) " in " where)
                                                          {:grafir/error :invalid-ddb-filter-op})))
                                   {:kind :filter :attr (valid-attr! (or (:attr spec) ak) where) :op op})
                     :else (throw (schema-error (str "Invalid :ddb/args entry for " (pr-str ak) " in " where)
                                                {:arg ak})))]))
        ddb-args))


(defn- rule-ops
  "Every operator keyword used in a resolved authorization rule."
  [rule]
  (cond
    (vector? rule) (let [[op & args] rule]
                     (into #{op} (when (contains? #{:and :or :not} op) (mapcat rule-ops args))))
    :else #{}))


(defn validate-row-authz!
  "Validate a `:ddb/row-authz` rule: it must be a valid `grafir.auth` rule
  that compiles into a DynamoDB `FilterExpression`, so `:record-fn` (an
  opaque Clojure function over the record) is rejected."
  [rule policies where]
  (auth/validate-rule rule policies)
  (when (contains? (rule-ops (auth/resolve-rule rule policies)) :record-fn)
    (throw (schema-error (str ":ddb/row-authz in " where " uses [:record-fn], which cannot compile "
                              "into a DynamoDB FilterExpression")
                         {:grafir/error :non-ddb-auth-predicate
                          :rule rule})))
  rule)


(defn- rule-arg-refs
  "The GraphQL arguments (`:arg/k` or `[:arg :k]`) read by a resolved rule."
  [rule]
  (cond
    (and (keyword? rule) (= "arg" (namespace rule))) #{(keyword (name rule))}
    (and (vector? rule) (= 2 (count rule)) (= :arg (first rule)) (keyword? (second rule))) #{(second rule)}
    (vector? rule) (into #{} (mapcat rule-arg-refs) (rest rule))
    :else #{}))


(defn- positive-int!
  [v k where]
  (when-not (and (int? v) (pos? (long v)))
    (throw (schema-error (str k " in " where " must be a positive integer") {k v})))
  v)


(defn- resolve-op
  "The DynamoDB operation of an access field, or a schema error."
  [{:keys [explicit list? connection? child? index sk where]}]
  (let [exact-sk? (or (nil? sk) (= := (:op sk)))
        point? (and (not list?) (not connection?) (nil? index) exact-sk?)]
    (case explicit
      nil (cond
            (or list? connection?) :query
            (not point?) :query
            child? :batch-get
            :else :get-item)
      :query :query
      (:get-item :batch-get)
      (do
        (when-not point?
          (throw (schema-error (str (pr-str explicit) " in " where " needs a to-one field over table "
                                    "keys with an exact sort key (no index, list, or connection)")
                               {:grafir/error :invalid-ddb-op :op explicit})))
        (cond
          child? :batch-get
          (= :batch-get explicit) (throw (schema-error (str ":batch-get in " where " needs a :parent/* key reference")
                                                       {:grafir/error :invalid-ddb-op :op explicit}))
          :else :get-item))
      (throw (schema-error (str "Unknown :ddb/op " (pr-str explicit) " in " where)
                           {:grafir/error :invalid-ddb-op :op explicit})))))


(defn- access-field?
  [field-def]
  (boolean (some #(contains? field-def %) access-keys)))


(defn- resolver-field?
  [field-def]
  (or (some? (:resolve field-def)) (some? (:batch-resolve field-def))))


(defn- reject-unmapped-args!
  [field-args mapped where type-name field-name]
  (doseq [ak (sort-by name (keys field-args))]
    (when-not (contains? mapped ak)
      (throw (schema-error (str "Argument " (name ak) " on :ddb field " where
                                " is neither interpreted by the planner nor mapped by :ddb/pk, "
                                ":ddb/sk, or :ddb/args")
                           {:grafir/error :unmapped-ddb-arg
                            :type type-name
                            :field field-name
                            :arg ak})))))


(defn connection-node-type-def
  "The node type of a Relay-style connection type (`edges { node }`), or nil.
  Works on both raw and compiled type definitions."
  [conn-type-def all-types]
  (let [edges (get-in conn-type-def [:fields :edges])
        edge-def (when edges (get all-types (schema/unwrap-type (:type edges))))
        node (get-in edge-def [:fields :node])]
    (when node
      (get all-types (schema/unwrap-type (:type node))))))


(defn- raw-object-type
  "The raw definition of object type `k`, or nil."
  [all-types k]
  (let [t (get all-types k)]
    (when (contains? #{nil :object} (:kind t)) t)))


(defn- readable-names
  "The attribute names (strings) that a decoded row of an object type can
  carry: its attribute fields and their `:ddb/attr` aliases, `:ddb/attrs`, and
  the table key attributes. Resolver and access fields are not attributes."
  [type-def]
  (into (into #{} (keep attr-string)
              (concat [(or (:ddb/pk-attr type-def) "pk") (or (:ddb/sk-attr type-def) "sk")]
                      (:ddb/table-key-attrs type-def)
                      (:ddb/attrs type-def)))
        (mapcat (fn [[fk fdef]]
                  (when-not (or (access-field? fdef)
                                (true? (get-in fdef [:adapter-meta :ddb/access?]))
                                (resolver-field? fdef))
                    (let [attr (or (:ddb/attr fdef) (get-in fdef [:adapter-meta :ddb/attr]))]
                      [(attr-string fk) (or (attr-string attr) (attr-string fk))]))))
        (:fields type-def)))


(defn- undeclared
  "The sorted record fields of `ks` that `type-def` does not declare."
  [type-def ks]
  (let [readable (readable-names type-def)]
    (vec (sort-by str (remove #(contains? readable (attr-string %)) ks)))))


(defn- validate-target!
  "Compile-time checks of an access field against the raw definitions of its
  target, node, and parent types. Types unknown to `all-types` are left to
  Grafir's own reference check."
  [all-types type-name field-def {:keys [where connection? parents row-fields]}]
  (when all-types
    (let [target-name (schema/unwrap-type (:type field-def))
          target (get all-types target-name)
          node (if connection?
                 (connection-node-type-def target all-types)
                 target)
          node-name (if (and connection? node)
                      (let [edge (get all-types (schema/unwrap-type (get-in target [:fields :edges :type])))]
                        (schema/unwrap-type (get-in edge [:fields :node :type])))
                      target-name)
          node-def (raw-object-type all-types node-name)]
      (when target
        (when (and connection? (nil? node))
          (throw (schema-error (str ":ddb/connection? field " where " must return a type with edges { node }")
                               {:grafir/error :invalid-connection-type
                                :type target-name})))
        (when-not (or (contains? field-def :ddb/table) (contains? node-def :ddb/table))
          (throw (schema-error (str ":ddb field " where " has no :ddb/table (on the field or its type "
                                    (name node-name) ")")
                               {:grafir/error :missing-ddb-table
                                :type node-name})))
        (when node-def
          (when-let [missing (seq (undeclared node-def row-fields))]
            (throw (schema-error (str ":ddb/row-authz on " where " reads " (pr-str (vec missing))
                                      ", declared neither in :fields nor in :ddb/attrs of " (name node-name))
                                 {:grafir/error :undeclared-ddb-attr
                                  :type node-name
                                  :attrs (vec missing)})))))
      (when-let [missing (seq (undeclared (get all-types type-name) parents))]
        (throw (schema-error (str ":ddb field " where " references " (pr-str (mapv #(keyword "parent" (name %)) missing))
                                  ", declared neither in :fields nor in :ddb/attrs of " (name type-name))
                             {:grafir/error :unknown-ddb-parent-key
                              :type type-name
                              :attrs (vec missing)}))))))


(defn- compile-access-meta
  [type-name field-name field-def {:keys [policies all-types]}]
  (let [where (str (name type-name) "." (name field-name))
        explicit-op (:ddb/op field-def)
        _ (when (= :scan explicit-op)
            (let [decision (kernel/validate-access {:op :scan})]
              (throw (schema-error (str "Scan is rejected on " where ": declare :get-item, :query, or :batch-get")
                                   {:grafir/error :ddb-scan-rejected
                                    :decision decision}))))
        _ (when (resolver-field? field-def)
            (throw (schema-error (str ":ddb access metadata on resolver field " where)
                                 {:grafir/error :invalid-ddb-op})))
        _ (when-not (contains? field-def :ddb/pk)
            (throw (schema-error (str ":ddb field " where " requires a :ddb/pk key template")
                                 {:grafir/error :missing-ddb-pk})))
        pk (parse-template (:ddb/pk field-def) where)
        sk (when (contains? field-def :ddb/sk) (parse-sk (:ddb/sk field-def) where))
        parents (into (template-refs pk :parent) (template-refs (sk-parts sk) :parent))
        _ (when (> (count parents) 1)
            (throw (schema-error (str ":ddb field " where " references more than one parent field "
                                      (pr-str (sort parents)) ": Grafir batches a child step by one parent key")
                                 {:grafir/error :multiple-ddb-parent-keys
                                  :parents parents})))
        field-type (:type field-def)
        list? (schema/list-type? field-type)
        connection? (:ddb/connection? field-def)
        _ (when (and (some? connection?) (not (boolean? connection?)))
            (throw (schema-error (str ":ddb/connection? on " where " must be a boolean")
                                 {:grafir/error :invalid-connection-type
                                  :ddb/connection? connection?})))
        _ (when (and connection? list?)
            (throw (schema-error (str ":ddb/connection? field " where " must return a connection object, not a list")
                                 {:grafir/error :invalid-connection-type})))
        _ (when (and connection? (seq parents))
            (throw (schema-error (str ":ddb/connection? on child relation " where " is not supported")
                                 {:grafir/error :invalid-connection-type})))
        index (some-> (:ddb/index field-def) (valid-attr! where))
        _ (when (and index (not (contains? field-def :ddb/pk-attr)))
            (throw (schema-error (str ":ddb/index on " where " requires :ddb/pk-attr (the index partition key)")
                                 {:grafir/error :invalid-ddb-index})))
        op (resolve-op {:explicit explicit-op :list? list? :connection? (true? connection?)
                        :child? (boolean (seq parents)) :index index :sk sk :where where})
        decision (kernel/validate-access {:op op
                                          :composite-key? (some? sk)
                                          :pk-bound? true
                                          :sk-bound? (= := (:op sk))
                                          :batch-size 1})
        _ (when-not (= :allow decision)
            (throw (schema-error (str "Access pattern of " where " is rejected: " (name decision))
                                 {:grafir/error :invalid-ddb-access :decision decision})))
        filters (some-> (:ddb/filters field-def) (normalize-filters where))
        ddb-args (some-> (:ddb/args field-def) (normalize-ddb-args where))
        field-args (or (:args field-def) {})
        template-args (into (template-refs pk :arg) (template-refs (sk-parts sk) :arg))
        _ (doseq [ak (sort-by name (concat template-args (keys ddb-args)))]
            (when-not (contains? field-args ak)
              (throw (schema-error (str ":ddb field " where " references undeclared argument " (name ak))
                                   {:grafir/error :unknown-ddb-arg :arg ak}))))
        _ (doseq [[ak spec] ddb-args]
            (when (and (= :key (:kind spec)) (not (contains? template-args ak)))
              (throw (schema-error (str ":ddb/args marks " (name ak) " on " where
                                        " as a key argument, but no key template uses :arg/" (name ak))
                                   {:grafir/error :unmapped-ddb-arg :arg ak}))))
        _ (when (and (seq (filter #(= :filter (:kind %)) (vals ddb-args))) (not= :query op))
            (throw (schema-error (str "Filter arguments on " where " need a :query field")
                                 {:grafir/error :invalid-ddb-filter
                                  :op op
                                  :args (vec (keep (fn [[ak spec]] (when (= :filter (:kind spec)) ak)) ddb-args))})))
        _ (when (and filters (not= :query op))
            (throw (schema-error (str ":ddb/filters on " where " need a :query field")
                                 {:grafir/error :invalid-ddb-filter
                                  :op op
                                  :filters (vec (keys filters))})))
        row-authz (:ddb/row-authz field-def)
        _ (when (some? row-authz) (validate-row-authz! row-authz policies where))
        authz-args (rule-arg-refs (when (some? row-authz) (auth/resolve-rule row-authz policies)))
        _ (doseq [ak (sort-by name authz-args)]
            (when-not (contains? field-args ak)
              (throw (schema-error (str ":ddb/row-authz on " where " references undeclared argument " (name ak))
                                   {:grafir/error :unknown-ddb-arg :arg ak}))))
        _ (doseq [ak (sort-by name (distinct (concat template-args (keys ddb-args) authz-args)))]
            (when (contains? reserved-args ak)
              (throw (schema-error (str "Reserved planner argument " (name ak) " on " where
                                        " cannot be mapped by :ddb/pk, :ddb/sk, :ddb/args, or :ddb/row-authz")
                                   {:grafir/error :reserved-ddb-arg
                                    :type type-name
                                    :field field-name
                                    :arg ak}))))
        applicable (cond-> (into (into template-args authz-args) (keys ddb-args))
                     filters (conj :filter)
                     connection? (conj :cursor :after)
                     (or list? connection?) (conj :limit :first)
                     (= :query op) (conj :scan-forward :sort-dir :scanForward :sortDir))
        _ (reject-unmapped-args! field-args applicable where type-name field-name)
        max-pages (if (contains? field-def :ddb/max-pages)
                    (positive-int! (:ddb/max-pages field-def) :ddb/max-pages where)
                    default-max-pages)
        max-in (if (contains? field-def :ddb/max-in-values)
                 (positive-int! (:ddb/max-in-values field-def) :ddb/max-in-values where)
                 default-max-in-values)
        page-size (when (contains? field-def :ddb/page-size)
                    (positive-int! (:ddb/page-size field-def) :ddb/page-size where))
        capacity-mode (:ddb/return-consumed-capacity field-def)
        _ (when (and (some? capacity-mode) (not (contains? #{:none :total :indexes} capacity-mode)))
            (throw (schema-error (str ":ddb/return-consumed-capacity on " where " must be :none, :total, or :indexes")
                                 {:grafir/error :invalid-ddb-capacity-mode
                                  :ddb/return-consumed-capacity capacity-mode})))
        scan-forward (:ddb/scan-forward field-def)
        _ (when (and (some? scan-forward) (not (boolean? scan-forward)))
            (throw (schema-error (str ":ddb/scan-forward on " where " must be a boolean")
                                 {:grafir/error :invalid-ddb-scan-forward
                                  :ddb/scan-forward scan-forward})))
        max-parents (when (contains? field-def :ddb/max-parents)
                      (positive-int! (:ddb/max-parents field-def) :ddb/max-parents where))
        _ (when (and max-parents (not (and (seq parents) (= :query op))))
            (throw (schema-error (str ":ddb/max-parents on " where " needs a :query field with a :parent/* key")
                                 {:grafir/error :invalid-ddb-max-parents
                                  :ddb/max-parents max-parents})))
        key-type! (fn [k]
                    (let [t (get field-def k :S)]
                      (when-not (contains? #{:S :N} t)
                        (throw (schema-error (str k " on " where " must be :S or :N") {k t})))
                      t))
        table (:ddb/table field-def)
        _ (when (and (some? table) (or (not (string? table)) (str/blank? table)))
            (throw (schema-error (str ":ddb/table on " where " must be a non-empty string") {:table table})))
        _ (validate-target! all-types type-name field-def
                            {:where where
                             :connection? (true? connection?)
                             :parents parents
                             :row-fields (when (some? row-authz) (auth/required-fields row-authz policies))})]
    (cond-> {:ddb/access? true
             :ddb/op op
             :ddb/pk pk
             :ddb/pk-form (:ddb/pk field-def)
             :ddb/pk-type (key-type! :ddb/pk-type)
             :ddb/sk-type (key-type! :ddb/sk-type)
             :ddb/max-pages max-pages
             :ddb/max-in-values max-in}
      (some? table) (assoc :ddb/table table)
      (some? sk) (assoc :ddb/sk sk :ddb/sk-form (:ddb/sk field-def))
      (seq parents) (assoc :ddb/parent-key (first parents))
      (and (seq parents) (= :query op)) (assoc :ddb/max-parents (or max-parents default-max-parents))
      (contains? field-def :ddb/pk-attr) (assoc :ddb/pk-attr (valid-attr! (:ddb/pk-attr field-def) where))
      (contains? field-def :ddb/sk-attr) (assoc :ddb/sk-attr (valid-attr! (:ddb/sk-attr field-def) where))
      (contains? field-def :ddb/table-key-attrs) (assoc :ddb/table-key-attrs
                                                        (mapv #(valid-attr! % where) (:ddb/table-key-attrs field-def)))
      index (assoc :ddb/index index)
      filters (assoc :ddb/filters filters)
      ddb-args (assoc :ddb/args ddb-args)
      (some? row-authz) (assoc :ddb/row-authz row-authz)
      (true? connection?) (assoc :ddb/connection? true)
      (some? scan-forward) (assoc :ddb/scan-forward scan-forward)
      (some? page-size) (assoc :ddb/page-size page-size)
      (some? capacity-mode) (assoc :ddb/return-consumed-capacity (str/upper-case (name capacity-mode)))
      (true? (:ddb/consistent-read? field-def)) (assoc :ddb/consistent-read? true))))


(defn compile-field-meta
  "Validate the `:ddb/*` metadata of a field at schema compile time and return
  its adapter metadata.

  A field carrying any access key (`:ddb/pk`, `:ddb/op`, `:ddb/table`, ...)
  is an access field: it needs a `:ddb/pk` template, `Scan` is rejected, and
  every GraphQL argument must be interpreted by the planner (reserved
  pagination, filter, and sort arguments) or mapped by a key template or
  `:ddb/args`. Other non-resolver fields read an attribute (`:ddb/attr`) and
  take no arguments.

  With `:all-types` in `schema-opts`, an access field must also resolve a
  `:ddb/table`, return `edges { node }` when it is a connection, and read only
  declared attributes through `:parent/*` and `:ddb/row-authz`."
  [type-name field-name field-def schema-opts]
  (let [where (str (name type-name) "." (name field-name))
        value-meta (cond-> {}
                     (contains? field-def :ddb/attr) (assoc :ddb/attr (valid-attr! (:ddb/attr field-def) where))
                     (true? (:ddb/json? field-def)) (assoc :ddb/json? true))]
    (when (and (contains? field-def :ddb/json?) (not (boolean? (:ddb/json? field-def))))
      (throw (schema-error (str ":ddb/json? on " where " must be a boolean")
                           {:grafir/error :invalid-ddb-json-attr
                            :ddb/json? (:ddb/json? field-def)})))
    (cond
      (access-field? field-def)
      (merge value-meta (compile-access-meta type-name field-name field-def schema-opts))

      (resolver-field? field-def)
      value-meta

      :else
      (do
        (reject-unmapped-args! (or (:args field-def) {}) #{} where type-name field-name)
        value-meta))))


(defn compile-type-meta
  "Validate the `:ddb/*` metadata of a type at schema compile time.

  Type keys: `:ddb/table`, `:ddb/pk-attr`, `:ddb/sk-attr`,
  `:ddb/table-key-attrs`, `:ddb/json-attr` (an `S` attribute holding a JSON
  object whose fields are marked `:ddb/json? true`), `:ddb/attrs`
  (unexposed attributes), and `:ddb/row-authz`. The record fields read by
  `:ddb/row-authz` and by the `:auth` rules and `:requires` of the type's
  fields must be declared in `:fields` or `:ddb/attrs`."
  [type-name type-def {:keys [policies]}]
  (let [where (name type-name)
        table (:ddb/table type-def)
        json-attr (some-> (:ddb/json-attr type-def) (valid-attr! where))
        fields (:fields type-def)
        json-fields (into (sorted-set)
                          (keep (fn [[fk fdef]] (when (get-in fdef [:adapter-meta :ddb/json?]) fk)))
                          fields)
        row-authz (:ddb/row-authz type-def)]
    (when (and (some? table) (or (not (string? table)) (str/blank? table)))
      (throw (schema-error (str ":ddb/table on " where " must be a non-empty string") {:table table})))
    (when (and (seq json-fields) (nil? json-attr))
      (throw (schema-error (str "Fields " (pr-str (vec json-fields)) " of " where
                                " are :ddb/json? but the type declares no :ddb/json-attr")
                           {:grafir/error :invalid-ddb-json-attr})))
    (doseq [fk json-fields]
      (when (= :mask (get-in fields [fk :on-deny]))
        (throw (schema-error (str "Field " where "." (name fk) " lives inside the JSON attribute and cannot be "
                                  "omitted from ProjectionExpression, so :on-deny :mask is rejected")
                             {:grafir/error :mask-on-ddb-json-field :field fk}))))
    (doseq [[fk fdef] (sort-by (comp str key) fields)]
      (when-let [missing (seq (undeclared type-def (:requires fdef)))]
        (throw (schema-error (str ":auth or :requires of " where "." (name fk) " reads " (pr-str (vec missing))
                                  ", declared neither in :fields nor in :ddb/attrs of " where)
                             {:grafir/error :undeclared-ddb-attr
                              :type type-name
                              :field fk
                              :attrs (vec missing)}))))
    (when (some? row-authz)
      (validate-row-authz! row-authz policies where)
      (when-let [missing (seq (undeclared type-def (auth/required-fields row-authz policies)))]
        (throw (schema-error (str ":ddb/row-authz of " where " reads " (pr-str (vec missing))
                                  ", declared neither in :fields nor in :ddb/attrs")
                             {:grafir/error :undeclared-ddb-attr
                              :type type-name
                              :attrs (vec missing)})))
      (when-let [hit (seq (filter json-fields (auth/required-fields row-authz policies)))]
        (throw (schema-error (str ":ddb/row-authz of " where " reads JSON payload fields " (pr-str (vec hit)))
                             {:grafir/error :ddb-json-field-in-filter}))))
    (cond-> {:ddb/type-name type-name}
      (some? table) (assoc :ddb/table table)
      (contains? type-def :ddb/pk-attr) (assoc :ddb/pk-attr (valid-attr! (:ddb/pk-attr type-def) where))
      (contains? type-def :ddb/sk-attr) (assoc :ddb/sk-attr (valid-attr! (:ddb/sk-attr type-def) where))
      (contains? type-def :ddb/table-key-attrs) (assoc :ddb/table-key-attrs
                                                       (mapv #(valid-attr! % where) (:ddb/table-key-attrs type-def)))
      (some? json-attr) (assoc :ddb/json-attr json-attr)
      (seq json-fields) (assoc :ddb/json-fields json-fields)
      (contains? type-def :ddb/attrs) (assoc :ddb/attrs (into (sorted-set) (map #(valid-attr! % where))
                                                              (:ddb/attrs type-def)))
      (some? row-authz) (assoc :ddb/row-authz row-authz))))


;; ---------------------------------------------------------------------------
;; Planning helpers
;; ---------------------------------------------------------------------------

(defn- access-meta
  [field-def]
  (let [m (:adapter-meta field-def)]
    (when (:ddb/access? m) m)))


(defn plan-field-kind
  "`PlanningAdapter/plan-field-kind`: `:child` for an access field with a
  `:parent/*` key reference, `:root` for any other access field, and nil
  for plain attribute reads."
  [{:keys [level field-def parent-type field-name]}]
  (let [m (access-meta field-def)]
    (cond
      (and m (:ddb/parent-key m))
      (if (zero? (long level))
        (throw (schema-error (str "Root field " (name parent-type) "." (name field-name)
                                  " references a :parent/* key")
                             {:grafir/error :invalid-ddb-op}))
        :child)

      m :root

      (and (zero? (long level))
           (not (resolver-field? field-def))
           (not (:meta-field? field-def)))
      (throw (schema-error (str "Root :ddb field " (name parent-type) "." (name field-name)
                                " has no access metadata (:ddb/pk)")
                           {:grafir/error :missing-ddb-pk}))

      :else nil)))


(defn plan-parent-key
  "`PlanningAdapter/plan-parent-key`: the parent record key of the
  `:parent/*` reference. A parent field with a `:ddb/attr` alias is keyed by
  its attribute keyword, which both decoded rows and raw items returned by
  resolvers (such as a mutation's written item) carry."
  [{:keys [field-def parent-type-def]}]
  (let [k (or (:ddb/parent-key (access-meta field-def)) :id)
        attr (get-in parent-type-def [:fields k :adapter-meta :ddb/attr])]
    (if attr (keyword attr) k)))


(defn- field-attr
  "The attribute name of field `k` of `type-def`."
  ^String [type-def k]
  (or (get-in type-def [:fields k :adapter-meta :ddb/attr])
      (attr-string k)))


(defn- json-field?
  [type-def k]
  (true? (get-in type-def [:fields k :adapter-meta :ddb/json?])))


(defn- find-selection
  [selection field-name]
  (some #(when (and (= field-name (:field-name %)) (not (:meta-field? %))) %) selection))


(defn- connection-node-selection
  [selection]
  (some-> (find-selection selection :edges) :children (find-selection :node) :children))


(defn- builtin-scalar
  [all-types type-expr]
  (let [named (schema/unwrap-type type-expr)
        tdef (get all-types named)]
    (when (or (= :scalar (:kind tdef)) (contains? #{:String :ID :Int :Float :Boolean} named))
      named)))


(defn- masked-not-allowed
  "Fields of `type-def` that are `:on-deny :mask` (or, when
  `include-guarded?` is true, carry any `:auth` rule) and whose rule does not
  fold statically to `:allow` for `ctx`."
  ([type-def extra ctx policies]
   (masked-not-allowed type-def extra ctx policies false))
  ([type-def extra ctx policies include-guarded?]
   (let [fields (:fields type-def)]
     (into #{}
           (filter (fn [fk]
                     (let [fdef (get fields fk)
                           rule (:auth fdef)]
                       (not (and (some? fdef)
                                 (or (nil? rule)
                                     (= :allow (auth/simplify-rule rule ctx policies nil))))))))
           (into (set extra)
                 (keep (fn [[fk fdef]]
                         (when (or (= :mask (:on-deny fdef))
                                   (and include-guarded? (some? (:auth fdef))))
                           fk)))
                 fields)))))


;; ---------------------------------------------------------------------------
;; Expression registry
;; ---------------------------------------------------------------------------

(defn- new-registry
  []
  (volatile! {:names {} :name-order [] :values []}))


(defn- name-alias!
  "The `#aN` alias of attribute `attr`, registered on first use."
  ^String [reg ^String attr]
  (or (get-in @reg [:names attr])
      (let [alias (str "#a" (count (:name-order @reg)))]
        (vswap! reg #(-> %
                         (assoc-in [:names attr] alias)
                         (update :name-order conj attr)))
        alias)))


(defn- value-alias!
  "A fresh `:vN` placeholder for `AttributeValue` `av`."
  ^String [reg av]
  (let [alias (str ":v" (count (:values @reg)))]
    (vswap! reg update :values conj [alias av])
    alias))


(defn- placeholder-order
  "Orders `#a2` before `#a10` (shorter first, then lexically)."
  [^String a ^String b]
  (compare [(count a) a] [(count b) b]))


(defn- registry-names
  [reg]
  (let [{:keys [names name-order]} @reg]
    (into (sorted-map-by placeholder-order) (map (fn [attr] [(get names attr) attr])) name-order)))


(defn- registry-values
  [reg]
  (into (sorted-map-by placeholder-order) (:values @reg)))


;; ---------------------------------------------------------------------------
;; Filter expressions
;; ---------------------------------------------------------------------------

(defn- expr-and
  [exprs]
  (let [exprs (remove nil? exprs)]
    (case (count exprs)
      0 nil
      1 (first exprs)
      (str/join " AND " (map #(str "(" % ")") exprs)))))


(defn- in-expr
  [reg alias values]
  (let [groups (partition-all dynamo-in-max values)
        parts (map (fn [g]
                     (str alias " IN (" (str/join ", " (map #(value-alias! reg (codec/encode-value %)) g)) ")"))
                   groups)]
    (if (= 1 (count parts))
      (first parts)
      (str "(" (str/join " OR " parts) ")"))))


(defn- op-expr
  "The condition text of `op` over attribute alias `a` and value `v`."
  [reg a op v max-in where]
  (case op
    := (str a " = " (value-alias! reg (codec/encode-value v)))
    :!= (str a " <> " (value-alias! reg (codec/encode-value v)))
    :< (str a " < " (value-alias! reg (codec/encode-value v)))
    :<= (str a " <= " (value-alias! reg (codec/encode-value v)))
    :> (str a " > " (value-alias! reg (codec/encode-value v)))
    :>= (str a " >= " (value-alias! reg (codec/encode-value v)))
    :begins-with (str "begins_with(" a ", " (value-alias! reg (codec/encode-value v)) ")")
    :contains (str "contains(" a ", " (value-alias! reg (codec/encode-value v)) ")")
    :in (let [vs (if (set? v) (sort-by str v) v)]
          (when-not (and (sequential? vs) (seq vs))
            (throw (public-input-error (str "Filter :in on " where " requires a non-empty list")
                                       {:grafir/error :invalid-filter})))
          (when (> (count vs) (long max-in))
            (throw (public-input-error (str "Filter :in on " where " exceeds the maximum of " max-in " values")
                                       {:grafir/error :invalid-filter})))
          (in-expr reg a vs))
    :is-null (let [t (value-alias! reg {"S" "NULL"})]
               (if (false? v)
                 (str "attribute_exists(" a ") AND NOT attribute_type(" a ", " t ")")
                 (str "attribute_not_exists(" a ") OR attribute_type(" a ", " t ")")))
    :exists (if (false? v)
              (str "attribute_not_exists(" a ")")
              (str "attribute_exists(" a ")"))))


(defn- filter-entries
  "Normalized `[filter-key op value]` triples of a `:filter` argument value.
  A scalar value means `:=`; a map holds `{op value}` pairs."
  [filter-arg]
  (when (map? filter-arg)
    (for [[fk v] (sort-by (comp str key) filter-arg)
          :let [fk (keyword (if (keyword? fk) (subs (str fk) 1) (str fk)))]
          [op value] (if (map? v)
                       (sort-by (comp str key) v)
                       [[:= v]])
          :when (some? value)]
      [fk (normalize-op (keyword (if (keyword? op) (subs (str op) 1) (str op)))) value])))


(defn- compile-filter-arg
  [reg filters filter-arg max-in key-attrs where]
  (for [[fk op value] (filter-entries filter-arg)]
    (let [{:keys [attr ops]} (get filters fk)]
      (when-not attr
        (throw (public-input-error (str "Unknown filter field " (name fk) " on " where)
                                   {:grafir/error :invalid-filter})))
      (when-not (contains? ops op)
        (throw (public-input-error (str "Filter operator " (name op) " is not allowed on " (name fk))
                                   {:grafir/error :invalid-filter})))
      (when (contains? key-attrs attr)
        (throw (schema-error (str "Filter " (name fk) " on " where " targets key attribute " attr)
                             {:grafir/error :ddb-key-attr-in-filter})))
      (op-expr reg (name-alias! reg attr) op value max-in where))))


(defn- compile-arg-filters
  [reg ddb-args args max-in key-attrs where]
  (for [[ak {:keys [kind attr op]}] ddb-args
        :when (= :filter kind)
        :let [v (read-arg args ak)]
        :when (some? v)]
    (do
      (when (contains? key-attrs attr)
        (throw (schema-error (str "Argument " (name ak) " on " where " filters key attribute " attr)
                             {:grafir/error :ddb-key-attr-in-filter})))
      (op-expr reg (name-alias! reg attr) op v max-in where))))


(defn- static-operand-value
  [ctx args x]
  (cond
    (and (keyword? x) (= "ctx" (namespace x))) (read-ctx ctx x)
    (and (keyword? x) (= "arg" (namespace x))) (read-arg args (keyword (name x)))
    (and (vector? x) (= 2 (count x)) (= :arg (first x))) (read-arg args (second x))
    :else x))


(defn- record-operand?
  [x]
  (and (keyword? x) (not (contains? #{"ctx" "arg"} (namespace x)))))


(def ^:private never
  ::never)


(defn- arg-operand?
  [x]
  (or (and (keyword? x) (= "arg" (namespace x)))
      (and (vector? x) (= 2 (count x)) (= :arg (first x)))))


(defn- compile-rule
  "Compile a residual `grafir.auth` predicate into a filter condition string,
  nil when it always holds, or `::never` when it can never hold. `attr-of`
  maps record fields to attribute names."
  [reg rule ctx args attr-of key-attrs max-in where]
  (let [alias-of (fn [f]
                   (let [a (attr-of f)]
                     (when (contains? key-attrs a)
                       (throw (schema-error (str ":ddb/row-authz on " where " reads key attribute " a
                                                 ", which a Query FilterExpression cannot reference")
                                            {:grafir/error :ddb-key-attr-in-filter})))
                     (name-alias! reg a)))
        sub (fn [r] (compile-rule reg r ctx args attr-of key-attrs max-in where))
        [op & rargs] rule]
    (case op
      :self (let [uid (auth/ctx-user-id ctx)]
              (if (nil? uid)
                never
                (str (alias-of (first rargs)) " = " (value-alias! reg (codec/encode-value (str uid))))))
      :is-null (op-expr reg (alias-of (first rargs)) :is-null true 1 where)
      := (let [[l r] rargs]
           (cond
             (and (record-operand? l) (record-operand? r)) (str (alias-of l) " = " (alias-of r))
             (record-operand? l) (let [v (static-operand-value ctx args r)]
                                   (if (nil? v) never (op-expr reg (alias-of l) := v 1 where)))
             :else (let [v (static-operand-value ctx args l)]
                     (if (nil? v) never (op-expr reg (alias-of r) := v 1 where)))))
      :in (let [[l r] rargs]
            (cond
              (and (record-operand? l) (not (record-operand? r)))
              (let [coll (static-operand-value ctx args r)
                    vs (cond (set? coll) (sort-by str coll) (sequential? coll) (vec coll) :else nil)]
                (cond
                  (empty? vs) never
                  (> (count vs) (long max-in))
                  (let [msg (str "Row authorization :in on " where " exceeds the maximum of " max-in " values")]
                    (if (arg-operand? r)
                      (throw (public-input-error msg {:grafir/error :invalid-filter
                                                      :count (count vs)
                                                      :max-in-values max-in}))
                      (throw (ex-info msg {:grafir/error :ddb-max-in-exceeded
                                           :count (count vs)
                                           :max-in-values max-in}))))
                  :else (in-expr reg (alias-of l) vs)))

              (and (record-operand? r) (not (record-operand? l)))
              (let [v (static-operand-value ctx args l)]
                (if (nil? v)
                  never
                  (str "contains(" (alias-of r) ", " (value-alias! reg (codec/encode-value v)) ")")))

              :else (throw (schema-error (str "[:in] row authorization on " where
                                              " compares two record fields")
                                         {:grafir/error :non-ddb-auth-predicate}))))
      :and (let [parts (map sub rargs)]
             (if (some #(= never %) parts)
               never
               (expr-and parts)))
      :or (let [parts (remove #(= never %) (map sub rargs))]
            (cond
              (empty? parts) never
              ;; nil is a branch that always holds, so the disjunction does too
              (some nil? parts) nil
              (= 1 (count parts)) (first parts)
              :else (str/join " OR " (map #(str "(" % ")") parts))))
      :not (let [p (sub (first rargs))]
             (cond
               (= never p) nil
               (nil? p) never
               :else (str "NOT (" p ")")))
      (throw (schema-error (str "Authorization predicate " (pr-str op) " on " where
                                " cannot compile into a FilterExpression")
                           {:grafir/error :non-ddb-auth-predicate})))))


;; ---------------------------------------------------------------------------
;; Projection
;; ---------------------------------------------------------------------------

(defn- projection-entries
  "Kernel projection entries and decode metadata for a node selection."
  [node-def selection all-types]
  (let [fields (:fields node-def)
        json-attr (get-in node-def [:adapter-meta :ddb/json-attr])]
    (reduce
      (fn [acc sf]
        (let [fk (:field-name sf)
              fdef (get fields fk)
              static-auth (:static-auth sf)
              denied? (contains? #{:mask :deny} static-auth)
              kind (cond denied? :static-deny (:internal? sf) :helper :else :allowed)]
          (cond
            (:meta-field? sf) acc
            (or (access-meta fdef) (resolver-field? fdef)) acc

            (json-field? node-def fk)
            (let [scalar (when fdef (builtin-scalar all-types (:type fdef)))]
              (cond-> (update acc :entries conj {:name json-attr :kind (if denied? :static-deny kind)})
                (not denied?) (update :json-fields conj fk)
                (and (not denied?) scalar) (update :scalars assoc fk {:scalar scalar
                                                                      :list? (schema/list-type? (:type fdef))})))

            :else
            (let [attr (field-attr node-def fk)
                  scalar (when fdef (builtin-scalar all-types (:type fdef)))]
              (cond-> (update acc :entries conj {:name attr :kind kind})
                (and (not denied?) (not= attr (attr-string fk))) (update :aliases assoc fk attr)
                (and (not denied?) scalar) (update :scalars assoc fk {:scalar scalar
                                                                      :list? (schema/list-type? (:type fdef))})
                (not denied?) (update :requires into (:requires fdef)))))))
      {:entries [] :json-fields (sorted-set) :aliases (sorted-map) :scalars (sorted-map) :requires #{}}
      selection)))


;; ---------------------------------------------------------------------------
;; Plan steps
;; ---------------------------------------------------------------------------

(defn- effective-limit
  [step-ctx target-type-def connection? list?]
  (let [args (:args step-ctx)
        field-max (long (or (:field-max step-ctx) 100))
        declared (if connection?
                   (min field-max (long (or (get-in target-type-def [:fields :edges :max]) field-max)))
                   field-max)
        arg-limit (if (some? (:limit args)) (:limit args) (:first args))]
    (cond
      (not (or list? connection?)) 1
      (nil? arg-limit) declared
      (and (integer? arg-limit) (pos? (long arg-limit))) (min declared (long arg-limit))
      :else (throw (public-input-error "limit must be a positive integer" {:grafir/error :invalid-limit})))))


(defn page-cap
  "The most `Query` pages read for one series of `request` that wants `want`
  items: `max-pages` with a `FilterExpression`, otherwise at least the pages
  that `want` items take, plus two."
  ^long [request ^long want ^long max-pages]
  (if (contains? request "FilterExpression")
    max-pages
    (let [limit (max 1 (long (or (get request "Limit") want)))]
      (max max-pages (+ 2 (quot (+ want (dec limit)) limit))))))


(defn- scan-forward
  [fmeta args]
  (let [dir (or (:sortDir args) (:sort-dir args))
        dir (when (some? dir) (str/upper-case (if (keyword? dir) (name dir) (str dir))))
        flag (if (contains? args :scanForward) (:scanForward args) (:scan-forward args))]
    (cond
      (= "DESC" dir) false
      (= "ASC" dir) true
      (some? dir) (throw (public-input-error "sort-dir must be ASC or DESC" {:grafir/error :invalid-sort-dir}))
      (boolean? flag) flag
      (contains? fmeta :ddb/scan-forward) (:ddb/scan-forward fmeta)
      :else true)))


(defn- empty-step
  "A fail-closed step that sends nothing. A `:missing-key-operand` step lists
  the names of its missing `:ctx/*` and `:arg/*` operands as
  `:ddb/missing-operands`."
  ([base reason]
   (assoc base
          :step/kind :ddb/empty
          :ddb/empty? true
          :ddb/empty-reason reason))
  ([base reason missing]
   (cond-> (empty-step base reason)
     (= :missing-key-operand reason) (assoc :ddb/missing-operands (vec missing)))))


(defn- validate-cursor-key!
  "Reject a cursor that lacks the queried key attributes (with their key
  types), carries attributes other than the cursor attributes, or whose
  partition key differs from the bound one (a cursor from another partition
  or tenant)."
  [cursor-key {:keys [cursor-attrs required-cursor-attrs pk-attr pk-tag sk-attr sk-tag pk-av]}]
  (let [tag-of (fn [a] (some-> (get cursor-key a) keys first))
        attrs (set (keys cursor-key))]
    (when-let [reason (cond
                        (not (every? (set cursor-attrs) attrs)) :unexpected-attr
                        (not (every? attrs required-cursor-attrs)) :missing-required-attr
                        (not (and (= pk-tag (tag-of pk-attr))
                                  (or (nil? sk-attr) (= sk-tag (tag-of sk-attr))))) :key-type-mismatch
                        (and (some? pk-av)
                             (not= (codec/canonical-key-value pk-av)
                                   (codec/canonical-key-value (get cursor-key pk-attr)))) :pk-mismatch
                        :else nil)]
      (throw (ex-info "Invalid pagination cursor"
                      {:grafir/public? true
                       :grafir/error :invalid-cursor
                       :ddb/cursor-reason reason
                       :extensions {:code "BAD_USER_INPUT"}})))))


(defn- key-condition
  "The `KeyConditionExpression` text, registering the key values. Each value
  is an `AttributeValue` or a `{:ddb/parent-key slot}` placeholder."
  [reg pk-attr pk-value sk-attr sk-op sk-values]
  (let [pk-expr (str (name-alias! reg pk-attr) " = " (value-alias! reg pk-value))]
    (if (nil? sk-op)
      pk-expr
      (let [a (name-alias! reg sk-attr)
            vs (mapv #(value-alias! reg %) sk-values)]
        (str pk-expr " AND "
             (case sk-op
               := (str a " = " (first vs))
               :begins-with (str "begins_with(" a ", " (first vs) ")")
               :between (str a " BETWEEN " (first vs) " AND " (second vs))
               :< (str a " < " (first vs))
               :<= (str a " <= " (first vs))
               :> (str a " > " (first vs))
               :>= (str a " >= " (first vs))))))))


(defn plan-step
  "Plan one `:ddb` field selection into a deterministic EDN step (zero I/O).

  Step kinds: `:ddb/get-item`, `:ddb/query`, `:ddb/batch-get`,
  `:ddb/child-query`, and `:ddb/empty` (a fail-closed step that returns an
  empty result without any request, for example when `:ctx/sub` is missing,
  in which case `:ddb/missing-operands` is `[:ctx/sub]`).

  `GetItem` and `Query` steps carry `:ddb/max-requests`, the most requests the
  step sends before retries; for a child query it is the page cap of one
  parent times `:ddb/max-parents`.

  `opts` are the adapter options; `:cursor-key` verifies signed cursors."
  [opts step-ctx]
  (let [{:keys [field-def target-type-def all-types selection ctx args policies kind parent-type field]} step-ctx
        where (str (name parent-type) "." (name field))
        fmeta (:adapter-meta field-def)
        connection? (true? (:ddb/connection? fmeta))
        node-def (if connection?
                   (or (connection-node-type-def target-type-def all-types)
                       (throw (schema-error (str ":ddb/connection? field " where
                                                 " must return a type with edges { node }")
                                            {:grafir/error :invalid-connection-type})))
                   target-type-def)
        tmeta (:adapter-meta node-def)
        node-selection (if connection? (connection-node-selection selection) selection)
        list? (schema/list-type? (:type field-def))
        child? (= :child kind)
        op (:ddb/op fmeta)
        table (or (:ddb/table fmeta) (:ddb/table tmeta)
                  (throw (schema-error (str ":ddb field " where " has no :ddb/table (on the field or its type)")
                                       {:grafir/error :missing-ddb-table})))
        index (:ddb/index fmeta)
        pk-attr (or (:ddb/pk-attr fmeta) (:ddb/pk-attr tmeta) "pk")
        sk (:ddb/sk fmeta)
        sk-attr (or (:ddb/sk-attr fmeta)
                    (when-not index (:ddb/sk-attr tmeta))
                    (when sk "sk"))
        explicit-table-keys (or (:ddb/table-key-attrs fmeta) (:ddb/table-key-attrs tmeta))
        type-pk (or (:ddb/pk-attr tmeta) "pk")
        type-sk (:ddb/sk-attr tmeta)
        table-keys (or explicit-table-keys [type-pk (or type-sk "sk")])
        key-attrs (vec (remove nil? [pk-attr sk-attr]))
        cursor-attrs (vec (distinct (concat key-attrs (when index table-keys))))
        required-cursor-attrs (into key-attrs (when index
                                                (or explicit-table-keys
                                                    (cond-> [type-pk] type-sk (conj type-sk)))))
        attr-of (fn [k] (field-attr node-def k))
        ;; Fail-closed key binding
        parent-key (when child? (or (:parent-key-field step-ctx) (plan-parent-key step-ctx)))
        rekey (fn [bound] (mapv #(if (and (map? %) (contains? % :parent)) {:parent parent-key} %) bound))
        pk-bound (rekey (bind-template (:ddb/pk fmeta) ctx args))
        sk-bound (mapv #(rekey (bind-template % ctx args)) (:templates sk))
        missing (into (missing-operands (:ddb/pk fmeta) ctx args)
                      (missing-operands (sk-parts sk) ctx args))
        static-missing? (boolean (seq missing))
        pk-value (when-not (parent-operand? pk-bound) (eval-bound pk-bound))
        sk-values (when-not (some parent-operand? sk-bound) (mapv eval-bound sk-bound))
        decision (kernel/validate-access
                   {:op op
                    :composite-key? (some? sk-attr)
                    :pk-bound? (and (not static-missing?)
                                    (or (parent-operand? pk-bound) (some? pk-value)))
                    :sk-bound? (and (not static-missing?)
                                    (= := (:op sk))
                                    (or (some parent-operand? sk-bound) (every? some? sk-values)))
                    :batch-size 1})
        sk-missing? (and sk (not static-missing?) sk-values (some nil? sk-values))
        ;; Row authorization
        row-rules (remove nil? [(:ddb/row-authz tmeta) (:ddb/row-authz fmeta)])
        residual (when (seq row-rules)
                   (auth/simplify-rule (if (= 1 (count row-rules)) (first row-rules) (into [:and] row-rules))
                                       ctx policies args))
        limit (effective-limit step-ctx target-type-def connection? list?)
        cardinality (if (or list? connection?) :many :one)
        base (cond-> {:step/id (or (:step/id step-ctx) 0)
                      :step/level (or (:step/level step-ctx) 0)
                      :step/depends-on (vec (:step/depends-on step-ctx))
                      :ddb/table table
                      :ddb/op op
                      :ddb/cardinality cardinality}
               index (assoc :ddb/index index)
               connection? (assoc :ddb/connection? true)
               child? (assoc :step/batch? true
                             :step/batch-parent-key parent-key
                             :ddb/parent-key parent-key))]
    (cond
      (= :reject-missing-sk decision)
      (if (or static-missing? sk)
        (empty-step base :missing-key-operand missing)
        (throw (schema-error (str "GetItem on " where " needs a :ddb/sk for composite key " sk-attr)
                             {:grafir/error :invalid-ddb-access :decision decision})))

      (or static-missing? sk-missing? (not= :allow decision))
      (empty-step base (if (= :reject-scan decision) :reject-scan :missing-key-operand) missing)

      (= :deny residual)
      (empty-step base :row-authz-denied)

      :else
      (let [reg (new-registry)
            residual (when (and (some? residual) (not= :allow residual)) residual)
            {:keys [entries json-fields aliases scalars requires]} (projection-entries node-def node-selection all-types)
            authz-fields (when residual (auth/required-fields residual nil))
            ;; Rule and :requires fields with a :ddb/attr alias must be readable
            ;; by field name for per-row authorization, even when unselected.
            all-aliases (into aliases
                              (keep (fn [f]
                                      (let [a (attr-of f)]
                                        (when (not= a (attr-string f)) [f a]))))
                              (concat authz-fields requires))
            helper-attrs (concat key-attrs
                                 (when connection? cursor-attrs)
                                 (map attr-of (sort-by str requires))
                                 (map attr-of (sort-by str authz-fields)))
            json-attr (:ddb/json-attr tmeta)
            proj-names (kernel/build-projection
                         (concat entries (map (fn [a] {:name a :kind :helper}) helper-attrs)))
            pk-av-of (fn [s] (key-av (:ddb/pk-type fmeta) s))
            sk-av-of (fn [s] (key-av (:ddb/sk-type fmeta) s))
            query? (= :query op)
            ;; Key condition first, so key attributes take the lowest aliases.
            kce (when query?
                  (key-condition reg pk-attr
                                 (if pk-value (pk-av-of pk-value) {:ddb/parent-key :pk})
                                 sk-attr (:op sk)
                                 (if sk-values
                                   (mapv sk-av-of sk-values)
                                   (vec (map-indexed (fn [i _] {:ddb/parent-key [:sk i]}) sk-bound)))))
            projection (str/join ", " (map #(name-alias! reg %) proj-names))
            filter-key-attrs (set key-attrs)
            max-in (:ddb/max-in-values fmeta)
            filter-expr (when query?
                          (let [rule-expr (when residual
                                            (compile-rule reg residual ctx args attr-of filter-key-attrs max-in where))]
                            (if (= never rule-expr)
                              never
                              (expr-and (concat (compile-filter-arg reg (:ddb/filters fmeta) (:filter args)
                                                                    max-in filter-key-attrs where)
                                                (compile-arg-filters reg (:ddb/args fmeta) args max-in
                                                                     filter-key-attrs where)
                                                [rule-expr])))))
            cursor-arg (or (:cursor args) (:after args))
            pk-av (when pk-value (pk-av-of pk-value))
            start-key (when (and connection? (some? cursor-arg))
                        (let [k (codec/decode-cursor cursor-arg (select-keys opts [:cursor-key]))]
                          (validate-cursor-key! k {:cursor-attrs cursor-attrs
                                                   :required-cursor-attrs required-cursor-attrs
                                                   :pk-attr pk-attr
                                                   :pk-tag (name (:ddb/pk-type fmeta))
                                                   :sk-attr sk-attr
                                                   :sk-tag (when sk-attr (name (:ddb/sk-type fmeta)))
                                                   :pk-av pk-av})
                          k))
            capacity-mode (:ddb/return-consumed-capacity fmeta)
            names (registry-names reg)
            values (registry-values reg)
            page-size (or (:ddb/page-size fmeta) (if connection? (inc (long limit)) limit))
            decode (cond-> {:key-attrs key-attrs
                            :cursor-attrs cursor-attrs}
                     (seq all-aliases) (assoc :aliases all-aliases)
                     (seq scalars) (assoc :scalars scalars)
                     (and json-attr (seq json-fields)) (assoc :json-attr json-attr
                                                              :json-fields (vec json-fields)))
            common (cond-> (assoc base
                                  :ddb/decode decode
                                  :ddb/limit limit)
                     residual (assoc :ddb/row-authz residual))]
        (if (= never filter-expr)
          (empty-step base :row-authz-denied)
          (case op
            :get-item
            (assoc common
                   :step/kind :ddb/get-item
                   :ddb/max-requests 1
                   :ddb/request (cond-> {"TableName" table
                                         "Key" (cond-> {pk-attr (pk-av-of pk-value)}
                                                 sk-attr (assoc sk-attr (sk-av-of (first sk-values))))
                                         "ProjectionExpression" projection
                                         "ExpressionAttributeNames" names}
                                  (:ddb/consistent-read? fmeta) (assoc "ConsistentRead" true)
                                  capacity-mode (assoc "ReturnConsumedCapacity" capacity-mode)))

            :batch-get
            (assoc common
                   :step/kind :ddb/batch-get
                   :ddb/key-template (cond-> {:pk-attr pk-attr
                                              :pk-type (:ddb/pk-type fmeta)
                                              :pk pk-bound}
                                       sk-attr (assoc :sk-attr sk-attr
                                                      :sk-type (:ddb/sk-type fmeta)
                                                      :sk (first sk-bound)))
                   :ddb/request (cond-> {"TableName" table
                                         "ProjectionExpression" projection
                                         "ExpressionAttributeNames" names}
                                  (:ddb/consistent-read? fmeta) (assoc "ConsistentRead" true)
                                  capacity-mode (assoc "ReturnConsumedCapacity" capacity-mode)))

            :query
            (let [max-pages (long (:ddb/max-pages fmeta))
                  max-parents (long (or (:ddb/max-parents fmeta) default-max-parents))
                  request (cond-> {"TableName" table
                                   "KeyConditionExpression" kce
                                   "ProjectionExpression" projection
                                   "ExpressionAttributeNames" names
                                   "ExpressionAttributeValues" values
                                   "Limit" page-size
                                   "ScanIndexForward" (scan-forward fmeta args)}
                            index (assoc "IndexName" index)
                            filter-expr (assoc "FilterExpression" filter-expr)
                            start-key (assoc "ExclusiveStartKey" start-key)
                            (:ddb/consistent-read? fmeta) (assoc "ConsistentRead" true)
                            capacity-mode (assoc "ReturnConsumedCapacity" capacity-mode))
                  want (if connection? (inc (long limit)) (long limit))
                  pages (page-cap request want max-pages)]
              (cond-> (assoc common
                             :step/kind (if child? :ddb/child-query :ddb/query)
                             :ddb/max-pages max-pages
                             :ddb/max-requests (if child? (* pages max-parents) pages)
                             :ddb/request request)
                child? (assoc :ddb/max-parents max-parents
                              :ddb/key-template (cond-> {:pk-attr pk-attr
                                                         :pk-type (:ddb/pk-type fmeta)
                                                         :pk pk-bound}
                                                  sk (assoc :sk-attr sk-attr
                                                            :sk-type (:ddb/sk-type fmeta)
                                                            :sk sk-bound)))
                connection? (assoc :ddb/connection {:has-previous? (some? start-key)})))))))))


;; ---------------------------------------------------------------------------
;; Plan-time validation of masked fields
;; ---------------------------------------------------------------------------

(defn- masked-error
  [kind attr]
  (ex-info (str (case kind
                  :masked-column-in-cursor "Cannot use cursor pagination over masked field: "
                  "Cannot filter on masked field: ")
                (pr-str attr))
           {:grafir/error kind
            :column attr}))


(defn validate-plan-field
  "`DataSourceAdapter/validate-plan-field`: reject filter arguments, filter
  `:ddb/args`, and partition or sort key conditions over `:on-deny :mask`
  fields whose rule does not fold statically to `:allow` for the request
  context, plus connection cursors over any guarded (`:auth`) field not
  statically `:allow`, so unauthorized values cannot be inferred or exposed.
  Also rejects filters over `:ddb/json?` payload fields."
  [field-ir args auth-meta]
  (let [{:keys [ctx policies all-types masked-fields]} auth-meta
        fmeta (:adapter-meta field-ir)]
    (when (:ddb/access? fmeta)
      (let [connection? (true? (:ddb/connection? fmeta))
            target (:target-type field-ir)
            node-def (if connection? (connection-node-type-def target all-types) target)
            blocked-fields (masked-not-allowed node-def (when-not connection? masked-fields) ctx policies)
            blocked (into blocked-fields (map #(field-attr node-def %)) blocked-fields)
            json-attrs (into #{} (comp (filter #(json-field? node-def %))
                                       (mapcat (fn [fk] [fk (attr-string fk)])))
                             (keys (:fields node-def)))
            hit? (fn [names xs] (some #(contains? names %) xs))
            filters (:ddb/filters fmeta)]
        (doseq [[fk _ _] (filter-entries (:filter args))]
          (let [attr (get-in filters [fk :attr])]
            (when (hit? blocked [fk attr])
              (throw (masked-error :masked-column-in-filter (or attr fk))))
            (when (hit? json-attrs [fk attr])
              (throw (schema-error (str "Filter " (name fk) " targets a JSON payload field")
                                   {:grafir/error :ddb-json-field-in-filter})))))
        (doseq [[ak {:keys [kind attr]}] (:ddb/args fmeta)]
          (when (and (= :filter kind) (some? (read-arg args ak)))
            (when (hit? blocked [attr (keyword attr)])
              (throw (masked-error :masked-column-in-filter attr)))
            (when (hit? json-attrs [attr (keyword attr)])
              (throw (schema-error (str "Argument " (name ak) " filters a JSON payload field")
                                   {:grafir/error :ddb-json-field-in-filter})))))
        (when-let [rule (:ddb/row-authz fmeta)]
          (when-let [hit (seq (filter #(json-field? node-def %) (auth/required-fields rule policies)))]
            (throw (schema-error (str ":ddb/row-authz reads JSON payload fields " (pr-str (vec hit)))
                                 {:grafir/error :ddb-json-field-in-filter}))))
        (let [index (:ddb/index fmeta)
              tmeta (:adapter-meta node-def)
              sk (:ddb/sk fmeta)
              sk-attr (or (:ddb/sk-attr fmeta) (when-not index (:ddb/sk-attr tmeta)) (when sk "sk"))
              pk-attr (or (:ddb/pk-attr fmeta) (:ddb/pk-attr tmeta) "pk")]
          (when (hit? blocked [pk-attr (keyword pk-attr)])
            (throw (masked-error :masked-column-in-filter pk-attr)))
          (when (and sk (hit? blocked [sk-attr (keyword sk-attr)]))
            (throw (masked-error :masked-column-in-filter sk-attr)))
          (when connection?
            (let [cursor-fields (masked-not-allowed node-def nil ctx policies true)
                  cursor-blocked (into cursor-fields (map #(field-attr node-def %)) cursor-fields)
                  table-keys (or (:ddb/table-key-attrs fmeta) (:ddb/table-key-attrs tmeta)
                                 [(or (:ddb/pk-attr tmeta) "pk") (or (:ddb/sk-attr tmeta) "sk")])
                  cursor-attrs (concat [pk-attr sk-attr] (when index table-keys))]
              (when-let [a (some #(when (and % (hit? cursor-blocked [% (keyword %)])) %) cursor-attrs)]
                (throw (masked-error :masked-column-in-cursor a))))))
        :ok))))
