(ns grafir.ddb.plan-test
  "Offline planner tests: every assertion runs `grafir/explain` without a
  client, credentials, or network access."
  (:require
    [clojure.string :as str]
    [clojure.test :refer [deftest is testing]]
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

(deftest get-item-plan
  (let [s (step "{ me { id name } }" member)]
    (is (= :ddb/get-item (:step/kind s)))
    (is (= {"TableName" "app-main"
            "Key" {"pk" {"S" "U#u-1"} "sk" {"S" "PROFILE"}}
            "ProjectionExpression" "#a0, #a1, #a2, #a3"
            "ExpressionAttributeNames" {"#a0" "user_id" "#a1" "name" "#a2" "pk" "#a3" "sk"}}
           (:ddb/request s)))
    (is (not (contains? (:ddb/request s) "ExpressionAttributeValues")))
    (is (names-used-exactly? (:ddb/request s)))))


(deftest missing-ctx-sub-fails-closed
  (testing "a principal without :sub passes [:authenticated] but binds no key"
    (doseq [q ["{ me { id } }"
               "{ notes { id } }"
               "{ notesPage(first: 2) { edges { cursor } } }"]]
      (let [s (step q {:user-id "u-1"})]
        (is (= :ddb/empty (:step/kind s)) q)
        (is (true? (:ddb/empty? s)))
        (is (= :missing-key-operand (:ddb/empty-reason s)))
        (is (not (contains? s :ddb/request)))
        (is (not (str/includes? (pr-str s) "U#")) "no partial prefix ever reaches a request"))))
  (testing "a blank operand is missing too"
    (is (= :ddb/empty (:step/kind (step "{ me { id } }" {:sub ""}))))
    (is (= :ddb/empty (:step/kind (step "{ account(id: \"  \") { id } }" member))))))


;; ---------------------------------------------------------------------------
;; Query
;; ---------------------------------------------------------------------------

(deftest query-plan-with-filters-and-reserved-words
  (let [s (step (str "{ notes(status: \"open\", sortDir: \"DESC\", limit: 10,"
                     "        filter: {title: {beginsWith: \"A\"}, rank: {in: [1, 2]}}) {"
                     "    id title name status data createdAt } }")
                member)
        req (:ddb/request s)]
    (is (= :ddb/query (:step/kind s)))
    (is (= "#a0 = :v0 AND begins_with(#a1, :v1)" (get req "KeyConditionExpression")))
    (is (= {"S" "U#u-1"} (get-in req ["ExpressionAttributeValues" ":v0"])))
    (is (= {"S" "NOTE#"} (get-in req ["ExpressionAttributeValues" ":v1"])))
    (is (= 10 (get req "Limit")))
    (is (false? (get req "ScanIndexForward")))
    (testing "reserved words are only ever referenced through aliases"
      (is (= #{"pk" "sk" "note_id" "title" "name" "status" "data" "created_at"} (projected req)))
      (is (not-any? #(re-find (re-pattern (str "\\b" % "\\b")) (str (get req "ProjectionExpression")
                                                                    (get req "FilterExpression")))
                    ["name" "status" "data"])))
    (is (= "(#a8 IN (:v2, :v3)) AND (begins_with(#a3, :v4)) AND (#a5 = :v5)"
           (get req "FilterExpression")))
    (is (= {"S" "open"} (get-in req ["ExpressionAttributeValues" ":v5"])))
    (is (names-used-exactly? req))
    (is (= :many (:ddb/cardinality s)))))


(deftest between-plan
  (let [req (:ddb/request (step "{ noteRange(from: \"0002\", to: \"0004\") { id } }" member))]
    (is (= "#a0 = :v0 AND #a1 BETWEEN :v1 AND :v2" (get req "KeyConditionExpression")))
    (is (= [{"S" "NOTE#0002"} {"S" "NOTE#0004"}]
           [(get-in req ["ExpressionAttributeValues" ":v1"]) (get-in req ["ExpressionAttributeValues" ":v2"])]))))


(deftest gsi-plan-with-row-authz
  (let [s (step "{ orgNotes(orgId: \"o1\", status: \"open\") { id name } }" member)
        req (:ddb/request s)]
    (is (= "gsi1" (get req "IndexName")))
    (is (= {"#a0" "gsi1pk" "#a1" "gsi1sk"} (select-keys (get req "ExpressionAttributeNames") ["#a0" "#a1"])))
    (is (= {"S" "ORG#o1"} (get-in req ["ExpressionAttributeValues" ":v0"])))
    (is (= "(#a5 = :v4) AND (#a4 IN (:v2, :v3))" (get req "FilterExpression")))
    (is (= "org_id" (get-in req ["ExpressionAttributeNames" "#a4"])))
    (is (= "status" (get-in req ["ExpressionAttributeNames" "#a5"])))
    (is (contains? (projected req) "org_id") "row-authz attributes are projected as helpers")
    (is (= ["gsi1pk" "gsi1sk" "pk" "sk"] (get-in s [:ddb/decode :cursor-attrs])))
    (is (= [:in :org_id :ctx/org-ids] (:ddb/row-authz s)))
    (is (names-used-exactly? req)))
  (testing "no org memberships: row authorization folds to deny, no request"
    (let [s (step "{ orgNotes(orgId: \"o1\") { id } }" (assoc member :org-ids []))]
      (is (= :ddb/empty (:step/kind s)))
      (is (= :row-authz-denied (:ddb/empty-reason s))))))


(deftest row-authz-combinators
  (let [plan-with (fn [rule ctx]
                    (let [compiled (grafir/compile-schema
                                     (assoc-in (fx/schema-def) [:types :Query :fields :notes :ddb/row-authz] rule))]
                      (first (:plan/steps (grafir/explain compiled "{ notes { id } }" {:ctx ctx})))))
        filter-of (fn [rule ctx] (get-in (plan-with rule ctx) [:ddb/request "FilterExpression"]))]
    (is (= "(#a3 = :v2) OR (#a4 IN (:v3, :v4))"
           (filter-of [:or [:self :author_id] [:in :org_id :ctx/org-ids]] member)))
    (is (= "NOT (attribute_not_exists(#a3) OR attribute_type(#a3, :v2))"
           (filter-of [:not [:is-null :org_id]] member)))
    (testing "a branch that folds to deny drops out of a disjunction"
      (is (= "#a3 = :v2"
             (filter-of [:or [:self :author_id] [:in :org_id :ctx/org-ids]] (assoc member :org-ids [])))))
    (testing "a branch that folds to allow removes the filter"
      (is (nil? (filter-of [:or [:role :member] [:in :org_id :ctx/org-ids]] member))))
    (testing "a rule that folds to deny plans an empty step"
      (is (= :row-authz-denied
             (:ddb/empty-reason (plan-with [:in :org_id :ctx/org-ids] (assoc member :org-ids []))))))))


(deftest row-authz-over-arguments-and-aliases
  (let [s (step "{ notesByOwner(email: \"e@x\") { id } }" member)
        req (:ddb/request s)]
    (is (= "#a3 = :v2" (get req "FilterExpression")))
    (is (= "owner_email" (get-in req ["ExpressionAttributeNames" "#a3"])))
    (is (= {"S" "e@x"} (get-in req ["ExpressionAttributeValues" ":v2"])))
    (is (= "owner_email" (get-in s [:ddb/decode :aliases :ownerEmail]))
        "the unselected rule field is still readable by name for per-row checks")
    (is (names-used-exactly? req))))


(deftest in-filter-over-100-values
  (let [ids (range 150)
        compiled (grafir/compile-schema
                   (assoc-in (fx/schema-def) [:types :Query :fields :notes :ddb/max-in-values] 200))
        req (:ddb/request (first (:plan/steps
                                   (grafir/explain compiled "query($r: [Int!]) { notes(filter: {rank: {in: $r}}) { id } }"
                                                   {:ctx member :variables {:r ids}}))))
        groups (re-seq #"IN \(([^)]*)\)" (get req "FilterExpression"))]
    (is (= [100 50] (map #(count (str/split (second %) #", ")) groups)))
    (is (names-used-exactly? req)))
  (testing "the default bound rejects more than 100 values as BAD_USER_INPUT"
    (let [d (thrown-data #(steps "query($r: [Int!]) { notes(filter: {rank: {in: $r}}) { id } }"
                                 member {:r (range 101)}))]
      (is (= "BAD_USER_INPUT" (get-in d [:extensions :code]))))))


;; ---------------------------------------------------------------------------
;; BatchGetItem and child queries
;; ---------------------------------------------------------------------------

(deftest child-relations
  (let [[parent author comments] (steps "{ notes { title author { name } comments(limit: 3) { body } } }" member)]
    (testing "child parent keys are projected on the parent"
      (is (contains? (projected (:ddb/request parent)) "author_id"))
      (is (contains? (projected (:ddb/request parent)) "note_id")))
    (testing "to-one child lookups are BatchGetItem steps keyed by the parent field"
      (is (= :ddb/batch-get (:step/kind author)))
      (is (true? (:step/batch? author)))
      (is (= :author_id (:step/batch-parent-key author)))
      (is (= {:pk-attr "pk" :pk-type :S :pk ["U#" {:parent :author_id}]
              :sk-attr "sk" :sk-type :S :sk ["PROFILE"]}
             (:ddb/key-template author)))
      (is (= #{"name" "pk" "sk"} (projected (:ddb/request author)))))
    (testing "to-many child relations are per-parent Query steps"
      (is (= :ddb/child-query (:step/kind comments)))
      (is (= :note_id (:step/batch-parent-key comments)) "an aliased parent field is keyed by its attribute")
      (is (= ["NOTE#" {:parent :note_id}] (get-in comments [:ddb/key-template :pk])))
      (is (= {:ddb/parent-key :pk} (get-in comments [:ddb/request "ExpressionAttributeValues" ":v0"])))
      (is (= 3 (get-in comments [:ddb/request "Limit"]))))))


;; ---------------------------------------------------------------------------
;; Compile-time rejection
;; ---------------------------------------------------------------------------

(defn- compile-with-query-field
  [field-def]
  (grafir/compile-schema (assoc-in (fx/schema-def) [:types :Query :fields :extra]
                                   (merge {:auth [:authenticated] :adapter :ddb} field-def))))


(deftest scan-is-rejected-at-compile-time
  (let [d (thrown-data #(compile-with-query-field {:type [:list :Note]
                                                   :ddb/op :scan
                                                   :ddb/pk [:prefix "U#" :ctx/sub]}))]
    (is (= :ddb-scan-rejected (:grafir/error d)))
    (is (= :reject-scan (:decision d)))))


(deftest unmapped-arguments-are-rejected
  (testing "an argument not used by a key template, :ddb/args, or the planner"
    (let [d (thrown-data #(compile-with-query-field {:type [:list :Note]
                                                     :args {:owner {:type :String}}
                                                     :ddb/pk [:prefix "U#" :ctx/sub]}))]
      (is (= :unmapped-ddb-arg (:grafir/error d)))
      (is (= :owner (:arg d)))))
  (testing "reserved arguments that do not apply are rejected too"
    (is (= :unmapped-ddb-arg
           (:grafir/error (thrown-data #(compile-with-query-field {:type :Note
                                                                   :args {:after {:type :String}}
                                                                   :ddb/pk [:prefix "U#" :ctx/sub]
                                                                   :ddb/sk "X"}))))))
  (testing "plain attribute fields take no arguments"
    (is (= :unmapped-ddb-arg
           (:grafir/error (thrown-data #(grafir/compile-schema
                                          (assoc-in (fx/schema-def) [:types :Note :fields :title :args]
                                                    {:upper {:type :Boolean}})))))))
  (testing "a mapped argument compiles"
    (is (some? (compile-with-query-field {:type :Note
                                          :args {:id {:type [:non-null :ID]}}
                                          :ddb/pk [:prefix "U#" :ctx/sub]
                                          :ddb/sk [:prefix "NOTE#" :arg/id]})))))


(deftest record-fn-row-authz-is-rejected
  (let [d (thrown-data #(compile-with-query-field {:type [:list :Note]
                                                   :ddb/pk [:prefix "U#" :ctx/sub]
                                                   :ddb/row-authz [:or [:record-fn (fn [_ _] true)]
                                                                   [:self :author_id]]}))]
    (is (= :non-ddb-auth-predicate (:grafir/error d)))))


(deftest missing-key-metadata-is-rejected
  (is (= :missing-ddb-pk (:grafir/error (thrown-data #(compile-with-query-field {:type :Note
                                                                                 :ddb/table "t"})))))
  (is (= :invalid-ddb-op
         (:grafir/error (thrown-data #(compile-with-query-field {:type :Note
                                                                 :ddb/op :get-item
                                                                 :ddb/pk [:prefix "U#" :ctx/sub]
                                                                 :ddb/sk [:begins-with "N"]})))))
  (is (= :multiple-ddb-parent-keys
         (:grafir/error (thrown-data #(grafir/compile-schema
                                        (assoc-in (fx/schema-def) [:types :Note :fields :author :ddb/sk]
                                                  [:prefix "P#" :parent/org_id])))))))


;; ---------------------------------------------------------------------------
;; Projection and masking
;; ---------------------------------------------------------------------------

(deftest static-deny-projection
  (let [q "{ notes { id secret ownerEmail } }"
        member-req (:ddb/request (step q member))
        admin-req (:ddb/request (step q admin))]
    (testing "a statically denied masked field never reaches ProjectionExpression"
      (is (not (contains? (projected member-req) "secret")))
      (is (names-used-exactly? member-req)))
    (testing "the same field is projected when statically allowed"
      (is (contains? (projected admin-req) "secret")))
    (testing "a dynamically masked field is projected with the attributes its rule reads"
      (is (contains? (projected member-req) "owner_email"))
      (is (contains? (projected member-req) "author_id")))))


(deftest masked-field-filters
  (testing "filtering on a masked field is rejected unless statically allowed"
    (let [d (thrown-data #(steps "{ notes(filter: {secret: {eq: \"x\"}}) { id } }" member))]
      (is (= :masked-column-in-filter (:grafir/error d))))
    (let [res (grafir/execute @compiled "{ notes(filter: {secret: {eq: \"x\"}}) { id } }" {:ctx member})]
      (is (= "Cannot filter on masked field: \"secret\"" (get-in res [:errors 0 :message])))
      (is (not (contains? res :data)))))
  (testing "an admin may filter on it"
    (let [req (:ddb/request (step "{ notes(filter: {secret: {eq: \"x\"}}) { id } }" admin))]
      (is (= "#a3 = :v2" (get req "FilterExpression")))
      (is (= "secret" (get-in req ["ExpressionAttributeNames" "#a3"]))))))


(deftest json-attr-projection
  (let [s (step "{ account(id: \"a1\") { id plan displayName status } }" member)]
    (is (= #{"account_id" "data" "status" "pk" "sk"} (projected (:ddb/request s))))
    (is (= {:json-attr "data" :json-fields [:displayName :plan]}
           (select-keys (:ddb/decode s) [:json-attr :json-fields]))))
  (testing "no JSON payload field selected: the payload attribute is not read"
    (is (= #{"account_id" "pk" "sk"} (projected (:ddb/request (step "{ account(id: \"a1\") { id } }" member)))))))


;; ---------------------------------------------------------------------------
;; Connections and cursors
;; ---------------------------------------------------------------------------

(deftest connection-plan
  (let [q "query($after: String) { notesPage(first: 2, after: $after) { edges { cursor node { id } } pageInfo { hasNextPage } } }"
        s (step q member)]
    (is (true? (:ddb/connection? s)))
    (is (= 2 (:ddb/limit s)))
    (is (= 3 (get-in s [:ddb/request "Limit"])) "one extra item detects the next page")
    (is (not (contains? (:ddb/request s) "ExclusiveStartKey")))
    (testing "a cursor becomes ExclusiveStartKey"
      (let [k {"pk" {"S" "U#u-1"} "sk" {"S" "NOTE#0002"}}
            s (step q member {:after (grafir-ddb/encode-cursor k)})]
        (is (= k (get-in s [:ddb/request "ExclusiveStartKey"])))
        (is (true? (get-in s [:ddb/connection :has-previous?])))))
    (testing "malformed cursors and cursors from another partition are BAD_USER_INPUT"
      (doseq [bad ["not-a-cursor"
                   (codec/encode-cursor {"pk" {"S" "U#someone-else"} "sk" {"S" "NOTE#1"}})
                   (codec/encode-cursor {"pk" {"S" "U#u-1"} "owner" {"S" "x"}})
                   (codec/encode-cursor {"pk" {"S" "U#u-1"}})
                   (codec/encode-cursor {"pk" {"S" "U#u-1"} "sk" {"N" "1"}})]]
        (let [res (grafir/execute @compiled q {:ctx member :variables {:after bad}})]
          (is (= "BAD_USER_INPUT" (get-in res [:errors 0 :extensions :code])) bad)
          (is (= "Invalid pagination cursor" (get-in res [:errors 0 :message]))))))))


(deftest explain-is-deterministic
  (let [q "{ notes(status: \"open\", filter: {title: {contains: \"x\"}}) { id name author { name } } }"]
    (is (= (steps q member) (steps q member)))))


;; ---------------------------------------------------------------------------
;; Wave 1 regression and boundary tests
;; ---------------------------------------------------------------------------

(deftest reserved-arguments-cannot-be-remapped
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
    (testing label
      (let [d (thrown-data #(compile-with-query-field field-def))]
        (is (= :reserved-ddb-arg (:grafir/error d)))))))


(deftest non-integer-limit-is-rejected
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
        (is (= :invalid-limit (:grafir/error d)) (pr-str bad))
        (is (true? (:grafir/public? d)))))))


(deftest masked-key-and-guarded-cursor-checks
  (testing "literal sort key or partition key over a masked field is rejected without :arg/*"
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
      (is (= :masked-column-in-filter
             (:grafir/error (thrown-data #(grafir/explain schema "{ secretSkNotes { id } }" {:ctx member})))))
      (is (= :masked-column-in-filter
             (:grafir/error (thrown-data #(grafir/explain schema "{ secretPkNotes { id } }" {:ctx member})))))
      (is (some? (grafir/explain schema "{ secretSkNotes { id } }" {:ctx admin})))
      (is (some? (grafir/explain schema "{ secretPkNotes { id } }" {:ctx admin})))))
  (testing "connection cursors reject :on-deny :error guarded attributes unless statically allowed"
    (let [schema (-> (fx/schema-def)
                     (assoc-in [:types :Note :fields :internalGsiSk]
                               {:type :String
                                :ddb/attr :gsi1sk
                                :auth [:role :admin]})
                     grafir/compile-schema)]
      (is (= :masked-column-in-cursor
             (:grafir/error (thrown-data #(grafir/explain schema
                                                          "{ orgNotesPage(first: 2) { edges { cursor } } }"
                                                          {:ctx member})))))
      (is (some? (grafir/explain schema
                                 "{ orgNotesPage(first: 2) { edges { cursor } } }"
                                 {:ctx admin}))))))


(deftest gsi-filter-allows-base-table-keys-and-row-authz-bounds-in
  (testing "GSI Query can filter base table pk/sk while still rejecting GSI key attrs"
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
      (is (str/includes? (get req "FilterExpression") "begins_with("))
      (is (contains? (set (vals (get req "ExpressionAttributeNames"))) "sk")))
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
      (is (= :ddb-key-attr-in-filter
             (:grafir/error (thrown-data #(grafir/explain bad-schema
                                                          "{ gsiBadFilter(gsk: \"NOTE#1\") { id } }"
                                                          {:ctx member})))))))
  (testing "row-authz :in enforces :ddb/max-in-values"
    (let [ctx-many (assoc member :org-ids (mapv #(str "o" %) (range 101)))
          d (thrown-data #(steps "{ orgNotes(orgId: \"o1\") { id } }" ctx-many))]
      (is (= :ddb-max-in-exceeded (:grafir/error d)))
      (is (nil? (:grafir/public? d))))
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
      (is (= :invalid-filter (:grafir/error d)))
      (is (true? (:grafir/public? d))))))


(deftest diagnostic-ex-data-and-cursor-reasons
  (testing "compile-time schema errors carry structured ex-data"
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
        (is (= expected-err (:grafir/error d)) (pr-str field-def)))))
  (testing "cursor validation records private :ddb/cursor-reason without leaking it to extensions"
    (let [q "query($after: String) { notesPage(first: 2, after: $after) { edges { cursor } } }"]
      (doseq [[expected-reason cursor-map]
              [[:pk-mismatch {"pk" {"S" "U#other"} "sk" {"S" "NOTE#1"}}]
               [:unexpected-attr {"pk" {"S" "U#u-1"} "sk" {"S" "NOTE#1"} "extra" {"S" "x"}}]
               [:missing-required-attr {"pk" {"S" "U#u-1"}}]
               [:key-type-mismatch {"pk" {"S" "U#u-1"} "sk" {"N" "1"}}]]]
        (let [c (codec/encode-cursor cursor-map)
              d (thrown-data #(steps q member {:after c}))
              res (grafir/execute @compiled q {:ctx member :variables {:after c}})]
          (is (= expected-reason (:ddb/cursor-reason d)))
          (is (= {:code "BAD_USER_INPUT"} (get-in res [:errors 0 :extensions]))))))))


(deftest numeric-keys-and-consistent-read-plans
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
    (is (= {"tenant_id" {"N" "7"} "seq_no" {"N" "42"}} (get-in get-step [:ddb/request "Key"])))
    (is (true? (get-in get-step [:ddb/request "ConsistentRead"])))
    (is (= :ddb/batch-get (:step/kind batch-step)))
    (is (true? (get-in batch-step [:ddb/request "ConsistentRead"])))
    (is (= {:pk-attr "shard_id" :pk-type :N :pk [{:parent :shard_id}]} (:ddb/key-template batch-step)))
    (is (true? (get-in page-step [:ddb/request "ConsistentRead"])))
    (is (= {"tenant_id" {"N" "7"} "seq_no" {"N" "10"}} (get-in page-step [:ddb/request "ExclusiveStartKey"])))
    (doseq [bad ["not-a-number" "1e126" "123456789012345678901234567890123456789"]]
      (let [res (grafir/execute schema (str "{ event(tenant: 7, seq: \"" bad "\") { seqNo } }") {:ctx member})]
        (is (= "BAD_USER_INPUT" (get-in res [:errors 0 :extensions :code])) bad)))))
