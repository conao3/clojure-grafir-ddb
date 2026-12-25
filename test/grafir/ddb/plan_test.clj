(ns grafir.ddb.plan-test
  "Offline planner tests: every assertion runs `grafir/explain` without a
  client, credentials, or network access."
  (:require
    [clojure.string :as str]
    [clojure.test :as t]
    [grafir.core :as grafir]
    [grafir.ddb.codec :as codec]
    [grafir.ddb.core :as grafir-ddb]
    [grafir.ddb.fixtures :as fx]
    [grafir.ddb.plan :as ddb-plan]))


(def ^:private compiled
  (delay (fx/compile-schema)))


(def ^:private member
  {:sub "u-1" :roles #{:member} :org-ids ["o1" "o2"]})


(def ^:private admin
  (assoc member :roles #{:admin}))


(defn- steps
  ([query ctx] (steps query ctx nil))
  ([query ctx variables]
   (:plan/steps (grafir/explain @compiled query {:ctx ctx :variables variables}))))


(defn- step
  [query ctx & [variables]]
  (first (steps query ctx variables)))


(defn- names-used-exactly?
  "DynamoDB rejects unused ExpressionAttributeNames / Values entries: every
  registered placeholder must appear in an expression."
  [request]
  (let [exprs (str/join " " (keep #(get request %) ["KeyConditionExpression" "ProjectionExpression"
                                                    "FilterExpression"]))
        used (set (re-seq #"#a\d+|:v\d+" exprs))]
    (= used (into (set (keys (get request "ExpressionAttributeNames")))
                  (keys (get request "ExpressionAttributeValues"))))))


(defn- projected
  [request]
  (when-let [pe (get request "ProjectionExpression")]
    (let [names (get request "ExpressionAttributeNames")]
      (set (map #(get names %) (str/split pe #", "))))))


(defn- thrown-data
  [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (assoc (ex-data e) :message (ex-message e)))))


;; ---------------------------------------------------------------------------
;; GetItem and fail-closed keys
;; ---------------------------------------------------------------------------

(t/deftest get-item-plan
  (let [s (step "{ me { id name } }" member)]
    (t/is (= :ddb/get-item (:step/kind s)))
    (t/is (= {"TableName" "app-main"
              "Key" {"pk" {"S" "U#u-1"} "sk" {"S" "PROFILE"}}
              "ProjectionExpression" "#a0, #a1, #a2, #a3"
              "ExpressionAttributeNames" {"#a0" "user_id" "#a1" "name" "#a2" "pk" "#a3" "sk"}}
             (:ddb/request s)))
    (t/is (not (contains? (:ddb/request s) "ExpressionAttributeValues")))
    (t/is (names-used-exactly? (:ddb/request s)))))


(t/deftest missing-ctx-sub-fails-closed
  (t/testing "a principal without :sub passes [:authenticated] but binds no key"
    (doseq [q ["{ me { id } }"
               "{ notes { id } }"
               "{ notesPage(first: 2) { edges { cursor } } }"]]
      (let [s (step q {:user-id "u-1"})]
        (t/is (= :ddb/empty (:step/kind s)) q)
        (t/is (true? (:ddb/empty? s)))
        (t/is (= :missing-key-operand (:ddb/empty-reason s)))
        (t/is (not (contains? s :ddb/request)))
        (t/is (not (str/includes? (pr-str s) "U#")) "no partial prefix ever reaches a request"))))
  (t/testing "a blank operand is missing too"
    (t/is (= :ddb/empty (:step/kind (step "{ me { id } }" {:sub ""}))))
    (t/is (= :ddb/empty (:step/kind (step "{ account(id: \"  \") { id } }" member))))))


;; ---------------------------------------------------------------------------
;; Query
;; ---------------------------------------------------------------------------

(t/deftest query-plan-with-filters-and-reserved-words
  (let [s (step (str "{ notes(status: \"open\", sortDir: \"DESC\", limit: 10,"
                     "        filter: {title: {beginsWith: \"A\"}, rank: {in: [1, 2]}}) {"
                     "    id title name status data createdAt } }")
                member)
        req (:ddb/request s)]
    (t/is (= :ddb/query (:step/kind s)))
    (t/is (= "#a0 = :v0 AND begins_with(#a1, :v1)" (get req "KeyConditionExpression")))
    (t/is (= {"S" "U#u-1"} (get-in req ["ExpressionAttributeValues" ":v0"])))
    (t/is (= {"S" "NOTE#"} (get-in req ["ExpressionAttributeValues" ":v1"])))
    (t/is (= 10 (get req "Limit")))
    (t/is (false? (get req "ScanIndexForward")))
    (t/testing "reserved words are only ever referenced through aliases"
      (t/is (= #{"pk" "sk" "note_id" "title" "name" "status" "data" "created_at"} (projected req)))
      (t/is (not-any? #(re-find (re-pattern (str "\\b" % "\\b")) (str (get req "ProjectionExpression")
                                                                      (get req "FilterExpression")))
                      ["name" "status" "data"])))
    (t/is (= "(#a8 IN (:v2, :v3)) AND (begins_with(#a3, :v4)) AND (#a5 = :v5)"
             (get req "FilterExpression")))
    (t/is (= {"S" "open"} (get-in req ["ExpressionAttributeValues" ":v5"])))
    (t/is (names-used-exactly? req))
    (t/is (= :many (:ddb/cardinality s)))))


(t/deftest between-plan
  (let [req (:ddb/request (step "{ noteRange(from: \"0002\", to: \"0004\") { id } }" member))]
    (t/is (= "#a0 = :v0 AND #a1 BETWEEN :v1 AND :v2" (get req "KeyConditionExpression")))
    (t/is (= [{"S" "NOTE#0002"} {"S" "NOTE#0004"}]
             [(get-in req ["ExpressionAttributeValues" ":v1"]) (get-in req ["ExpressionAttributeValues" ":v2"])]))))


(t/deftest gsi-plan-with-row-authz
  (let [s (step "{ orgNotes(orgId: \"o1\", status: \"open\") { id name } }" member)
        req (:ddb/request s)]
    (t/is (= "gsi1" (get req "IndexName")))
    (t/is (= {"#a0" "gsi1pk" "#a1" "gsi1sk"} (select-keys (get req "ExpressionAttributeNames") ["#a0" "#a1"])))
    (t/is (= {"S" "ORG#o1"} (get-in req ["ExpressionAttributeValues" ":v0"])))
    (t/is (= "(#a5 = :v4) AND (#a4 IN (:v2, :v3))" (get req "FilterExpression")))
    (t/is (= "org_id" (get-in req ["ExpressionAttributeNames" "#a4"])))
    (t/is (= "status" (get-in req ["ExpressionAttributeNames" "#a5"])))
    (t/is (contains? (projected req) "org_id") "row-authz attributes are projected as helpers")
    (t/is (= ["gsi1pk" "gsi1sk" "pk" "sk"] (get-in s [:ddb/decode :cursor-attrs])))
    (t/is (= [:in :org_id :ctx/org-ids] (:ddb/row-authz s)))
    (t/is (names-used-exactly? req)))
  (t/testing "no org memberships: row authorization folds to deny, no request"
    (let [s (step "{ orgNotes(orgId: \"o1\") { id } }" (assoc member :org-ids []))]
      (t/is (= :ddb/empty (:step/kind s)))
      (t/is (= :row-authz-denied (:ddb/empty-reason s))))))


(t/deftest row-authz-combinators
  (let [plan-with (fn [rule ctx]
                    (let [compiled (grafir/compile-schema
                                     (assoc-in (fx/schema-def) [:types :Query :fields :notes :ddb/row-authz] rule))]
                      (first (:plan/steps (grafir/explain compiled "{ notes { id } }" {:ctx ctx})))))
        filter-of (fn [rule ctx] (get-in (plan-with rule ctx) [:ddb/request "FilterExpression"]))]
    (t/is (= "(#a3 = :v2) OR (#a4 IN (:v3, :v4))"
             (filter-of [:or [:self :author_id] [:in :org_id :ctx/org-ids]] member)))
    (t/is (= "NOT (attribute_not_exists(#a3) OR attribute_type(#a3, :v2))"
             (filter-of [:not [:is-null :org_id]] member)))
    (t/testing "a branch that folds to deny drops out of a disjunction"
      (t/is (= "#a3 = :v2"
               (filter-of [:or [:self :author_id] [:in :org_id :ctx/org-ids]] (assoc member :org-ids [])))))
    (t/testing "a branch that folds to allow removes the filter"
      (t/is (nil? (filter-of [:or [:role :member] [:in :org_id :ctx/org-ids]] member))))
    (t/testing "a rule that folds to deny plans an empty step"
      (t/is (= :row-authz-denied
               (:ddb/empty-reason (plan-with [:in :org_id :ctx/org-ids] (assoc member :org-ids []))))))))


(t/deftest row-authz-over-arguments-and-aliases
  (let [s (step "{ notesByOwner(email: \"e@x\") { id } }" member)
        req (:ddb/request s)]
    (t/is (= "#a3 = :v2" (get req "FilterExpression")))
    (t/is (= "owner_email" (get-in req ["ExpressionAttributeNames" "#a3"])))
    (t/is (= {"S" "e@x"} (get-in req ["ExpressionAttributeValues" ":v2"])))
    (t/is (= "owner_email" (get-in s [:ddb/decode :aliases :ownerEmail]))
          "the unselected rule field is still readable by name for per-row checks")
    (t/is (names-used-exactly? req))))


(t/deftest in-filter-over-100-values
  (let [ids (range 150)
        compiled (grafir/compile-schema
                   (assoc-in (fx/schema-def) [:types :Query :fields :notes :ddb/max-in-values] 200))
        req (:ddb/request (first (:plan/steps
                                   (grafir/explain compiled "query($r: [Int!]) { notes(filter: {rank: {in: $r}}) { id } }"
                                                   {:ctx member :variables {:r ids}}))))
        groups (re-seq #"IN \(([^)]*)\)" (get req "FilterExpression"))]
    (t/is (= [100 50] (map #(count (str/split (second %) #", ")) groups)))
    (t/is (names-used-exactly? req)))
  (t/testing "the default bound rejects more than 100 values as BAD_USER_INPUT"
    (let [d (thrown-data #(steps "query($r: [Int!]) { notes(filter: {rank: {in: $r}}) { id } }"
                                 member {:r (range 101)}))]
      (t/is (= "BAD_USER_INPUT" (get-in d [:extensions :code]))))))


;; ---------------------------------------------------------------------------
;; BatchGetItem and child queries
;; ---------------------------------------------------------------------------

(t/deftest child-relations
  (let [[parent author comments] (steps "{ notes { title author { name } comments(limit: 3) { body } } }" member)]
    (t/testing "child parent keys are projected on the parent"
      (t/is (contains? (projected (:ddb/request parent)) "author_id"))
      (t/is (contains? (projected (:ddb/request parent)) "note_id")))
    (t/testing "to-one child lookups are BatchGetItem steps keyed by the parent field"
      (t/is (= :ddb/batch-get (:step/kind author)))
      (t/is (true? (:step/batch? author)))
      (t/is (= :author_id (:step/batch-parent-key author)))
      (t/is (= {:pk-attr "pk" :pk-type :S :pk ["U#" {:parent :author_id}]
                :sk-attr "sk" :sk-type :S :sk ["PROFILE"]}
               (:ddb/key-template author)))
      (t/is (= #{"name" "pk" "sk"} (projected (:ddb/request author)))))
    (t/testing "to-many child relations are per-parent Query steps"
      (t/is (= :ddb/child-query (:step/kind comments)))
      (t/is (= :note_id (:step/batch-parent-key comments)) "an aliased parent field is keyed by its attribute")
      (t/is (= ["NOTE#" {:parent :note_id}] (get-in comments [:ddb/key-template :pk])))
      (t/is (= {:ddb/parent-key :pk} (get-in comments [:ddb/request "ExpressionAttributeValues" ":v0"])))
      (t/is (= 3 (get-in comments [:ddb/request "Limit"]))))))


;; ---------------------------------------------------------------------------
;; Compile-time rejection
;; ---------------------------------------------------------------------------

(defn- compile-with-query-field
  [field-def]
  (grafir/compile-schema (assoc-in (fx/schema-def) [:types :Query :fields :extra]
                                   (merge {:auth [:authenticated] :adapter :ddb} field-def))))


(t/deftest scan-is-rejected-at-compile-time
  (let [d (thrown-data #(compile-with-query-field {:type [:list :Note]
                                                   :ddb/op :scan
                                                   :ddb/pk [:prefix "U#" :ctx/sub]}))]
    (t/is (= :ddb-scan-rejected (:grafir/error d)))
    (t/is (= :reject-scan (:decision d)))))


(t/deftest unmapped-arguments-are-rejected
  (t/testing "an argument not used by a key template, :ddb/args, or the planner"
    (let [d (thrown-data #(compile-with-query-field {:type [:list :Note]
                                                     :args {:owner {:type :String}}
                                                     :ddb/pk [:prefix "U#" :ctx/sub]}))]
      (t/is (= :unmapped-ddb-arg (:grafir/error d)))
      (t/is (= :owner (:arg d)))))
  (t/testing "reserved arguments that do not apply are rejected too"
    (t/is (= :unmapped-ddb-arg
             (:grafir/error (thrown-data #(compile-with-query-field {:type :Note
                                                                     :args {:after {:type :String}}
                                                                     :ddb/pk [:prefix "U#" :ctx/sub]
                                                                     :ddb/sk "X"}))))))
  (t/testing "plain attribute fields take no arguments"
    (t/is (= :unmapped-ddb-arg
             (:grafir/error (thrown-data #(grafir/compile-schema
                                            (assoc-in (fx/schema-def) [:types :Note :fields :title :args]
                                                      {:upper {:type :Boolean}})))))))
  (t/testing "a mapped argument compiles"
    (t/is (some? (compile-with-query-field {:type :Note
                                            :args {:id {:type [:non-null :ID]}}
                                            :ddb/pk [:prefix "U#" :ctx/sub]
                                            :ddb/sk [:prefix "NOTE#" :arg/id]})))))


(t/deftest record-fn-row-authz-is-rejected
  (let [d (thrown-data #(compile-with-query-field {:type [:list :Note]
                                                   :ddb/pk [:prefix "U#" :ctx/sub]
                                                   :ddb/row-authz [:or [:record-fn (fn [_ _] true)]
                                                                   [:self :author_id]]}))]
    (t/is (= :non-ddb-auth-predicate (:grafir/error d)))))


(t/deftest missing-key-metadata-is-rejected
  (t/is (= :missing-ddb-pk (:grafir/error (thrown-data #(compile-with-query-field {:type :Note
                                                                                   :ddb/table "t"})))))
  (t/is (= :invalid-ddb-op
           (:grafir/error (thrown-data #(compile-with-query-field {:type :Note
                                                                   :ddb/op :get-item
                                                                   :ddb/pk [:prefix "U#" :ctx/sub]
                                                                   :ddb/sk [:begins-with "N"]})))))
  (t/is (= :multiple-ddb-parent-keys
           (:grafir/error (thrown-data #(grafir/compile-schema
                                          (assoc-in (fx/schema-def) [:types :Note :fields :author :ddb/sk]
                                                    [:prefix "P#" :parent/org_id])))))))


;; ---------------------------------------------------------------------------
;; Projection and masking
;; ---------------------------------------------------------------------------

(t/deftest static-deny-projection
  (let [q "{ notes { id secret ownerEmail } }"
        member-req (:ddb/request (step q member))
        admin-req (:ddb/request (step q admin))]
    (t/testing "a statically denied masked field never reaches ProjectionExpression"
      (t/is (not (contains? (projected member-req) "secret")))
      (t/is (names-used-exactly? member-req)))
    (t/testing "the same field is projected when statically allowed"
      (t/is (contains? (projected admin-req) "secret")))
    (t/testing "a dynamically masked field is projected with the attributes its rule reads"
      (t/is (contains? (projected member-req) "owner_email"))
      (t/is (contains? (projected member-req) "author_id")))))


(t/deftest masked-field-filters
  (t/testing "filtering on a masked field is rejected unless statically allowed"
    (let [d (thrown-data #(steps "{ notes(filter: {secret: {eq: \"x\"}}) { id } }" member))]
      (t/is (= :masked-column-in-filter (:grafir/error d))))
    (let [res (grafir/execute @compiled "{ notes(filter: {secret: {eq: \"x\"}}) { id } }" {:ctx member})]
      (t/is (= "Cannot filter on masked field: \"secret\"" (get-in res [:errors 0 :message])))
      (t/is (not (contains? res :data)))))
  (t/testing "an admin may filter on it"
    (let [req (:ddb/request (step "{ notes(filter: {secret: {eq: \"x\"}}) { id } }" admin))]
      (t/is (= "#a3 = :v2" (get req "FilterExpression")))
      (t/is (= "secret" (get-in req ["ExpressionAttributeNames" "#a3"]))))))


(t/deftest json-attr-projection
  (let [s (step "{ account(id: \"a1\") { id plan displayName status } }" member)]
    (t/is (= #{"account_id" "data" "status" "pk" "sk"} (projected (:ddb/request s))))
    (t/is (= {:json-attr "data" :json-fields [:displayName :plan]}
             (select-keys (:ddb/decode s) [:json-attr :json-fields]))))
  (t/testing "no JSON payload field selected: the payload attribute is not read"
    (t/is (= #{"account_id" "pk" "sk"} (projected (:ddb/request (step "{ account(id: \"a1\") { id } }" member)))))))


;; ---------------------------------------------------------------------------
;; Connections and cursors
;; ---------------------------------------------------------------------------

(t/deftest connection-plan
  (let [q "query($after: String) { notesPage(first: 2, after: $after) { edges { cursor node { id } } pageInfo { hasNextPage } } }"
        s (step q member)]
    (t/is (true? (:ddb/connection? s)))
    (t/is (= 2 (:ddb/limit s)))
    (t/is (= 3 (get-in s [:ddb/request "Limit"])) "one extra item detects the next page")
    (t/is (not (contains? (:ddb/request s) "ExclusiveStartKey")))
    (t/testing "a cursor becomes ExclusiveStartKey"
      (let [k {"pk" {"S" "U#u-1"} "sk" {"S" "NOTE#0002"}}
            s (step q member {:after (grafir-ddb/encode-cursor k)})]
        (t/is (= k (get-in s [:ddb/request "ExclusiveStartKey"])))
        (t/is (true? (get-in s [:ddb/connection :has-previous?])))))
    (t/testing "malformed cursors and cursors from another partition are BAD_USER_INPUT"
      (doseq [bad ["not-a-cursor"
                   (codec/encode-cursor {"pk" {"S" "U#someone-else"} "sk" {"S" "NOTE#1"}})
                   (codec/encode-cursor {"pk" {"S" "U#u-1"} "owner" {"S" "x"}})
                   (codec/encode-cursor {"pk" {"S" "U#u-1"}})
                   (codec/encode-cursor {"pk" {"S" "U#u-1"} "sk" {"N" "1"}})]]
        (let [res (grafir/execute @compiled q {:ctx member :variables {:after bad}})]
          (t/is (= "BAD_USER_INPUT" (get-in res [:errors 0 :extensions :code])) bad)
          (t/is (= "Invalid pagination cursor" (get-in res [:errors 0 :message]))))))))


(t/deftest explain-is-deterministic
  (let [q "{ notes(status: \"open\", filter: {title: {contains: \"x\"}}) { id name author { name } } }"]
    (t/is (= (steps q member) (steps q member)))))


;; ---------------------------------------------------------------------------
;; Argument, cursor, and numeric key boundaries
;; ---------------------------------------------------------------------------

(t/deftest reserved-arguments-cannot-be-remapped
  (doseq [[label field-def]
          [["pk template" {:type [:list :Note]
                           :args {:limit {:type :Int}}
                           :ddb/pk [:prefix "U#" :arg/limit]}]
           ["sk template" {:type [:list :Note]
                           :args {:after {:type :String}}
                           :ddb/pk [:prefix "U#" :ctx/sub]
                           :ddb/sk [:prefix "NOTE#" :arg/after]}]
           [":ddb/args" {:type [:list :Note]
                         :args {:cursor {:type :String}}
                         :ddb/pk [:prefix "U#" :ctx/sub]
                         :ddb/args {:cursor :=}}]
           [":ddb/row-authz" {:type [:list :Note]
                              :args {:sortDir {:type :String}}
                              :ddb/pk [:prefix "U#" :ctx/sub]
                              :ddb/row-authz [:= :status :arg/sortDir]}]]]
    (t/testing label
      (let [d (thrown-data #(compile-with-query-field field-def))]
        (t/is (= :reserved-ddb-arg (:grafir/error d)))))))


(t/deftest non-integer-limit-is-rejected
  (let [note-def (get-in @compiled [:types :Note])
        field-def (get-in @compiled [:types :Query :fields :notes])]
    (doseq [bad ["10" 1.5 false 0 -2]]
      (let [d (thrown-data #(ddb-plan/plan-step
                              {}
                              {:field-def field-def
                               :target-type-def note-def
                               :all-types (:types @compiled)
                               :selection [{:field-name :id}]
                               :ctx member
                               :args {:limit bad}
                               :parent-type :Query
                               :field :notes}))]
        (t/is (= :invalid-limit (:grafir/error d)) (pr-str bad))
        (t/is (true? (:grafir/public? d)))))))


(t/deftest masked-key-and-guarded-cursor-checks
  (t/testing "literal sort key or partition key over a masked field is rejected without :arg/*"
    (let [schema (-> (fx/schema-def)
                     (assoc-in [:types :Query :fields :secretSkNotes]
                               {:type [:list :Note]
                                :auth [:authenticated]
                                :adapter :ddb
                                :ddb/pk [:prefix "U#" :ctx/sub]
                                :ddb/sk-attr :secret
                                :ddb/sk [:begins-with "s-"]})
                     (assoc-in [:types :Query :fields :secretPkNotes]
                               {:type [:list :Note]
                                :auth [:authenticated]
                                :adapter :ddb
                                :ddb/pk-attr :secret
                                :ddb/pk "s-1"})
                     grafir/compile-schema)]
      (t/is (= :masked-column-in-filter
               (:grafir/error (thrown-data #(grafir/explain schema "{ secretSkNotes { id } }" {:ctx member})))))
      (t/is (= :masked-column-in-filter
               (:grafir/error (thrown-data #(grafir/explain schema "{ secretPkNotes { id } }" {:ctx member})))))
      (t/is (some? (grafir/explain schema "{ secretSkNotes { id } }" {:ctx admin})))
      (t/is (some? (grafir/explain schema "{ secretPkNotes { id } }" {:ctx admin})))))
  (t/testing "connection cursors reject :on-deny :error guarded attributes unless statically allowed"
    (let [schema (-> (fx/schema-def)
                     (assoc-in [:types :Note :fields :internalGsiSk]
                               {:type :String
                                :ddb/attr :gsi1sk
                                :auth [:role :admin]})
                     grafir/compile-schema)]
      (t/is (= :masked-column-in-cursor
               (:grafir/error (thrown-data #(grafir/explain schema
                                                            "{ orgNotesPage(first: 2) { edges { cursor } } }"
                                                            {:ctx member})))))
      (t/is (some? (grafir/explain schema
                                   "{ orgNotesPage(first: 2) { edges { cursor } } }"
                                   {:ctx admin}))))))


(t/deftest gsi-filter-allows-base-table-keys-and-row-authz-bounds-in
  (t/testing "GSI Query can filter base table pk/sk while still rejecting GSI key attrs"
    (let [ok-schema (-> (fx/schema-def)
                        (assoc-in [:types :Query :fields :gsiWithBaseSk]
                                  {:type [:list :Note]
                                   :auth [:authenticated]
                                   :args {:baseSk {:type :String}}
                                   :adapter :ddb
                                   :ddb/index "gsi1"
                                   :ddb/pk-attr :gsi1pk
                                   :ddb/sk-attr :gsi1sk
                                   :ddb/pk "ORG#o1"
                                   :ddb/sk [:begins-with "NOTE#"]
                                   :ddb/args {:baseSk {:attr :sk :op :begins-with}}})
                        grafir/compile-schema)
          req (:ddb/request (first (:plan/steps (grafir/explain ok-schema
                                                                "{ gsiWithBaseSk(baseSk: \"NOTE#00\") { id } }"
                                                                {:ctx member}))))]
      (t/is (str/includes? (get req "FilterExpression") "begins_with("))
      (t/is (contains? (set (vals (get req "ExpressionAttributeNames"))) "sk")))
    (let [bad-schema (-> (fx/schema-def)
                         (assoc-in [:types :Query :fields :gsiBadFilter]
                                   {:type [:list :Note]
                                    :auth [:authenticated]
                                    :args {:gsk {:type :String}}
                                    :adapter :ddb
                                    :ddb/index "gsi1"
                                    :ddb/pk-attr :gsi1pk
                                    :ddb/sk-attr :gsi1sk
                                    :ddb/pk "ORG#o1"
                                    :ddb/args {:gsk {:attr :gsi1sk :op :=}}})
                         grafir/compile-schema)]
      (t/is (= :ddb-key-attr-in-filter
               (:grafir/error (thrown-data #(grafir/explain bad-schema
                                                            "{ gsiBadFilter(gsk: \"NOTE#1\") { id } }"
                                                            {:ctx member})))))))
  (t/testing "row-authz :in enforces :ddb/max-in-values"
    (let [ctx-many (assoc member :org-ids (mapv #(str "o" %) (range 101)))
          d (thrown-data #(steps "{ orgNotes(orgId: \"o1\") { id } }" ctx-many))]
      (t/is (= :ddb-max-in-exceeded (:grafir/error d)))
      (t/is (nil? (:grafir/public? d))))
    (let [arg-schema (-> (fx/schema-def)
                         (assoc-in [:types :Query :fields :notesByOrgs]
                                   {:type [:list :Note]
                                    :auth [:authenticated]
                                    :args {:orgs {:type [:list [:non-null :String]]}}
                                    :adapter :ddb
                                    :ddb/max-in-values 3
                                    :ddb/pk [:prefix "U#" :ctx/sub]
                                    :ddb/row-authz [:in :org_id :arg/orgs]})
                         grafir/compile-schema)
          d (thrown-data #(grafir/explain arg-schema
                                          "query($o: [String!]) { notesByOrgs(orgs: $o) { id } }"
                                          {:ctx member :variables {:o ["a" "b" "c" "d"]}}))]
      (t/is (= :invalid-filter (:grafir/error d)))
      (t/is (true? (:grafir/public? d))))))


(t/deftest diagnostic-ex-data-and-cursor-reasons
  (t/testing "compile-time schema errors carry structured ex-data"
    (doseq [[expected-err field-def]
            [[:invalid-connection-type {:type :NoteConnection
                                        :ddb/connection? "yes"
                                        :ddb/pk [:prefix "U#" :ctx/sub]}]
             [:invalid-ddb-filter {:type :Note
                                   :args {:status {:type :String}}
                                   :ddb/op :get-item
                                   :ddb/pk [:prefix "U#" :ctx/sub]
                                   :ddb/sk "PROFILE"
                                   :ddb/args {:status :=}}]
             [:invalid-ddb-filter {:type :Note
                                   :args {:filter {:type :NoteFilter}}
                                   :ddb/op :get-item
                                   :ddb/pk [:prefix "U#" :ctx/sub]
                                   :ddb/sk "PROFILE"
                                   :ddb/filters {:title #{:=}}}]
             [:invalid-ddb-capacity-mode {:type [:list :Note]
                                          :ddb/return-consumed-capacity :bogus
                                          :ddb/pk [:prefix "U#" :ctx/sub]}]
             [:invalid-ddb-scan-forward {:type [:list :Note]
                                         :ddb/scan-forward "asc"
                                         :ddb/pk [:prefix "U#" :ctx/sub]}]
             [:invalid-ddb-json-attr {:type :String
                                      :ddb/json? "yes"}]]]
      (let [d (thrown-data #(compile-with-query-field field-def))]
        (t/is (= expected-err (:grafir/error d)) (pr-str field-def)))))
  (t/testing "cursor validation records private :ddb/cursor-reason without leaking it to extensions"
    (let [q "query($after: String) { notesPage(first: 2, after: $after) { edges { cursor } } }"]
      (doseq [[expected-reason cursor-map]
              [[:pk-mismatch {"pk" {"S" "U#other"} "sk" {"S" "NOTE#1"}}]
               [:unexpected-attr {"pk" {"S" "U#u-1"} "sk" {"S" "NOTE#1"} "extra" {"S" "x"}}]
               [:missing-required-attr {"pk" {"S" "U#u-1"}}]
               [:key-type-mismatch {"pk" {"S" "U#u-1"} "sk" {"N" "1"}}]]]
        (let [c (codec/encode-cursor cursor-map)
              d (thrown-data #(steps q member {:after c}))
              res (grafir/execute @compiled q {:ctx member :variables {:after c}})]
          (t/is (= expected-reason (:ddb/cursor-reason d)))
          (t/is (= {:code "BAD_USER_INPUT"} (get-in res [:errors 0 :extensions]))))))))


(t/deftest numeric-keys-and-consistent-read-plans
  (let [schema (grafir/compile-schema
                 {:adapters {:ddb (grafir-ddb/adapter)}
                  :auth-mode :strict
                  :types (merge
                           (select-keys fx/connection-types [:PageInfo])
                           {:EventEdge {:fields {:node {:type [:non-null :Event]}
                                                 :cursor {:type [:non-null :String]}}}
                            :EventConnection {:fields {:edges {:type [:non-null [:list [:non-null :EventEdge]]]}
                                                       :pageInfo {:type [:non-null :PageInfo]}}}
                            :Shard {:adapter :ddb
                                    :ddb/table "events-num"
                                    :ddb/pk-attr :shard_id
                                    :fields {:shardId {:type [:non-null :Int] :ddb/attr :shard_id}
                                             :label {:type :String}}}
                            :Event {:adapter :ddb
                                    :ddb/table "events-num"
                                    :ddb/pk-attr :tenant_id
                                    :ddb/sk-attr :seq_no
                                    :fields {:seqNo {:type [:non-null :Int] :ddb/attr :seq_no}
                                             :shardId {:type :Int :ddb/attr :shard_id}
                                             :shard {:type :Shard
                                                     :ddb/pk-attr :shard_id
                                                     :ddb/pk-type :N
                                                     :ddb/consistent-read? true
                                                     :ddb/pk :parent/shardId}}}
                            :Query {:fields {:event {:type :Event
                                                     :auth [:authenticated]
                                                     :args {:tenant {:type [:non-null :Int]}
                                                            :seq {:type [:non-null :String]}}
                                                     :adapter :ddb
                                                     :ddb/pk-type :N
                                                     :ddb/sk-type :N
                                                     :ddb/consistent-read? true
                                                     :ddb/pk :arg/tenant
                                                     :ddb/sk :arg/seq}
                                             :eventsPage {:type [:non-null :EventConnection]
                                                          :auth [:authenticated]
                                                          :args {:tenant {:type [:non-null :Int]}
                                                                 :first {:type :Int}
                                                                 :after {:type :String}}
                                                          :adapter :ddb
                                                          :ddb/connection? true
                                                          :ddb/pk-type :N
                                                          :ddb/sk-type :N
                                                          :ddb/consistent-read? true
                                                          :ddb/pk :arg/tenant
                                                          :ddb/sk [:>= 0]}}}})})
        [get-step batch-step] (:plan/steps (grafir/explain schema
                                                           "{ event(tenant: 7, seq: \"42.0\") { seqNo shard { label } } }"
                                                           {:ctx member}))
        page-cursor (codec/encode-cursor {"tenant_id" {"N" "7"} "seq_no" {"N" "10"}})
        page-step (first (:plan/steps (grafir/explain schema
                                                      "query($a: String) { eventsPage(tenant: 7, first: 5, after: $a) { edges { node { seqNo } } } }"
                                                      {:ctx member :variables {:a page-cursor}})))]
    (t/is (= {"tenant_id" {"N" "7"} "seq_no" {"N" "42"}} (get-in get-step [:ddb/request "Key"])))
    (t/is (true? (get-in get-step [:ddb/request "ConsistentRead"])))
    (t/is (= :ddb/batch-get (:step/kind batch-step)))
    (t/is (true? (get-in batch-step [:ddb/request "ConsistentRead"])))
    (t/is (= {:pk-attr "shard_id" :pk-type :N :pk [{:parent :shard_id}]} (:ddb/key-template batch-step)))
    (t/is (true? (get-in page-step [:ddb/request "ConsistentRead"])))
    (t/is (= {"tenant_id" {"N" "7"} "seq_no" {"N" "10"}} (get-in page-step [:ddb/request "ExclusiveStartKey"])))
    (doseq [bad ["not-a-number" "1e126" "123456789012345678901234567890123456789"]]
      (let [res (grafir/execute schema (str "{ event(tenant: 7, seq: \"" bad "\") { seqNo } }") {:ctx member})]
        (t/is (= "BAD_USER_INPUT" (get-in res [:errors 0 :extensions :code])) bad)))))


;; ---------------------------------------------------------------------------
;; Compile-time cross-type checks, missing operands, and request bounds
;; ---------------------------------------------------------------------------

(defn- compile-error
  "The `ex-data` of compiling the fixture schema after `(f schema-def)`."
  [f]
  (thrown-data #(grafir/compile-schema (f (fx/schema-def)))))


(t/deftest cross-type-metadata-is-validated-at-compile-time
  (t/testing "a missing :ddb/table"
    (t/is (= {:grafir/error :missing-ddb-table :type :Note}
             (select-keys (compile-error #(update-in % [:types :Note] dissoc :ddb/table)) [:grafir/error :type])))
    (t/is (= {:grafir/error :missing-ddb-table :type :Note}
             (select-keys (compile-error #(assoc-in % [:types :Note :ddb/table] nil)) [:grafir/error :type]))
          "a nil type table is a missing table")
    (t/is (= {:grafir/error :missing-ddb-table :type :Note}
             (select-keys (compile-error #(-> %
                                              (update-in [:types :Note] dissoc :ddb/table)
                                              (update-in [:types :Query :fields]
                                                         update-vals (fn [f] (assoc f :ddb/table nil)))))
                          [:grafir/error :type]))
          "a nil field table is a missing table")
    (t/is (nil? (compile-error #(assoc-in % [:types :Query :fields :me :ddb/table] nil)))
          "a nil field table falls back to the type table")
    (t/is (nil? (compile-error (fn [s]
                                 (-> s
                                     (update-in [:types :User] dissoc :ddb/table)
                                     (update-in [:types :Query :fields :me] assoc :ddb/table "t")
                                     (update-in [:types :Query :fields :meConsistent] assoc :ddb/table "t")
                                     (update-in [:types :Note :fields :author] assoc :ddb/table "t")))))
          "a table on every field is enough"))
  (t/testing "a connection without edges { node }"
    (doseq [f [#(assoc-in % [:types :Query :fields :notesPage :type] :PageInfo)
               #(update-in % [:types :NoteEdge :fields] dissoc :node)]]
      (t/is (= :invalid-connection-type (:grafir/error (compile-error f))))))
  (t/testing "a :parent/* key that the parent type does not declare"
    (let [d (compile-error #(update-in % [:types :Note :ddb/attrs] disj :author_id))]
      (t/is (contains? #{:unknown-ddb-parent-key :undeclared-ddb-attr} (:grafir/error d))))
    (let [d (compile-error #(assoc-in % [:types :Note :fields :author :ddb/pk] [:prefix "U#" :parent/comments]))]
      (t/is (= :unknown-ddb-parent-key (:grafir/error d)) "a relation field is not an attribute")
      (t/is (= [:comments] (:attrs d))))
    (t/is (nil? (compile-error #(assoc-in % [:types :Note :fields :author :ddb/pk] [:prefix "U#" :parent/owner_email])))
          "a :ddb/attr alias is readable"))
  (t/testing "authorization over undeclared attributes"
    (doseq [f [#(assoc-in % [:types :Note :fields :ownerEmail :auth] [:self :typo_id])
               #(assoc-in % [:types :Note :fields :title :requires] #{:typo_id})
               #(assoc-in % [:types :Note :ddb/row-authz] [:or [:role :admin] [:self :typo_id]])
               #(assoc-in % [:types :Query :fields :orgNotes :ddb/row-authz] [:in :typo_id :ctx/org-ids])
               #(assoc-in % [:types :Query :fields :orgNotesPage :ddb/row-authz] [:in :typo_id :ctx/org-ids])]]
      (let [d (compile-error f)]
        (t/is (= :undeclared-ddb-attr (:grafir/error d)))
        (t/is (= [:typo_id] (:attrs d)))))
    (t/is (nil? (compile-error #(assoc-in % [:types :Note :fields :title :auth] [:self :owner_email])))
          "a :ddb/attr alias on a normalized field is accepted in :auth")
    (t/is (nil? (compile-error #(assoc-in % [:types :Note :ddb/row-authz] [:self :owner_email])))
          "a :ddb/attr alias on a normalized field is accepted in :ddb/row-authz")
    (let [d (compile-error #(assoc-in % [:types :Note :fields :title :auth] [:self :comments]))]
      (t/is (= :undeclared-ddb-attr (:grafir/error d))
            "an access field is not a readable attribute in :auth")
      (t/is (= [:comments] (:attrs d))))
    (let [d (compile-error #(assoc-in % [:types :Note :ddb/row-authz] [:self :comments]))]
      (t/is (= :undeclared-ddb-attr (:grafir/error d))
            "an access field is not a readable attribute in :ddb/row-authz")
      (t/is (= [:comments] (:attrs d))))))


(t/deftest resolver-only-types-may-require-any-parent-key
  (let [with-types (fn [adapter-type]
                     (fn [s]
                       (-> s
                           (assoc-in [:types :Session] {:fields {:id {:type :ID :requires #{:token}}}})
                           (assoc-in [:types :Query :fields :session] (assoc adapter-type :auth [:authenticated])))))]
    (t/is (nil? (compile-error (with-types {:type :Session :resolve (fn [_ _ _] {:id "s" :token "t"})}))))
    (t/is (= {:grafir/error :undeclared-ddb-attr :type :Session :attrs [:token]}
             (select-keys (compile-error (with-types {:type :Session
                                                      :adapter :ddb
                                                      :ddb/op :get-item
                                                      :ddb/table "t"
                                                      :ddb/pk [:prefix "S#" :ctx/sub]
                                                      :ddb/sk "S"}))
                          [:grafir/error :type :attrs]))
          "a type returned by an access field is checked even without :ddb/* keys")))


(t/deftest empty-steps-name-their-missing-operands
  (t/is (= [:ctx/sub] (:ddb/missing-operands (step "{ me { id } }" {:user-id "x"}))))
  (t/is (= [:arg/from :arg/to :ctx/sub]
           (:ddb/missing-operands (step "{ noteRange(from: \"\", to: \" \") { id } }" {:user-id "x"}))))
  (t/is (not (contains? (step "{ orgNotes(orgId: \"o\") { id } }" (dissoc member :org-ids))
                        :ddb/missing-operands))
        "a step denied by row authorization misses no operand")
  (t/testing "a collection claim is an error, not a key"
    (t/is (= :invalid-ddb-key-operand
             (:grafir/error (thrown-data #(steps "{ me { id } }" {:sub ["u-1" "u-2"]})))))))


(t/deftest explain-shows-request-bounds
  (let [[parent author comments] (steps "{ notes(limit: 7, status: \"open\") { author { name } comments { id } } }" member)]
    (t/is (= 5 (:ddb/max-requests parent)) ":ddb/max-pages of a filtered query")
    (t/is (not (contains? author :ddb/max-requests)))
    (t/is (= [1000 5000] ((juxt :ddb/max-parents :ddb/max-requests) comments))))
  (t/is (= 1 (:ddb/max-requests (step "{ me { id } }" member))))
  (t/testing "small pages raise the bound of an unfiltered query"
    (let [schema (grafir/compile-schema (assoc-in (fx/schema-def) [:types :Query :fields :notes :ddb/page-size] 10))]
      (t/is (= 12 (:ddb/max-requests (first (:plan/steps (grafir/explain schema "{ notes(limit: 95) { id } }"
                                                                         {:ctx member}))))))))
  (t/testing ":ddb/max-parents"
    (let [with (fn [path v] #(assoc-in % (into [:types] path) v))]
      (t/is (nil? (compile-error (with [:Note :fields :comments :ddb/max-parents] 10))))
      (t/is (some? (compile-error (with [:Note :fields :comments :ddb/max-parents] 0))))
      (doseq [path [[:Note :fields :author :ddb/max-parents] [:Query :fields :notes :ddb/max-parents]]]
        (t/is (= :invalid-ddb-max-parents (:grafir/error (compile-error (with path 10)))))))))
