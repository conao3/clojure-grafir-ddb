(ns grafir.ddb.plan-test
  "Offline planner tests: every assertion runs `grafir/explain` without a
  client, credentials, or network access."
  (:require
    [clojure.string :as str]
    [clojure.test :refer [deftest is testing]]
    [grafir.core :as grafir]
    [grafir.ddb.codec :as codec]
    [grafir.ddb.core :as grafir-ddb]
    [grafir.ddb.fixtures :as fx]))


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
  (let [names (get request "ExpressionAttributeNames")]
    (set (map #(get names %) (str/split (get request "ProjectionExpression") #", ")))))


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
